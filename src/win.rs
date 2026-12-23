use serde::{Deserialize, Serialize};
use std::io::{BufRead, BufReader, Write};
use std::net::{Ipv4Addr, TcpListener, TcpStream, UdpSocket};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::Duration;

#[cfg(windows)]
use std::os::windows::process::CommandExt;

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct InstancePayload {
    pub paths: Vec<String>,
    pub show_window: bool,
    #[serde(default)]
    pub target_device_id: Option<String>,
}

pub fn app_data_dir() -> PathBuf {
    let mut p = dirs::data_local_dir().unwrap_or_else(std::env::temp_dir);
    p.push("DropLane");
    p
}

fn instance_port_file() -> PathBuf {
    app_data_dir().join("instance.port")
}

pub fn try_forward_to_running_instance(payload: &InstancePayload) -> bool {
    let port_path = instance_port_file();
    let Ok(port_str) = std::fs::read_to_string(&port_path) else {
        return false;
    };
    let Ok(port) = port_str.trim().parse::<u16>() else {
        return false;
    };
    let addr = std::net::SocketAddr::from(([127, 0, 0, 1], port));
    let Ok(mut stream) = TcpStream::connect_timeout(&addr, Duration::from_millis(180)) else {
        return false;
    };
    let _ = stream.set_write_timeout(Some(Duration::from_millis(400)));
    let json = serde_json::to_string(payload).unwrap_or_else(|_| "{}".to_string());
    if stream.write_all(json.as_bytes()).is_err() || stream.write_all(b"\n").is_err() {
        return false;
    }
    let _ = stream.flush();
    true
}

pub fn start_instance_listener<F>(on_activate: F)
where
    F: Fn(InstancePayload) + Send + Sync + 'static,
{
    let Ok(listener) = TcpListener::bind("127.0.0.1:0") else {
        return;
    };
    let Ok(addr) = listener.local_addr() else {
        return;
    };
    let port_path = instance_port_file();
    if let Some(parent) = port_path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let _ = std::fs::write(&port_path, addr.port().to_string());

    std::thread::spawn(move || {
        for stream in listener.incoming().flatten() {
            let mut reader = BufReader::new(stream);
            let mut line = String::new();
            if reader.read_line(&mut line).is_ok() && !line.trim().is_empty() {
                if let Ok(payload) = serde_json::from_str::<InstancePayload>(line.trim()) {
                    on_activate(payload);
                }
            }
        }
    });
}

pub fn cleanup_instance_file() {
    let _ = std::fs::remove_file(instance_port_file());
}

pub fn current_exe_path() -> String {
    std::env::current_exe()
        .map(|p| p.to_string_lossy().to_string())
        .unwrap_or_else(|_| "DropLane.exe".to_string())
}

pub fn pc_hostname() -> String {
    std::env::var("COMPUTERNAME")
        .or_else(|_| std::env::var("HOSTNAME"))
        .unwrap_or_else(|_| "DropLane-PC".to_string())
}

pub fn detect_primary_lan_ip() -> Ipv4Addr {
    if let Ok(sock) = UdpSocket::bind("0.0.0.0:0") {
        if sock.connect("192.168.1.1:80").is_ok() || sock.connect("1.1.1.1:80").is_ok() {
            if let Ok(std::net::SocketAddr::V4(v4)) = sock.local_addr() {
                let ip = *v4.ip();
                if !ip.is_loopback() && !ip.is_unspecified() {
                    return ip;
                }
            }
        }
    }
    Ipv4Addr::LOCALHOST
}

pub fn detect_all_lan_ips() -> Vec<String> {
    let mut ips = Vec::new();
    let primary = detect_primary_lan_ip();
    if !primary.is_loopback() && !primary.is_unspecified() {
        ips.push(primary.to_string());
    }

    #[cfg(windows)]
    {
        let mut cmd = Command::new("powershell");
        cmd.args([
            "-NoProfile",
            "-NonInteractive",
            "-ExecutionPolicy",
            "Bypass",
            "-Command",
            "Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue | Where-Object { $_.IPAddress -ne '127.0.0.1' -and $_.IPAddress -notlike '169.254.*' -and $_.InterfaceAlias -notmatch 'vEthernet|WSL|Docker|VMware|VirtualBox|Loopback' } | Select-Object -ExpandProperty IPAddress",
        ])
        .stdin(Stdio::null())
        .stderr(Stdio::null())
        .creation_flags(CREATE_NO_WINDOW);
        if let Ok(out) = cmd.output() {
            for line in String::from_utf8_lossy(&out.stdout).lines() {
                let ip = line.trim().to_string();
                if !ip.is_empty() && !ips.contains(&ip) {
                    ips.push(ip);
                }
            }
        }
    }

    if ips.is_empty() {
        ips.push("127.0.0.1".to_string());
    }
    ips
}

