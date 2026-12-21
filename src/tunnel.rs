use std::io::{BufRead, BufReader};
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::{Mutex, OnceLock};

use crate::state::SharedState;
use crate::win;

#[cfg(windows)]
use std::os::windows::process::CommandExt;

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

struct TunnelState {
    child: Option<Child>,
    url: String,
    status: String, // "stopped" | "starting" | "running" | "installing" | "error"
    error: String,
}

static TUNNEL: OnceLock<Mutex<TunnelState>> = OnceLock::new();

fn cell() -> &'static Mutex<TunnelState> {
    TUNNEL.get_or_init(|| {
        Mutex::new(TunnelState {
            child: None,
            url: String::new(),
            status: "stopped".to_string(),
            error: String::new(),
        })
    })
}

pub fn cloudflared_local_path() -> PathBuf {
    win::app_data_dir().join("bin").join("cloudflared.exe")
}

pub fn find_cloudflared() -> Option<PathBuf> {
    let local = cloudflared_local_path();
    if local.is_file() {
        return Some(local);
    }
    #[cfg(windows)]
    {
        if let Ok(out) = Command::new("where.exe")
            .arg("cloudflared")
            .stdin(Stdio::null())
            .stderr(Stdio::null())
            .creation_flags(CREATE_NO_WINDOW)
            .output()
        {
            if out.status.success() {
                let first = String::from_utf8_lossy(&out.stdout)
                    .lines()
                    .next()
                    .unwrap_or("")
                    .trim()
                    .to_string();
                if !first.is_empty() {
                    let p = PathBuf::from(first);
                    if p.is_file() {
                        return Some(p);
                    }
                }
            }
        }
    }
    None
}

pub fn generate_remote_key() -> String {
    let ts = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let pid = std::process::id() as u128;
    let mut x = ts ^ (pid.wrapping_mul(0x9e3779b97f4a7c15));
    const ALPHABET: &[u8] = b"ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    let mut out = String::with_capacity(10);
    for _ in 0..10 {
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        out.push(ALPHABET[(x as usize) % ALPHABET.len()] as char);
    }
    out
}

pub fn status_json(state: &SharedState) -> serde_json::Value {
    let ts = cell().lock().unwrap();
    let (remote_url, remote_key) = {
        let st = state.lock().unwrap();
        (st.config.remote_url.clone(), st.config.remote_key.clone())
    };
    let installed = find_cloudflared().is_some();
    let active_url = if !ts.url.is_empty() {
        ts.url.clone()
    } else {
        remote_url
    };
    let invite_url = if !active_url.is_empty() && !remote_key.is_empty() {
        format!("{active_url}/?key={remote_key}")
    } else {
        active_url.clone()
    };
    serde_json::json!({
        "installed": installed,
        "status": ts.status,
        "url": ts.url,
        "invite_url": invite_url,
        "remote_key": remote_key,
        "error": ts.error,
    })
}

fn emit_status(state: &SharedState) {
    let snap = status_json(state);
    let st = state.lock().unwrap();
    st.emit_sse("tunnel_updated", snap);
}

pub fn install_cloudflared(state: SharedState) -> Result<(), String> {
    if find_cloudflared().is_some() {
        return Ok(());
    }
    {
        let mut ts = cell().lock().unwrap();
        if ts.status == "installing" {
            return Ok(());
        }
        ts.status = "installing".to_string();
        ts.error.clear();
    }
    emit_status(&state);

    let dest = cloudflared_local_path();
    if let Some(parent) = dest.parent() {
        std::fs::create_dir_all(parent).map_err(|e| format!("Failed creating bin dir: {e}"))?;
    }
    let tmp = dest.with_extension("exe.part");
    let dl_url = "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-windows-amd64.exe";

    let mut cmd = Command::new("curl.exe");
    cmd.args(["-fL", "--retry", "2", "-o"])
        .arg(&tmp)
        .arg(dl_url)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::piped());
    #[cfg(windows)]
    cmd.creation_flags(CREATE_NO_WINDOW);

    let out = cmd.output().map_err(|e| {
        let mut ts = cell().lock().unwrap();
        ts.status = "error".to_string();
        ts.error = format!("curl failed: {e}");
        drop(ts);
        emit_status(&state);
        format!("curl failed: {e}")
    })?;

    if !out.status.success() {
        let _ = std::fs::remove_file(&tmp);
        let msg = String::from_utf8_lossy(&out.stderr).trim().to_string();
        let err = if msg.is_empty() {
            "Download failed — check internet connection".to_string()
        } else {
            msg
        };
        let mut ts = cell().lock().unwrap();
        ts.status = "error".to_string();
        ts.error = err.clone();
        drop(ts);
        emit_status(&state);
        return Err(err);
    }

    let _ = std::fs::remove_file(&dest);
    std::fs::rename(&tmp, &dest).map_err(|e| format!("Install failed: {e}"))?;
    {
        let mut ts = cell().lock().unwrap();
        ts.status = "stopped".to_string();
        ts.error.clear();
    }
    emit_status(&state);
    Ok(())
}