pub fn is_tailscale_ip(ip: &str) -> bool {
    let parts: Vec<u8> = ip.split('.').filter_map(|p| p.parse().ok()).collect();
    parts.len() == 4 && parts[0] == 100 && (64..=127).contains(&parts[1])
}

fn ps_quote(s: &str) -> String {
    format!("'{}'", s.replace('\'', "''"))
}

#[cfg(windows)]
fn run_ps(script: &str) -> bool {
    let mut cmd = Command::new("powershell");
    cmd.args(["-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", script])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .creation_flags(CREATE_NO_WINDOW);
    cmd.status().map(|s| s.success()).unwrap_or(false)
}

#[cfg(not(windows))]
fn run_ps(_script: &str) -> bool {
    false
}

pub fn sendto_shortcut_path() -> Option<PathBuf> {
    dirs::data_dir().map(|d| d.join(r"Microsoft\Windows\SendTo\DropLane.lnk"))
}

pub fn is_sendto_enabled() -> bool {
    sendto_shortcut_path().map(|p| p.is_file()).unwrap_or(false)
}

pub fn set_sendto_enabled(enable: bool) -> bool {
    let Some(lnk) = sendto_shortcut_path() else {
        return false;
    };
    if !enable {
        let _ = std::fs::remove_file(&lnk);
        return false;
    }
    if let Some(parent) = lnk.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let exe = current_exe_path();
    let work = Path::new(&exe)
        .parent()
        .map(|p| p.to_string_lossy().to_string())
        .unwrap_or_default();
    let script = format!(
        "$ws = New-Object -ComObject WScript.Shell; $s = $ws.CreateShortcut({lnk_q}); $s.TargetPath = {exe_q}; $s.WorkingDirectory = {work_q}; $s.IconLocation = {ico_q}; $s.Description = 'Send to DropLane'; $s.Save()",
        lnk_q = ps_quote(&lnk.to_string_lossy()),
        exe_q = ps_quote(&exe),
        work_q = ps_quote(&work),
        ico_q = ps_quote(&format!("{exe},0"))
    );
    run_ps(&script);
    is_sendto_enabled()
}

pub fn startup_shortcut_path() -> Option<PathBuf> {
    dirs::data_dir().map(|d| d.join(r"Microsoft\Windows\Start Menu\Programs\Startup\DropLane.lnk"))
}

pub fn is_autostart_enabled() -> bool {
    startup_shortcut_path().map(|p| p.is_file()).unwrap_or(false)
}

pub fn set_autostart_enabled(enable: bool) -> bool {
    let Some(lnk) = startup_shortcut_path() else {
        return false;
    };
    if !enable {
        let _ = std::fs::remove_file(&lnk);
        return false;
    }
    if let Some(parent) = lnk.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let exe = current_exe_path();
    let work = Path::new(&exe)
        .parent()
        .map(|p| p.to_string_lossy().to_string())
        .unwrap_or_default();
    let script = format!(
        "$ws = New-Object -ComObject WScript.Shell; $s = $ws.CreateShortcut({lnk_q}); $s.TargetPath = {exe_q}; $s.Arguments = '--tray'; $s.WorkingDirectory = {work_q}; $s.IconLocation = {ico_q}; $s.Description = 'DropLane Background Tray'; $s.Save()",
        lnk_q = ps_quote(&lnk.to_string_lossy()),
        exe_q = ps_quote(&exe),
        work_q = ps_quote(&work),
        ico_q = ps_quote(&format!("{exe},0"))
    );
    run_ps(&script);
    is_autostart_enabled()
}

pub fn clean_windows_path(path: &Path) -> PathBuf {
    let raw = path.to_string_lossy().replace('/', "\\");
    let stripped = if let Some(s) = raw.strip_prefix(r"\\?\UNC\") {
        format!(r"\\{s}")
    } else if let Some(s) = raw.strip_prefix(r"\\?\") {
        s.to_string()
    } else {
        raw
    };
    PathBuf::from(stripped)
}

#[cfg(windows)]
fn shell_execute_open(path: &Path) -> Result<(), String> {
    use std::ffi::OsStr;
    use std::os::windows::ffi::OsStrExt;
    #[link(name = "shell32")]
    extern "system" {
        fn ShellExecuteW(
            hwnd: isize,
            lp_operation: *const u16,
            lp_file: *const u16,
            lp_parameters: *const u16,
            lp_directory: *const u16,
            n_show_cmd: i32,
        ) -> isize;
    }
    const SW_SHOWNORMAL: i32 = 1;
    let op: Vec<u16> = OsStr::new("open").encode_wide().chain(std::iter::once(0)).collect();
    let wide_path: Vec<u16> = path.as_os_str().encode_wide().chain(std::iter::once(0)).collect();
    let rc = unsafe {
        ShellExecuteW(
            0,
            op.as_ptr(),
            wide_path.as_ptr(),
            core::ptr::null(),
            core::ptr::null(),
            SW_SHOWNORMAL,
        )
    };
    if rc > 32 {
        Ok(())
    } else {
        Err(format!("ShellExecuteW failed (code {rc})"))
    }
}

pub fn try_open_file_default(path: &Path) -> Result<(), String> {
    let clean = clean_windows_path(path);
    if !clean.exists() {
        return Err(format!("File not found: {}", clean.display()));
    }
    #[cfg(windows)]
    {
        if shell_execute_open(&clean).is_ok() {
            return Ok(());
        }
        if open::that(&clean).is_ok() {
            return Ok(());
        }
        return Err(format!("Could not open file: {}", clean.display()));
    }
    #[cfg(not(windows))]
    {
        open::that(&clean).map_err(|e| format!("Could not open file: {e}"))
    }
}

pub fn try_open_folder_in_explorer(path: &Path) -> Result<(), String> {
    let clean = clean_windows_path(path);
    if !clean.exists() {
        std::fs::create_dir_all(&clean).map_err(|e| format!("Cannot create folder: {e}"))?;
    }
    #[cfg(windows)]
    {
        if shell_execute_open(&clean).is_ok() {
            return Ok(());
        }
        if Command::new("explorer.exe").arg(&clean).spawn().is_ok() {
            return Ok(());
        }
        open::that(&clean).map_err(|e| format!("Could not open folder: {e}"))
    }
    #[cfg(not(windows))]
    {
        open::that(&clean).map_err(|e| format!("Could not open folder: {e}"))
    }
}

pub fn try_reveal_file_in_explorer(path: &Path) -> Result<(), String> {
    let clean = clean_windows_path(path);
    #[cfg(windows)]
    {
        if clean.exists() {
            let safe = clean
                .to_string_lossy()
                .replace('/', "\\")
                .replace('"', "");
            let arg = format!("/select,\"{safe}\"");
            if Command::new("explorer.exe").raw_arg(arg).spawn().is_ok() {
                return Ok(());
            }
            if let Some(parent) = clean.parent() {
                return try_open_folder_in_explorer(parent);
            }
            return Err("Could not launch Explorer".to_string());
        } else if let Some(parent) = clean.parent() {
            if parent.exists() {
                return try_open_folder_in_explorer(parent);
            }
        }
        Err(format!("File not found: {}", clean.display()))
    }
    #[cfg(not(windows))]
    {
        if let Some(parent) = clean.parent() {
            return open::that(parent).map_err(|e| format!("Could not open folder: {e}"));
        }
        Err("Folder not found".to_string())
    }
}

pub fn open_folder_in_explorer(path: &Path) {
    let _ = try_open_folder_in_explorer(path);
}

#[allow(dead_code)]
pub fn reveal_file_in_explorer(path: &Path) {
    let _ = try_reveal_file_in_explorer(path);
}

pub fn disk_space(path: &Path) -> Option<(u64, u64)> {
    #[cfg(windows)]
    {
        use std::os::windows::ffi::OsStrExt;
        extern "system" {
            fn GetDiskFreeSpaceExW(
                lpDirectoryName: *const u16,
                lpFreeBytesAvailableToCaller: *mut u64,
                lpTotalNumberOfBytes: *mut u64,
                lpTotalNumberOfFreeBytes: *mut u64,
            ) -> i32;
        }
        let target = if path.exists() { path } else { Path::new("C:\\") };
        let wide: Vec<u16> = target
            .as_os_str()
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        let mut avail = 0u64;
        let mut total = 0u64;
        let mut free = 0u64;
        let ok = unsafe { GetDiskFreeSpaceExW(wide.as_ptr(), &mut avail, &mut total, &mut free) };
        if ok != 0 && total > 0 {
            return Some((avail, total));
        }
    }
    None
}

pub fn read_pc_clipboard_text() -> Option<String> {
    #[cfg(windows)]
    {
        let mut cmd = Command::new("powershell");
        cmd.args([
            "-NoProfile",
            "-NonInteractive",
            "-ExecutionPolicy",
            "Bypass",
            "-Command",
            "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8; Get-Clipboard -Raw -ErrorAction SilentlyContinue",
        ])
        .stdin(Stdio::null())
        .stderr(Stdio::null())
        .creation_flags(CREATE_NO_WINDOW);
        if let Ok(out) = cmd.output() {
            let s = String::from_utf8_lossy(&out.stdout)
                .replace("\r\n", "\n")
                .replace('\r', "\n")
                .trim_end_matches('\n')
                .to_string();
            if !s.trim().is_empty() {
                return Some(s);
            }
        }
    }
    None
}