pub fn start_tunnel(state: SharedState, port: u16) -> Result<(), String> {
    let Some(exe) = find_cloudflared() else {
        return Err("Tunnel helper not installed yet".to_string());
    };
    stop_tunnel(Some(&state));

    // Ensure a private invite key exists whenever internet tunnel is enabled
    {
        let mut st = state.lock().unwrap();
        if st.config.remote_key.trim().is_empty() {
            st.config.remote_key = generate_remote_key();
            st.save_config();
        }
    }

    let mut cmd = Command::new(exe);
    cmd.args([
        "tunnel",
        "--url",
        &format!("http://127.0.0.1:{port}"),
        "--no-autoupdate",
    ])
    .stdin(Stdio::null())
    .stdout(Stdio::piped())
    .stderr(Stdio::piped());
    #[cfg(windows)]
    cmd.creation_flags(CREATE_NO_WINDOW);

    let mut child = cmd.spawn().map_err(|e| format!("Failed starting tunnel: {e}"))?;
    let stderr = child.stderr.take();
    let stdout = child.stdout.take();

    {
        let mut ts = cell().lock().unwrap();
        ts.child = Some(child);
        ts.url.clear();
        ts.status = "starting".to_string();
        ts.error.clear();
    }
    emit_status(&state);

    let watch_reader = |reader: BufReader<Box<dyn std::io::Read + Send>>, st_cb: SharedState| {
        for line in reader.lines().flatten() {
            if let Some(url) = extract_trycloudflare_url(&line) {
                let mut ts = cell().lock().unwrap();
                if ts.status == "starting" || ts.url != url {
                    ts.url = url.clone();
                    ts.status = "running".to_string();
                    ts.error.clear();
                    drop(ts);
                    {
                        let mut st = st_cb.lock().unwrap();
                        st.config.remote_url = url.clone();
                        st.save_config();
                        st.emit_sse("settings_updated", serde_json::json!({ "remote_url": url }));
                    }
                    emit_status(&st_cb);
                }
            }
        }
    };

    if let Some(err_stream) = stderr {
        let st_err = state.clone();
        std::thread::spawn(move || {
            watch_reader(BufReader::new(Box::new(err_stream)), st_err.clone());
            // When stream closes, if we were still starting/running, mark stopped
            let mut ts = cell().lock().unwrap();
            if ts.status == "starting" || ts.status == "running" {
                ts.status = "stopped".to_string();
                ts.url.clear();
                ts.child = None;
                drop(ts);
                emit_status(&st_err);
            }
        });
    }
    if let Some(out_stream) = stdout {
        let st_out = state.clone();
        std::thread::spawn(move || {
            watch_reader(BufReader::new(Box::new(out_stream)), st_out);
        });
    }

    Ok(())
}

pub fn stop_tunnel(state: Option<&SharedState>) {
    let mut ts = cell().lock().unwrap();
    if let Some(mut ch) = ts.child.take() {
        let _ = ch.kill();
        let _ = ch.wait();
    }
    ts.url.clear();
    ts.status = "stopped".to_string();
    ts.error.clear();
    drop(ts);
    if let Some(st) = state {
        emit_status(st);
    }
}

fn extract_trycloudflare_url(line: &str) -> Option<String> {
    let idx = line.find("https://")?;
    let rest = &line[idx..];
    let end = rest
        .find(|c: char| c.is_whitespace() || c == '|' || c == '"' || c == '\'' || c == ')')
        .unwrap_or(rest.len());
    let cand = rest[..end].trim_end_matches('/').to_string();
    if cand.contains(".trycloudflare.com") && !cand.contains("api.trycloudflare.com") {
        Some(cand)
    } else {
        None
    }
}