pub fn allow_firewall_port(port: u16) -> bool {
    #[cfg(windows)]
    {
        let exe = current_exe_path();
        let args = format!(
            "advfirewall firewall add rule name=\"DropLane Port {port}\" dir=in action=allow protocol=TCP localport={port} program=\"{exe}\" enable=yes"
        );
        let script = format!(
            "$p = Start-Process -FilePath 'netsh.exe' -ArgumentList {} -Verb RunAs -Wait -PassThru; exit $p.ExitCode",
            ps_quote(&args)
        );
        return run_ps(&script);
    }
    #[cfg(not(windows))]
    false
}

pub fn sync_device_sendto_shortcuts(devices: &[crate::state::SavedDevice], mode: &str) {
    #[cfg(windows)]
    {
        let Some(sendto_dir) = dirs::data_dir().map(|d| d.join(r"Microsoft\Windows\SendTo")) else {
            return;
        };
        let exe = current_exe_path();
        let work = Path::new(&exe)
            .parent()
            .map(|p| p.to_string_lossy().to_string())
            .unwrap_or_default();

        // Remove any prior DropLane-owned shortcuts (generic DropLane.lnk, DropLane - *.lnk, or renamed device .lnk pointing to our exe)
        let cleanup_script = format!(
            "$ws = New-Object -ComObject WScript.Shell; Get-ChildItem -LiteralPath {dir_q} -Filter '*.lnk' -ErrorAction SilentlyContinue | ForEach-Object {{ try {{ $t = $ws.CreateShortcut($_.FullName).TargetPath; if ($t -eq {exe_q} -or $_.Name -like 'DropLane*.lnk') {{ Remove-Item -LiteralPath $_.FullName -Force -ErrorAction SilentlyContinue }} }} catch {{}} }}",
            dir_q = ps_quote(&sendto_dir.to_string_lossy()),
            exe_q = ps_quote(&exe),
        );
        run_ps(&cleanup_script);

        if mode == "off" {
            return;
        }
        let paired_devs: Vec<&crate::state::SavedDevice> = devices
            .iter()
            .filter(|d| d.paired && !d.id.is_empty() && !d.name.trim().is_empty())
            .collect();

        let create_droplane = mode == "droplane_only" || mode == "both" || (mode == "device_only" && paired_devs.is_empty());
        if create_droplane {
            let lnk = sendto_dir.join("DropLane.lnk");
            let script = format!(
                "$ws = New-Object -ComObject WScript.Shell; $s = $ws.CreateShortcut({lnk_q}); $s.TargetPath = {exe_q}; $s.WorkingDirectory = {work_q}; $s.IconLocation = {ico_q}; $s.Description = 'Send to DropLane'; $s.Save()",
                lnk_q = ps_quote(&lnk.to_string_lossy()),
                exe_q = ps_quote(&exe),
                work_q = ps_quote(&work),
                ico_q = ps_quote(&format!("{exe},0")),
            );
            run_ps(&script);
        }

        if mode == "device_only" || mode == "both" {
            for d in paired_devs {
                let safe_name: String = d
                    .name
                    .trim()
                    .chars()
                    .map(|c| if matches!(c, '\\' | '/' | ':' | '*' | '?' | '"' | '<' | '>' | '|') { '_' } else { c })
                    .take(32)
                    .collect();
                if safe_name.is_empty() {
                    continue;
                }
                let lnk = sendto_dir.join(format!("{safe_name}.lnk"));
                let args = format!("--to \"{}\"", d.id.replace('"', ""));
                let script = format!(
                    "$ws = New-Object -ComObject WScript.Shell; $s = $ws.CreateShortcut({lnk_q}); $s.TargetPath = {exe_q}; $s.Arguments = {args_q}; $s.WorkingDirectory = {work_q}; $s.IconLocation = {ico_q}; $s.Description = {desc_q}; $s.Save()",
                    lnk_q = ps_quote(&lnk.to_string_lossy()),
                    exe_q = ps_quote(&exe),
                    args_q = ps_quote(&args),
                    work_q = ps_quote(&work),
                    ico_q = ps_quote(&format!("{exe},0")),
                    desc_q = ps_quote(&format!("Send directly to {}", d.name)),
                );
                run_ps(&script);
            }
        }
    }
}

pub fn apply_subfolder_pref(base_or_picked: &Path, use_subfolder: bool) -> PathBuf {
    let ends_with_dl = base_or_picked
        .file_name()
        .and_then(|n| n.to_str())
        .map(|s| s.eq_ignore_ascii_case("DropLane"))
        .unwrap_or(false);
    if use_subfolder {
        if ends_with_dl {
            base_or_picked.to_path_buf()
        } else {
            base_or_picked.join("DropLane")
        }
    } else if ends_with_dl {
        base_or_picked.parent().map(|p| p.to_path_buf()).unwrap_or_else(|| base_or_picked.to_path_buf())
    } else {
        base_or_picked.to_path_buf()
    }
}

pub fn smart_dest_dir_with_rules(
    default_base: &Path,
    _filename: &str,
    _smart_sort: bool,
    auto_photo: bool,
    _rules: &[crate::state::FolderRule],
) -> PathBuf {
    if auto_photo {
        return default_base.join("Camera Photos");
    }
    default_base.to_path_buf()
}

pub fn smart_dest_dir_ext(default_base: &Path, filename: &str, smart_sort: bool, auto_photo: bool) -> PathBuf {
    if auto_photo {
        return default_base.join("Camera Photos");
    }
    smart_dest_dir(default_base, filename, smart_sort)
}

pub fn smart_dest_dir(default_base: &Path, filename: &str, smart_sort: bool) -> PathBuf {
    if !smart_sort {
        return default_base.to_path_buf();
    }
    let ext = Path::new(filename)
        .extension()
        .and_then(|e| e.to_str())
        .unwrap_or("")
        .to_ascii_lowercase();
    let base = match ext.as_str() {
        "jpg" | "jpeg" | "png" | "webp" | "gif" | "bmp" | "svg" | "heic" | "avif" => {
            dirs::picture_dir().map(|d| d.join("DropLane"))
        }
        "mp4" | "mkv" | "mov" | "avi" | "webm" | "m4v" => {
            dirs::video_dir().map(|d| d.join("DropLane"))
        }
        "mp3" | "wav" | "ogg" | "m4a" | "flac" | "aac" => {
            dirs::audio_dir().map(|d| d.join("DropLane"))
        }
        "pdf" | "doc" | "docx" | "xls" | "xlsx" | "ppt" | "pptx" | "txt" | "md" | "csv" => {
            dirs::document_dir().map(|d| d.join("DropLane"))
        }
        _ => None,
    };
    base.unwrap_or_else(|| default_base.to_path_buf())
}

pub fn is_allowed_received_path(p: &Path, save_dir: &Path) -> bool {
    if p.starts_with(save_dir) {
        return true;
    }
    let extra = [
        dirs::picture_dir(),
        dirs::video_dir(),
        dirs::audio_dir(),
        dirs::document_dir(),
        dirs::download_dir(),
    ];
    extra
        .into_iter()
        .flatten()
        .any(|d| p.starts_with(d.join("DropLane")))
}

pub fn extract_zip_to_folder(zip_path: &Path) -> Option<PathBuf> {
    let stem = zip_path
        .file_stem()
        .map(|s| s.to_string_lossy().to_string())
        .unwrap_or_else(|| "Extracted".to_string());
    let dest = zip_path.parent()?.join(stem);
    let _ = std::fs::create_dir_all(&dest);
    #[cfg(windows)]
    {
        let script = format!(
            "Expand-Archive -LiteralPath {} -DestinationPath {} -Force",
            ps_quote(&zip_path.to_string_lossy()),
            ps_quote(&dest.to_string_lossy())
        );
        if run_ps(&script) {
            return Some(dest);
        }
    }
    None
}

pub fn execute_power_action(action: &str, minutes: Option<u64>) -> Result<(String, Option<u64>), &'static str> {
    #[cfg(windows)]
    {
        match action {
            "lock" => {
                let _ = Command::new("rundll32.exe")
                    .args(["user32.dll,LockWorkStation"])
                    .creation_flags(CREATE_NO_WINDOW)
                    .spawn();
                Ok(("PC locked".to_string(), None))
            }
            "sleep" => {
                let _ = Command::new("rundll32.exe")
                    .args(["powrprof.dll,SetSuspendState", "0,1,0"])
                    .creation_flags(CREATE_NO_WINDOW)
                    .spawn();
                Ok(("PC sleeping".to_string(), None))
            }
            "hibernate" => {
                let _ = Command::new("shutdown.exe")
                    .args(["/h"])
                    .creation_flags(CREATE_NO_WINDOW)
                    .spawn();
                Ok(("PC hibernating".to_string(), None))
            }
            "monitor_off" => {
                #[link(name = "user32")]
                extern "system" {
                    fn SendMessageW(hwnd: isize, msg: u32, wparam: usize, lparam: isize) -> isize;
                }
                unsafe {
                    // HWND_BROADCAST = 0xFFFF, WM_SYSCOMMAND = 0x0112, SC_MONITORPOWER = 0xF170, OFF = 2
                    SendMessageW(0xFFFF, 0x0112, 0xF170, 2);
                }
                Ok(("Display turned off".to_string(), None))
            }
            "signout" => {
                let _ = Command::new("shutdown.exe")
                    .args(["/l"])
                    .creation_flags(CREATE_NO_WINDOW)
                    .spawn();
                Ok(("Signing out".to_string(), None))
            }
            "restart_now" | "restart" => {
                let _ = Command::new("shutdown.exe")
                    .args(["/a"])
                    .creation_flags(CREATE_NO_WINDOW)
                    .output();
                let _ = Command::new("shutdown.exe")
                    .args(["/r", "/t", "3"])
                    .creation_flags(CREATE_NO_WINDOW)
                    .spawn();
                Ok(("Restarting PC in 3s".to_string(), None))
            }
            "shutdown_now" => {
                let _ = Command::new("shutdown.exe")
                    .args(["/a"])
                    .creation_flags(CREATE_NO_WINDOW)
                    .output();
                let _ = Command::new("shutdown.exe")
                    .args(["/s", "/t", "3"])
                    .creation_flags(CREATE_NO_WINDOW)
                    .spawn();
                Ok(("Shutting down PC in 3s".to_string(), None))
            }
            "schedule_shutdown" | "shutdown" | "shutdown_15" => {
                let mins = minutes.unwrap_or(15).clamp(1, 360);
                let secs = mins * 60;
                // Abort any existing timer first so re-scheduling never hits Windows exit 1190
                let _ = Command::new("shutdown.exe")
                    .args(["/a"])
                    .creation_flags(CREATE_NO_WINDOW)
                    .output();
                let _ = Command::new("shutdown.exe")
                    .args(["/s", "/t", &secs.to_string()])
                    .creation_flags(CREATE_NO_WINDOW)
                    .spawn();
                Ok((format!("Shutdown scheduled in {mins} min"), Some(mins)))
            }
            "schedule_restart" => {
                let mins = minutes.unwrap_or(15).clamp(1, 360);
                let secs = mins * 60;
                let _ = Command::new("shutdown.exe")
                    .args(["/a"])
                    .creation_flags(CREATE_NO_WINDOW)
                    .output();
                let _ = Command::new("shutdown.exe")
                    .args(["/r", "/t", &secs.to_string()])
                    .creation_flags(CREATE_NO_WINDOW)
                    .spawn();
                Ok((format!("Restart scheduled in {mins} min"), Some(mins)))
            }
            "cancel_shutdown" => {
                let _ = Command::new("shutdown.exe")
                    .args(["/a"])
                    .creation_flags(CREATE_NO_WINDOW)
                    .spawn();
                Ok(("Power timer cancelled".to_string(), Some(0)))
            }
            "task_manager" => {
                let _ = Command::new("taskmgr.exe")
                    .creation_flags(CREATE_NO_WINDOW)
                    .spawn();
                Ok(("Opened Task Manager".to_string(), None))
            }
            "empty_recycle_bin" => {
                let _ = Command::new("powershell.exe")
                    .args(["-NoProfile", "-WindowStyle", "Hidden", "-Command", "Clear-RecycleBin -Force -ErrorAction SilentlyContinue"])
                    .creation_flags(CREATE_NO_WINDOW)
                    .spawn();
                Ok(("Recycle Bin emptied".to_string(), None))
            }
            "screenshot" => {
                let _ = Command::new("explorer.exe")
                    .arg("ms-screenclip:")
                    .creation_flags(CREATE_NO_WINDOW)
                    .spawn();
                Ok(("Screenshot tool opened".to_string(), None))
            }
            "show_desktop" => {
                #[link(name = "user32")]
                extern "system" {
                    fn keybd_event(bVk: u8, bScan: u8, dwFlags: u32, dwExtraInfo: usize);
                }
                unsafe {
                    keybd_event(0x5B, 0, 0, 0); // VK_LWIN down
                    keybd_event(0x44, 0, 0, 0); // 'D' down
                    keybd_event(0x44, 0, 0x0002, 0);
                    keybd_event(0x5B, 0, 0x0002, 0);
                }
                Ok(("Toggled desktop".to_string(), None))
            }
            "switch_window" => {
                #[link(name = "user32")]
                extern "system" {
                    fn keybd_event(bVk: u8, bScan: u8, dwFlags: u32, dwExtraInfo: usize);
                }
                unsafe {
                    keybd_event(0x12, 0, 0, 0); // VK_MENU (Alt) down
                    keybd_event(0x09, 0, 0, 0); // VK_TAB down
                    keybd_event(0x09, 0, 0x0002, 0);
                    keybd_event(0x12, 0, 0x0002, 0);
                }
                Ok(("Switched window".to_string(), None))
            }
            "open_explorer" => {
                let _ = Command::new("explorer.exe").spawn();
                Ok(("Opened File Explorer".to_string(), None))
            }
            "brightness_up" | "brightness_down" => {
                let delta = if action == "brightness_up" { 15 } else { -15 };
                let script = format!(
                    "$m = Get-CimInstance -Namespace root/WMI -ClassName WmiMonitorBrightness -ErrorAction SilentlyContinue; \
                     if ($m) {{ $next = [Math]::Max(0, [Math]::Min(100, $m.CurrentBrightness + ({delta}))); \
                     $c = Get-CimInstance -Namespace root/WMI -ClassName WmiMonitorBrightnessMethods -ErrorAction SilentlyContinue; \
                     if ($c) {{ Invoke-CimMethod -InputObject $c -MethodName WmiSetBrightness -Arguments @{{Timeout=1;Brightness=[byte]$next}} | Out-Null }} }}"
                );
                let _ = Command::new("powershell.exe")
                    .args(["-NoProfile", "-WindowStyle", "Hidden", "-Command", &script])
                    .creation_flags(CREATE_NO_WINDOW)
                    .spawn();
                Ok((if delta > 0 { "Brightness increased".to_string() } else { "Brightness decreased".to_string() }, None))
            }
            "keep_awake_on" => {
                set_keep_awake(true);
                Ok(("PC Keep Awake ON".to_string(), None))
            }
            "keep_awake_off" => {
                set_keep_awake(false);
                Ok(("PC Keep Awake OFF".to_string(), None))
            }
            _ => Err("Unknown action"),
        }
    }
    #[cfg(not(windows))]
    {
        let _ = action;
        Err("Windows only")
    }
}

pub fn open_hotspot_settings() {
    #[cfg(windows)]
    {
        let _ = Command::new("cmd")
            .args(["/c", "start", "", "ms-settings:network-mobilehotspot"])
            .creation_flags(CREATE_NO_WINDOW)
            .spawn();
    }
}

pub fn send_media_key(action: &str) -> Result<String, &'static str> {
    let vk: u8 = match action {
        "play_pause" => 0xB3,   // VK_MEDIA_PLAY_PAUSE
        "next" => 0xB0,         // VK_MEDIA_NEXT_TRACK
        "prev" => 0xB1,         // VK_MEDIA_PREV_TRACK
        "stop" => 0xB2,         // VK_MEDIA_STOP
        "vol_up" => 0xAF,       // VK_VOLUME_UP
        "vol_down" => 0xAE,     // VK_VOLUME_DOWN
        "mute" => 0xAD,         // VK_VOLUME_MUTE
        "space" => 0x20,        // VK_SPACE (YouTube/Facebook play-pause)
        "rewind_10" => 0x4A,    // 'J' (YouTube -10s)
        "forward_10" => 0x4C,   // 'L' (YouTube +10s)
        "seek_back" => 0x25,    // VK_LEFT (-5s)
        "seek_fwd" => 0x27,     // VK_RIGHT (+5s)
        "fullscreen" => 0x46,    // 'F' (toggle fullscreen)
        "captions" => 0x43,      // 'C' (toggle captions)
        "theater" => 0x54,       // 'T' (YouTube theater mode)
        "restart_video" => 0x30, // '0' (YouTube restart)
        "speed_down" | "speed_up" => {
            #[cfg(windows)]
            {
                #[link(name = "user32")]
                extern "system" {
                    fn keybd_event(bVk: u8, bScan: u8, dwFlags: u32, dwExtraInfo: usize);
                }
                let vk = if action == "speed_down" { 0xBC } else { 0xBE }; // ',' or '.'
                unsafe {
                    keybd_event(0x10, 0, 0, 0); // VK_SHIFT
                    keybd_event(vk, 0, 0, 0);
                    keybd_event(vk, 0, 0x0002, 0);
                    keybd_event(0x10, 0, 0x0002, 0);
                }
                return Ok(format!("Sent media key: {action}"));
            }
            #[cfg(not(windows))]
            return Err("Windows only");
        }
        _ => return Err("Unknown media action"),
    };
    #[cfg(windows)]
    {
        #[link(name = "user32")]
        extern "system" {
            fn keybd_event(bVk: u8, bScan: u8, dwFlags: u32, dwExtraInfo: usize);
        }
        unsafe {
            keybd_event(vk, 0, 0, 0);
            keybd_event(vk, 0, 0x0002, 0); // KEYEVENTF_KEYUP
        }
        Ok(format!("Sent media key: {action}"))
    }
    #[cfg(not(windows))]
    {
        let _ = vk;
        Err("Windows only")
    }
}

pub fn is_keep_awake() -> bool {
    KEEP_AWAKE.load(std::sync::atomic::Ordering::Relaxed)
}

static KEEP_AWAKE: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);
static KEEP_AWAKE_STARTED: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

pub fn set_keep_awake(on: bool) {
    KEEP_AWAKE.store(on, std::sync::atomic::Ordering::SeqCst);
    #[cfg(windows)]
    {
        if KEEP_AWAKE_STARTED
            .compare_exchange(false, true, std::sync::atomic::Ordering::SeqCst, std::sync::atomic::Ordering::SeqCst)
            .is_ok()
        {
            std::thread::spawn(|| {
                #[link(name = "kernel32")]
                extern "system" {
                    fn SetThreadExecutionState(esFlags: u32) -> u32;
                }
                const ES_CONTINUOUS: u32 = 0x8000_0000;
                const ES_SYSTEM_REQUIRED: u32 = 0x0000_0001;
                const ES_DISPLAY_REQUIRED: u32 = 0x0000_0002;
                let mut was_on = false;
                loop {
                    let cur = KEEP_AWAKE.load(std::sync::atomic::Ordering::Relaxed);
                    unsafe {
                        if cur {
                            SetThreadExecutionState(ES_CONTINUOUS | ES_SYSTEM_REQUIRED | ES_DISPLAY_REQUIRED);
                            was_on = true;
                        } else if was_on {
                            SetThreadExecutionState(ES_CONTINUOUS);
                            was_on = false;
                        }
                    }
                    std::thread::sleep(std::time::Duration::from_secs(if cur { 25 } else { 2 }));
                }
            });
        }
    }
}

static WINDOW_ACTIVE: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

pub fn set_window_active(active: bool) {
    WINDOW_ACTIVE.store(active, std::sync::atomic::Ordering::Relaxed);
}

pub fn is_window_active() -> bool {
    WINDOW_ACTIVE.load(std::sync::atomic::Ordering::Relaxed)
}

#[cfg(windows)]
pub fn write_pc_clipboard_text(text: &str) -> bool {
    use std::ffi::c_void;
    const CF_UNICODETEXT: u32 = 13;
    const GMEM_MOVEABLE: u32 = 0x0002;
    extern "system" {
        fn OpenClipboard(hwnd_new_owner: isize) -> i32;
        fn EmptyClipboard() -> i32;
        fn CloseClipboard() -> i32;
        fn GlobalAlloc(u_flags: u32, dw_bytes: usize) -> *mut c_void;
        fn GlobalFree(h_mem: *mut c_void) -> *mut c_void;
        fn GlobalLock(h_mem: *mut c_void) -> *mut c_void;
        fn GlobalUnlock(h_mem: *mut c_void) -> i32;
        fn SetClipboardData(u_format: u32, h_mem: *mut c_void) -> *mut c_void;
    }
    let wide: Vec<u16> = text.encode_utf16().chain(std::iter::once(0)).collect();
    let byte_len = wide.len() * std::mem::size_of::<u16>();
    unsafe {
        if OpenClipboard(0) == 0 {
            return false;
        }
        if EmptyClipboard() == 0 {
            CloseClipboard();
            return false;
        }
        let hmem = GlobalAlloc(GMEM_MOVEABLE, byte_len);
        if hmem.is_null() {
            CloseClipboard();
            return false;
        }
        let ptr = GlobalLock(hmem) as *mut u16;
        if ptr.is_null() {
            GlobalFree(hmem);
            CloseClipboard();
            return false;
        }
        std::ptr::copy_nonoverlapping(wide.as_ptr(), ptr, wide.len());
        GlobalUnlock(hmem);
        let ok = !SetClipboardData(CF_UNICODETEXT, hmem).is_null();
        if !ok {
            GlobalFree(hmem);
        }
        CloseClipboard();
        ok
    }
}

#[cfg(not(windows))]
pub fn write_pc_clipboard_text(_text: &str) -> bool {
    false
}

pub fn show_windows_toast(title: &str, body: &str) {
    if is_window_active() {
        return;
    }
    #[cfg(windows)]
    {
        let esc = |s: &str| {
            s.replace('&', "&amp;")
                .replace('<', "&lt;")
                .replace('>', "&gt;")
                .replace('"', "&quot;")
                .replace('\'', "")
                .replace(['\r', '\n'], " ")
        };
        let xml = format!(
            "<toast><visual><binding template=\"ToastGeneric\"><text>{}</text><text>{}</text></binding></visual></toast>",
            esc(title),
            esc(body)
        );
        let script = format!(
            "[Windows.UI.Notifications.ToastNotificationManager, Windows.UI.Notifications, ContentType = WindowsRuntime] | Out-Null; \
             [Windows.Data.Xml.Dom.XmlDocument, Windows.Data.Xml.Dom.XmlDocument, ContentType = WindowsRuntime] | Out-Null; \
             $doc = New-Object Windows.Data.Xml.Dom.XmlDocument; $doc.LoadXml('{}'); \
             $t = [Windows.UI.Notifications.ToastNotification]::new($doc); \
             [Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier('{{1AC14E77-02E7-4E5D-B744-2EB1AE5198B7}}\\WindowsPowerShell\\v1.0\\powershell.exe').Show($t)",
            xml
        );
        let _ = Command::new("powershell")
            .args(["-NoProfile", "-WindowStyle", "Hidden", "-Command", &script])
            .creation_flags(CREATE_NO_WINDOW)
            .spawn();
    }
    #[cfg(not(windows))]
    {
        let _ = (title, body);
    }
}
