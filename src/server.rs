use bytes::Bytes;
use http::{header, Method, Request, Response, StatusCode};
use http_body_util::{BodyExt, Full};
use hyper::body::{Body, Frame, Incoming};
use hyper::server::conn::http1;
use hyper::service::service_fn;
use hyper_util::rt::TokioIo;
use percent_encoding::percent_decode_str;
use serde::Deserialize;
use std::collections::HashMap;
use std::convert::Infallible;
use std::io::{Seek, SeekFrom, Write};
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::pin::Pin;
use std::sync::Arc;
use std::task::{Context, Poll};
use tokio::io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream, UdpSocket};
use tokio::sync::mpsc;
use walkdir::WalkDir;

use crate::qr;
use crate::state::{
    next_id, now_ms, AppState, ClipboardItem, FolderRule, OfferItem, PeerDevice, PhoneLocation,
    PhoneNotification, SendOffer, ShareLink, SharedState, SmsMessage, TransferRecord, UploadSession,
};
use crate::tunnel;
use crate::win;

const INDEX_HTML: &str = include_str!("frontend/index.html");
const STYLE_CSS: &str = include_str!("frontend/style.css");
const APP_JS: &str = include_str!("frontend/app.js");
const ICON_192: &[u8] = include_bytes!("../assets/icon-192.png");
const ICON_512: &[u8] = include_bytes!("../assets/icon-512.png");
const ICON_SVG: &str = include_str!("../assets/icon.svg");
const ICON_ICO: &[u8] = include_bytes!("../assets/logo.ico");

type BoxBody = http_body_util::combinators::BoxBody<Bytes, std::io::Error>;

struct ChannelBody {
    rx: mpsc::Receiver<Result<Frame<Bytes>, std::io::Error>>,
}

impl Body for ChannelBody {
    type Data = Bytes;
    type Error = std::io::Error;

    fn poll_frame(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
    ) -> Poll<Option<Result<Frame<Self::Data>, Self::Error>>> {
        self.rx.poll_recv(cx)
    }
}

fn full_bytes(data: impl Into<Bytes>) -> BoxBody {
    Full::new(data.into())
        .map_err(|never| match never {})
        .boxed()
}

fn json_resp(status: StatusCode, val: serde_json::Value) -> Response<BoxBody> {
    Response::builder()
        .status(status)
        .header(header::CONTENT_TYPE, "application/json; charset=utf-8")
        .header(header::CACHE_CONTROL, "no-store")
        .body(full_bytes(val.to_string()))
        .unwrap()
}

fn text_resp(status: StatusCode, content_type: &str, data: impl Into<Bytes>) -> Response<BoxBody> {
    Response::builder()
        .status(status)
        .header(header::CONTENT_TYPE, content_type)
        .header(header::CACHE_CONTROL, "no-store")
        .body(full_bytes(data))
        .unwrap()
}

async fn serve_image_thumb(path: &Path) -> Option<Response<BoxBody>> {
    let ext = path
        .extension()
        .and_then(|e| e.to_str())
        .unwrap_or("")
        .to_lowercase();
    let mime = match ext.as_str() {
        "png" => "image/png",
        "jpg" | "jpeg" => "image/jpeg",
        "webp" => "image/webp",
        "gif" => "image/gif",
        "bmp" => "image/bmp",
        "svg" => "image/svg+xml",
        _ => return None,
    };
    let meta = tokio::fs::metadata(path).await.ok()?;
    if meta.len() > 50 * 1024 * 1024 {
        return None;
    }
    let bytes = tokio::fs::read(path).await.ok()?;
    Some(
        Response::builder()
            .status(StatusCode::OK)
            .header(header::CONTENT_TYPE, mime)
            .header(header::CACHE_CONTROL, "public, max-age=3600")
            .body(full_bytes(bytes))
            .unwrap(),
    )
}

fn mime_for_path(path: &Path) -> &'static str {
    let ext = path
        .extension()
        .and_then(|e| e.to_str())
        .unwrap_or("")
        .to_lowercase();
    match ext.as_str() {
        "png" => "image/png",
        "jpg" | "jpeg" => "image/jpeg",
        "webp" => "image/webp",
        "gif" => "image/gif",
        "bmp" => "image/bmp",
        "svg" => "image/svg+xml",
        "mp4" => "video/mp4",
        "webm" => "video/webm",
        "mov" => "video/quicktime",
        "mkv" => "video/x-matroska",
        "mp3" => "audio/mpeg",
        "wav" => "audio/wav",
        "ogg" => "audio/ogg",
        "m4a" => "audio/mp4",
        "pdf" => "application/pdf",
        "txt" | "md" | "log" | "csv" | "ini" | "yaml" | "yml" | "toml" | "rs" | "js" | "css" | "html" => {
            "text/plain; charset=utf-8"
        }
        "json" => "application/json; charset=utf-8",
        "zip" => "application/zip",
        _ => "application/octet-stream",
    }
}

fn resolve_safe_in_dir(base_dir: &Path, rel: &str) -> Option<PathBuf> {
    let clean = sanitize_rel_path(rel);
    let resolved_base = std::fs::canonicalize(base_dir).unwrap_or_else(|_| base_dir.to_path_buf());
    let candidate = resolved_base.join(&clean);
    if candidate.starts_with(&resolved_base) {
        Some(candidate)
    } else {
        None
    }
}

async fn stream_file_response(
    req: &Request<Incoming>,
    disk_path: &Path,
    display_name: &str,
    inline_preview: bool,
) -> Response<BoxBody> {
    let Ok(mut file) = tokio::fs::File::open(disk_path).await else {
        return json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "error": "File missing" }));
    };
    let Ok(meta) = file.metadata().await else {
        return json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "error": "Stat failed" }));
    };
    let total = meta.len();

    let mut start = 0u64;
    let mut end = total.saturating_sub(1);
    let mut partial = false;
    if let Some(range_hdr) = req.headers().get(header::RANGE).and_then(|v| v.to_str().ok()) {
        if let Some(spec) = range_hdr.strip_prefix("bytes=") {
            if let Some((s, e)) = spec.split_once('-') {
                if let Ok(sv) = s.parse::<u64>() {
                    start = sv.min(total.saturating_sub(1));
                    partial = true;
                }
                if !e.is_empty() {
                    if let Ok(ev) = e.parse::<u64>() {
                        end = ev.min(total.saturating_sub(1));
                    }
                }
            }
        }
    }

    let len = if total == 0 { 0 } else { end.saturating_sub(start) + 1 };
    if start > 0 {
        let _ = file.seek(SeekFrom::Start(start)).await;
    }

    let (tx, body_rx) = mpsc::channel::<Result<Frame<Bytes>, std::io::Error>>(16);
    tokio::spawn(async move {
        let mut remaining = len;
        let mut buf = vec![0u8; 256 * 1024];
        while remaining > 0 {
            let want = (remaining as usize).min(buf.len());
            match file.read(&mut buf[..want]).await {
                Ok(0) => break,
                Ok(n) => {
                    remaining -= n as u64;
                    if tx
                        .send(Ok(Frame::data(Bytes::copy_from_slice(&buf[..n]))))
                        .await
                        .is_err()
                    {
                        break;
                    }
                }
                Err(e) => {
                    let _ = tx.send(Err(e)).await;
                    break;
                }
            }
        }
    });

    let encoded = percent_encoding::utf8_percent_encode(
        display_name,
        percent_encoding::NON_ALPHANUMERIC,
    )
    .to_string();
    let ctype = if inline_preview {
        mime_for_path(disk_path)
    } else {
        "application/octet-stream"
    };
    let disp = if inline_preview { "inline" } else { "attachment" };
    let mut builder = Response::builder()
        .status(if partial { StatusCode::PARTIAL_CONTENT } else { StatusCode::OK })
        .header(header::CONTENT_TYPE, ctype)
        .header(header::ACCEPT_RANGES, "bytes")
        .header(header::CONTENT_LENGTH, len.to_string())
        .header(
            header::CONTENT_DISPOSITION,
            format!("{disp}; filename*=UTF-8''{encoded}"),
        );
    if partial && total > 0 {
        builder = builder.header(
            header::CONTENT_RANGE,
            format!("bytes {start}-{end}/{total}"),
        );
    }
    builder.body(ChannelBody { rx: body_rx }.boxed()).unwrap()
}

fn stream_folder_zip_response(disk_path: PathBuf, root_name: String) -> Response<BoxBody> {
    let (tx, body_rx) = mpsc::channel::<Result<Frame<Bytes>, std::io::Error>>(32);
    let root_for_thread = root_name.clone();
    std::thread::spawn(move || {
        let mut zip = StreamZip::new(ChannelWriter::new(tx));
        for entry in WalkDir::new(&disk_path).into_iter().flatten() {
            if entry.file_type().is_file() {
                if let Ok(rel) = entry.path().strip_prefix(&disk_path) {
                    let entry_name = format!(
                        "{}/{}",
                        root_for_thread,
                        rel.to_string_lossy().replace('\\', "/")
                    );
                    let _ = zip.add_file(&entry_name, entry.path());
                }
            }
        }
        let _ = zip.finish();
    });

    let encoded = percent_encoding::utf8_percent_encode(
        &format!("{root_name}.zip"),
        percent_encoding::NON_ALPHANUMERIC,
    )
    .to_string();
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, "application/zip")
        .header(
            header::CONTENT_DISPOSITION,
            format!("attachment; filename*=UTF-8''{encoded}"),
        )
        .body(ChannelBody { rx: body_rx }.boxed())
        .unwrap()
}

fn parse_query(uri: &http::Uri) -> HashMap<String, String> {
    let mut map = HashMap::new();
    if let Some(q) = uri.query() {
        for pair in q.split('&') {
            if let Some((k, v)) = pair.split_once('=') {
                let dk = percent_decode_str(k).decode_utf8_lossy().to_string();
                let dv = percent_decode_str(&v.replace('+', " "))
                    .decode_utf8_lossy()
                    .to_string();
                map.insert(dk, dv);
            } else if !pair.is_empty() {
                let dk = percent_decode_str(pair).decode_utf8_lossy().to_string();
                map.insert(dk, String::new());
            }
        }
    }
    map
}

fn is_proxied_request(req: &Request<Incoming>) -> bool {
    req.headers().contains_key("cf-connecting-ip")
        || req.headers().contains_key("x-forwarded-for")
}

fn extract_request_key(req: &Request<Incoming>) -> Option<String> {
    if let Some(k) = req
        .headers()
        .get("x-droplane-key")
        .or_else(|| req.headers().get("x-droplane-token"))
        .and_then(|v| v.to_str().ok())
    {
        let t = k.trim();
        if !t.is_empty() {
            return Some(t.to_string());
        }
    }
    let q = parse_query(req.uri());
    if let Some(k) = q.get("key").or_else(|| q.get("token")) {
        let t = k.trim();
        if !t.is_empty() {
            return Some(t.to_string());
        }
    }
    if let Some(cookie_hdr) = req.headers().get(header::COOKIE).and_then(|v| v.to_str().ok()) {
        for part in cookie_hdr.split(';') {
            let trimmed = part.trim();
            if let Some(val) = trimmed.strip_prefix("droplane_key=") {
                if !val.trim().is_empty() {
                    return Some(val.trim().to_string());
                }
            }
        }
    }
    None
}

fn is_authorized(req: &Request<Incoming>, remote: SocketAddr, state: &SharedState) -> bool {
    let proxied = is_proxied_request(req);
    if remote.ip().is_loopback() && !proxied {
        return true;
    }
    let path = req.uri().path();
    let is_sensitive = path.starts_with("/api/power")
        || path.starts_with("/api/vault")
        || path.starts_with("/api/phone/sms")
        || path.starts_with("/api/clipboard");
    let st = state.lock().unwrap();
    if let Some(tok) = extract_request_key(req) {
        if st.auth_tokens.contains(&tok)
            || (!st.config.remote_key.is_empty() && tok == st.config.remote_key)
        {
            return true;
        }
    }
    if is_sensitive {
        if !proxied {
            if let Some(did) = req
                .headers()
                .get("x-droplane-device-id")
                .and_then(|v| v.to_str().ok())
            {
                let did = did.trim();
                if !did.is_empty() && st.config.saved_devices.iter().any(|d| d.id == did) {
                    return true;
                }
            }
        }
        return false;
    }
    // On direct local LAN/Tailscale (non-tunneled), keep access effortless with zero PIN.
    // On public internet tunnels (Cloudflare proxy), require the private remote_key.
    if !proxied && st.config.pin.is_empty() {
        return true;
    }
    if proxied && st.config.remote_key.is_empty() {
        return true;
    }
    false
}

async fn read_json_body<T: for<'de> Deserialize<'de>>(req: Request<Incoming>) -> Result<T, String> {
    let bytes = req
        .into_body()
        .collect()
        .await
        .map_err(|e| format!("Body error: {e}"))?
        .to_bytes();
    serde_json::from_slice(&bytes).map_err(|e| format!("Invalid JSON: {e}"))
}

fn sanitize_rel_path(raw: &str) -> PathBuf {
    let mut out = PathBuf::new();
    for seg in raw.replace('\\', "/").split('/') {
        if seg.is_empty() || seg == "." || seg == ".." {
            continue;
        }
        let clean: String = seg
            .chars()
            .map(|c| match c {
                '<' | '>' | ':' | '"' | '|' | '?' | '*' | '\0'..='\x1f' => '_',
                _ => c,
            })
            .collect();
        if !clean.is_empty() && clean != "." && clean != ".." {
            out.push(clean);
        }
    }
    out
}

fn unique_dest_path(target: &Path) -> PathBuf {
    if !target.exists() {
        return target.to_path_buf();
    }
    let parent = target.parent().unwrap_or_else(|| Path::new("."));
    let stem = target
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("file");
    let ext = target
        .extension()
        .and_then(|e| e.to_str())
        .map(|e| format!(".{e}"))
        .unwrap_or_default();
    let mut n = 1usize;
    loop {
        let cand = parent.join(format!("{stem} ({n}){ext}"));
        if !cand.exists() {
            return cand;
        }
        n += 1;
    }
}

struct ChannelWriter {
    tx: mpsc::Sender<Result<Frame<Bytes>, std::io::Error>>,
    buf: Vec<u8>,
}

impl ChannelWriter {
    fn new(tx: mpsc::Sender<Result<Frame<Bytes>, std::io::Error>>) -> Self {
        Self {
            tx,
            buf: Vec::with_capacity(64 * 1024),
        }
    }
    fn flush_buf(&mut self) -> std::io::Result<()> {
        if !self.buf.is_empty() {
            let chunk = Bytes::from(std::mem::take(&mut self.buf));
            self.buf.reserve(64 * 1024);
            self.tx
                .blocking_send(Ok(Frame::data(chunk)))
                .map_err(|_| std::io::Error::new(std::io::ErrorKind::BrokenPipe, "client closed"))?;
        }
        Ok(())
    }
}

impl Write for ChannelWriter {
    fn write(&mut self, data: &[u8]) -> std::io::Result<usize> {
        self.buf.extend_from_slice(data);
        if self.buf.len() >= 64 * 1024 {
            self.flush_buf()?;
        }
        Ok(data.len())
    }
    fn flush(&mut self) -> std::io::Result<()> {
        self.flush_buf()
    }
}

impl Drop for ChannelWriter {
    fn drop(&mut self) {
        let _ = self.flush_buf();
    }
}

const CRC32_TABLE: [u32; 256] = {
    let mut t = [0u32; 256];
    let mut i = 0;
    while i < 256 {
        let mut c = i as u32;
        let mut k = 0;
        while k < 8 {
            c = if (c & 1) != 0 { 0xedb8_8320 ^ (c >> 1) } else { c >> 1 };
            k += 1;
        }
        t[i] = c;
        i += 1;
    }
    t
};

fn crc32_update(mut crc: u32, data: &[u8]) -> u32 {
    crc = !crc;
    for &b in data {
        crc = CRC32_TABLE[((crc ^ (b as u32)) & 0xff) as usize] ^ (crc >> 8);
    }
    !crc
}

struct ZipEntryMeta {
    name: Vec<u8>,
    crc: u32,
    size: u32,
    offset: u32,
}

struct StreamZip<W: Write> {
    w: W,
    pos: u64,
    entries: Vec<ZipEntryMeta>,
}

impl<W: Write> StreamZip<W> {
    fn new(w: W) -> Self {
        Self { w, pos: 0, entries: Vec::new() }
    }

    fn write_all(&mut self, data: &[u8]) -> std::io::Result<()> {
        self.w.write_all(data)?;
        self.pos += data.len() as u64;
        Ok(())
    }

    fn add_file(&mut self, name: &str, disk_path: &Path) -> std::io::Result<()> {
        let Ok(mut f) = std::fs::File::open(disk_path) else {
            return Ok(());
        };
        let name_bytes = name.as_bytes();
        let offset = self.pos as u32;

        // Local file header with UTF-8 + Data Descriptor flags (0x0808), Stored (0)
        let mut lh = Vec::with_capacity(30 + name_bytes.len());
        lh.extend_from_slice(&0x0403_4b50u32.to_le_bytes());
        lh.extend_from_slice(&20u16.to_le_bytes());
        lh.extend_from_slice(&0x0808u16.to_le_bytes());
        lh.extend_from_slice(&0u16.to_le_bytes());
        lh.extend_from_slice(&0u32.to_le_bytes()); // mod time/date
        lh.extend_from_slice(&0u32.to_le_bytes()); // crc
        lh.extend_from_slice(&0u32.to_le_bytes()); // comp
        lh.extend_from_slice(&0u32.to_le_bytes()); // uncomp
        lh.extend_from_slice(&(name_bytes.len() as u16).to_le_bytes());
        lh.extend_from_slice(&0u16.to_le_bytes());
        lh.extend_from_slice(name_bytes);
        self.write_all(&lh)?;

        let mut crc = 0u32;
        let mut size = 0u32;
        let mut buf = [0u8; 64 * 1024];
        loop {
            let n = std::io::Read::read(&mut f, &mut buf)?;
            if n == 0 {
                break;
            }
            crc = crc32_update(crc, &buf[..n]);
            size = size.wrapping_add(n as u32);
            self.write_all(&buf[..n])?;
        }

        // Data descriptor
        let mut dd = Vec::with_capacity(16);
        dd.extend_from_slice(&0x0807_4b50u32.to_le_bytes());
        dd.extend_from_slice(&crc.to_le_bytes());
        dd.extend_from_slice(&size.to_le_bytes());
        dd.extend_from_slice(&size.to_le_bytes());
        self.write_all(&dd)?;

        self.entries.push(ZipEntryMeta {
            name: name_bytes.to_vec(),
            crc,
            size,
            offset,
        });
        Ok(())
    }

    fn finish(mut self) -> std::io::Result<()> {
        let cd_offset = self.pos as u32;
        for e in &self.entries {
            let mut cd = Vec::with_capacity(46 + e.name.len());
            cd.extend_from_slice(&0x0201_4b50u32.to_le_bytes());
            cd.extend_from_slice(&20u16.to_le_bytes());
            cd.extend_from_slice(&20u16.to_le_bytes());
            cd.extend_from_slice(&0x0808u16.to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u32.to_le_bytes());
            cd.extend_from_slice(&e.crc.to_le_bytes());
            cd.extend_from_slice(&e.size.to_le_bytes());
            cd.extend_from_slice(&e.size.to_le_bytes());
            cd.extend_from_slice(&(e.name.len() as u16).to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u32.to_le_bytes());
            cd.extend_from_slice(&e.offset.to_le_bytes());
            cd.extend_from_slice(&e.name);
            self.w.write_all(&cd)?;
            self.pos += cd.len() as u64;
        }
        let cd_size = (self.pos as u32).saturating_sub(cd_offset);
        let count = self.entries.len() as u16;
        let mut eocd = Vec::with_capacity(22);
        eocd.extend_from_slice(&0x0605_4b50u32.to_le_bytes());
        eocd.extend_from_slice(&0u16.to_le_bytes());
        eocd.extend_from_slice(&0u16.to_le_bytes());
        eocd.extend_from_slice(&count.to_le_bytes());
        eocd.extend_from_slice(&count.to_le_bytes());
        eocd.extend_from_slice(&cd_size.to_le_bytes());
        eocd.extend_from_slice(&cd_offset.to_le_bytes());
        eocd.extend_from_slice(&0u16.to_le_bytes());
        self.w.write_all(&eocd)?;
        self.w.flush()
    }
}

#[derive(serde::Serialize, serde::Deserialize, Clone, Debug)]
struct PersistedOfferItem {
    id: String,
    name: String,
    size: u64,
    is_dir: bool,
    file_count: usize,
    ext: String,
    disk_path: String,
}

#[derive(serde::Serialize, serde::Deserialize, Clone, Debug)]
struct PersistedOffer {
    id: String,
    target_device_id: Option<String>,
    target_name: String,
    sender_name: String,
    total_size: u64,
    items: Vec<PersistedOfferItem>,
    created_at: u64,
    #[serde(default)]
    delivered_to_phone: bool,
}

#[derive(serde::Serialize, serde::Deserialize, Clone, Debug, Default)]
struct PendingPhoneStore {
    #[serde(default)]
    offers: Vec<PersistedOffer>,
    #[serde(default)]
    undelivered_clip_ids: Vec<String>,
}

static PENDING_PHONE_STORE: std::sync::OnceLock<std::sync::Mutex<PendingPhoneStore>> =
    std::sync::OnceLock::new();

fn pending_store_path() -> PathBuf {
    win::app_data_dir().join("pending_to_phone.json")
}

fn pending_store() -> &'static std::sync::Mutex<PendingPhoneStore> {
    PENDING_PHONE_STORE.get_or_init(|| {
        let p = pending_store_path();
        let loaded = std::fs::read_to_string(&p)
            .ok()
            .and_then(|s| serde_json::from_str::<PendingPhoneStore>(&s).ok())
            .unwrap_or_default();
        std::sync::Mutex::new(loaded)
    })
}

fn save_pending_store(store: &PendingPhoneStore) {
    let target = pending_store_path();
    if let Some(parent) = target.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let tmp = target.with_extension("json.tmp");
    if let Ok(json) = serde_json::to_string_pretty(store) {
        if std::fs::write(&tmp, json.as_bytes()).is_ok() {
            if std::fs::rename(&tmp, &target).is_err() {
                let _ = std::fs::write(&target, json.as_bytes());
                let _ = std::fs::remove_file(&tmp);
            }
        }
    }
}

fn has_online_mobile(st: &AppState) -> bool {
    st.device_views()
        .iter()
        .any(|d| d.online && d.device_type == "mobile")
}

fn sync_offers_to_pending_store(offers: &[SendOffer]) {
    let mut ps = pending_store().lock().unwrap();
    ps.offers = offers
        .iter()
        .map(|o| PersistedOffer {
            id: o.id.clone(),
            target_device_id: o.target_device_id.clone(),
            target_name: o.target_name.clone(),
            sender_name: o.sender_name.clone(),
            total_size: o.total_size,
            items: o
                .items
                .iter()
                .map(|i| PersistedOfferItem {
                    id: i.id.clone(),
                    name: i.name.clone(),
                    size: i.size,
                    is_dir: i.is_dir,
                    file_count: i.file_count,
                    ext: i.ext.clone(),
                    disk_path: i.disk_path.to_string_lossy().to_string(),
                })
                .collect(),
            created_at: o.created_at,
            delivered_to_phone: false,
        })
        .collect();
    save_pending_store(&ps);
}

fn restore_pending_offers(st: &mut AppState) {
    let persisted = {
        let ps = pending_store().lock().unwrap();
        ps.offers.clone()
    };
    let mut restored = Vec::new();
    for o in persisted {
        let items: Vec<OfferItem> = o
            .items
            .into_iter()
            .filter(|i| Path::new(&i.disk_path).exists())
            .map(|i| OfferItem {
                id: i.id,
                name: i.name,
                size: i.size,
                is_dir: i.is_dir,
                file_count: i.file_count,
                ext: i.ext,
                disk_path: PathBuf::from(i.disk_path),
            })
            .collect();
        if !items.is_empty() {
            let total_size = items.iter().map(|i| i.size).sum();
            restored.push(SendOffer {
                id: o.id,
                target_device_id: o.target_device_id,
                target_name: o.target_name,
                sender_name: o.sender_name,
                total_size,
                items,
                created_at: o.created_at,
            });
        }
    }
    st.offers = restored;
    sync_offers_to_pending_store(&st.offers);
}

fn mark_clip_undelivered(clip_id: &str) {
    let mut ps = pending_store().lock().unwrap();
    if !ps.undelivered_clip_ids.iter().any(|x| x == clip_id) {
        ps.undelivered_clip_ids.insert(0, clip_id.to_string());
        if ps.undelivered_clip_ids.len() > 80 {
            ps.undelivered_clip_ids.truncate(80);
        }
        save_pending_store(&ps);
    }
}

fn mark_clips_delivered(ids: Option<&[String]>) -> bool {
    let mut ps = pending_store().lock().unwrap();
    let before = ps.undelivered_clip_ids.len();
    match ids {
        Some(list) if !list.is_empty() => {
            ps.undelivered_clip_ids
                .retain(|id| !list.iter().any(|ack| ack == id));
        }
        _ => {
            ps.undelivered_clip_ids.clear();
        }
    }
    let changed = ps.undelivered_clip_ids.len() != before;
    if changed {
        save_pending_store(&ps);
    }
    changed
}

fn remove_clip_from_pending(clip_id: &str) {
    let mut ps = pending_store().lock().unwrap();
    let before = ps.undelivered_clip_ids.len();
    ps.undelivered_clip_ids.retain(|id| id != clip_id);
    if ps.undelivered_clip_ids.len() != before {
        save_pending_store(&ps);
    }
}

fn clear_pending_clips() {
    let mut ps = pending_store().lock().unwrap();
    if !ps.undelivered_clip_ids.is_empty() {
        ps.undelivered_clip_ids.clear();
        save_pending_store(&ps);
    }
}

fn prune_pending_clips(clipboard: &[ClipboardItem]) {
    let mut ps = pending_store().lock().unwrap();
    let before = ps.undelivered_clip_ids.len();
    ps.undelivered_clip_ids
        .retain(|id| clipboard.iter().any(|c| &c.id == id));
    if ps.undelivered_clip_ids.len() != before {
        save_pending_store(&ps);
    }
}

fn pending_clip_ids_snapshot() -> Vec<String> {
    pending_store().lock().unwrap().undelivered_clip_ids.clone()
}

fn annotate_clipboard_item(item: &ClipboardItem, pending_ids: &[String]) -> serde_json::Value {
    let mut v = serde_json::to_value(item).unwrap_or_else(|_| serde_json::json!({}));
    let delivered = item.sender_type == "mobile" || !pending_ids.iter().any(|id| id == &item.id);
    if let Some(obj) = v.as_object_mut() {
        obj.insert(
            "delivered_to_phone".to_string(),
            serde_json::Value::Bool(delivered),
        );
    }
    v
}

fn annotate_clipboard_items(items: &[ClipboardItem], pending_ids: &[String]) -> serde_json::Value {
    serde_json::Value::Array(
        items
            .iter()
            .map(|i| annotate_clipboard_item(i, pending_ids))
            .collect(),
    )
}

pub fn spawn_server(
    state: SharedState,
    port: u16,
    on_open_window: Arc<dyn Fn() + Send + Sync>,
    on_tray_toggle: Arc<dyn Fn(bool) + Send + Sync>,
    on_quit: Arc<dyn Fn() + Send + Sync>,
) {
    {
        let mut st = state.lock().unwrap();
        restore_pending_offers(&mut st);
        prune_pending_clips(&st.clipboard);
    }
    std::thread::spawn(move || {
        let rt = tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .build()
            .expect("Failed creating tokio runtime");

        rt.block_on(async move {
            let addr = SocketAddr::from(([0, 0, 0, 0], port));
            let listener = match TcpListener::bind(addr).await {
                Ok(l) => l,
                Err(e) => {
                    eprintln!("Failed binding port {port}: {e}");
                    return;
                }
            };

            // Periodic auto-cleanup of old chat media (runs on startup and every 6 hours)
            let st_clean = Arc::clone(&state);
            tokio::spawn(async move {
                let mut tick = tokio::time::interval(std::time::Duration::from_secs(6 * 3600));
                loop {
                    tick.tick().await;
                    let mut st = st_clean.lock().unwrap();
                    let _ = cleanup_old_chat_media(&mut st);
                }
            });

            // UDP Auto-Discovery responder (port 4749) + proactive LAN beacon (port 4751)
            let st_udp = Arc::clone(&state);
            tokio::spawn(async move {
                let Ok(sock) = UdpSocket::bind("0.0.0.0:4749").await else { return };
                let _ = sock.set_broadcast(true);
                let mut buf = [0u8; 512];
                loop {
                    let Ok((len, from)) = sock.recv_from(&mut buf).await else { continue };
                    let msg = std::str::from_utf8(&buf[..len]).unwrap_or("");
                    if msg.contains("DROPLANE_DISCOVER") {
                        let (name, http_port, pc_id) = {
                            let st = st_udp.lock().unwrap();
                            (st.config.device_name.clone(), st.config.port, st.config.pc_id.clone())
                        };
                        let ips = win::detect_all_lan_ips();
                        let reply = serde_json::json!({
                            "app": "DropLane",
                            "pc_id": pc_id,
                            "name": name,
                            "port": http_port,
                            "ips": ips,
                        })
                        .to_string();
                        let _ = sock.send_to(reply.as_bytes(), from).await;
                    }
                }
            });
            let st_beacon = Arc::clone(&state);
            tokio::spawn(async move {
                let Ok(sock) = UdpSocket::bind("0.0.0.0:0").await else { return };
                let _ = sock.set_broadcast(true);
                let mut tick = tokio::time::interval(std::time::Duration::from_millis(1500));
                loop {
                    tick.tick().await;
                    let (name, http_port, pc_id) = {
                        let st = st_beacon.lock().unwrap();
                        (st.config.device_name.clone(), st.config.port, st.config.pc_id.clone())
                    };
                    let ips = win::detect_all_lan_ips();
                    let payload = serde_json::json!({
                        "app": "DropLane",
                        "pc_id": pc_id,
                        "name": name,
                        "port": http_port,
                        "ips": ips,
                    })
                    .to_string();
                    let bytes = payload.as_bytes();
                    let _ = sock.send_to(bytes, "255.255.255.255:4751").await;
                    for ip in &ips {
                        let parts: Vec<&str> = ip.split('.').collect();
                        if parts.len() == 4 {
                            let directed = format!("{}.{}.{}.255:4751", parts[0], parts[1], parts[2]);
                            let _ = sock.send_to(bytes, &directed).await;
                        }
                    }
                }
            });

            loop {
                let Ok((stream, remote)) = listener.accept().await else {
                    continue;
                };
                let _ = stream.set_nodelay(true);
                let io = TokioIo::new(stream);
                let st = Arc::clone(&state);
                let wake = Arc::clone(&on_open_window);
                let tray_cb = Arc::clone(&on_tray_toggle);
                let quit = Arc::clone(&on_quit);

                tokio::spawn(async move {
                    let svc = service_fn(move |req| {
                        handle_request(
                            req,
                            remote,
                            Arc::clone(&st),
                            Arc::clone(&wake),
                            Arc::clone(&tray_cb),
                            Arc::clone(&quit),
                        )
                    });
                    let _ = http1::Builder::new()
                        .max_buf_size(512 * 1024)
                        .serve_connection(io, svc)
                        .await;
                });
            }
        });
    });
}

async fn handle_request(
    req: Request<Incoming>,
    remote: SocketAddr,
    state: SharedState,
    on_open_window: Arc<dyn Fn() + Send + Sync>,
    on_tray_toggle: Arc<dyn Fn(bool) + Send + Sync>,
    on_quit: Arc<dyn Fn() + Send + Sync>,
) -> Result<Response<BoxBody>, Infallible> {
    let method = req.method().clone();
    let path = req.uri().path().to_string();
    let is_host = remote.ip().is_loopback() && !is_proxied_request(&req);

    // Public static / PWA / auth endpoints
    match (method.clone(), path.as_str()) {
        (Method::GET, "/") | (Method::GET, "/index.html") => {
            let mut resp = text_resp(StatusCode::OK, "text/html; charset=utf-8", INDEX_HTML);
            let q = parse_query(req.uri());
            if let Some(k) = q.get("key") {
                let rk = state.lock().unwrap().config.remote_key.clone();
                if !rk.is_empty() && k.trim() == rk {
                    let secure_attr = if is_proxied_request(&req) { "; Secure" } else { "" };
                    if let Ok(hv) = http::HeaderValue::from_str(&format!(
                        "droplane_key={rk}; Path=/; HttpOnly; SameSite=Lax{secure_attr}; Max-Age=2592000"
                    )) {
                        resp.headers_mut().insert(header::SET_COOKIE, hv);
                    }
                }
            }
            return Ok(resp);
        }
        (Method::GET, "/style.css") => {
            return Ok(text_resp(StatusCode::OK, "text/css; charset=utf-8", STYLE_CSS));
        }
        (Method::GET, "/app.js") => {
            return Ok(text_resp(
                StatusCode::OK,
                "application/javascript; charset=utf-8",
                APP_JS,
            ));
        }
        (Method::GET, "/icon-192.png") => {
            return Ok(Response::builder()
                .status(StatusCode::OK)
                .header(header::CONTENT_TYPE, "image/png")
                .header(header::CACHE_CONTROL, "no-cache")
                .body(full_bytes(ICON_192))
                .unwrap());
        }
        (Method::GET, "/icon-512.png") => {
            return Ok(Response::builder()
                .status(StatusCode::OK)
                .header(header::CONTENT_TYPE, "image/png")
                .header(header::CACHE_CONTROL, "no-cache")
                .body(full_bytes(ICON_512))
                .unwrap());
        }
        (Method::GET, "/favicon.ico") => {
            return Ok(Response::builder()
                .status(StatusCode::OK)
                .header(header::CONTENT_TYPE, "image/x-icon")
                .header(header::CACHE_CONTROL, "no-cache")
                .body(full_bytes(ICON_ICO))
                .unwrap());
        }
        (Method::GET, "/icon.svg") => {
            return Ok(text_resp(StatusCode::OK, "image/svg+xml", ICON_SVG));
        }
        (Method::GET, "/manifest.json") => {
            let name = state.lock().unwrap().config.device_name.clone();
            let manifest = serde_json::json!({
                "id": "/?v=14",
                "name": format!("DropLane ({name})"),
                "short_name": "DropLane",
                "description": "Fast Phone & PC File Transfer",
                "start_url": "/?saved=1",
                "scope": "/",
                "display": "standalone",
                "background_color": "#f5f8fa",
                "theme_color": "#0094c6",
                "icons": [
                    { "src": "/icon-192.png?v=14", "sizes": "192x192", "type": "image/png", "purpose": "any" },
                    { "src": "/icon-512.png?v=14", "sizes": "512x512", "type": "image/png", "purpose": "any" },
                    { "src": "/icon.svg?v=14", "sizes": "any", "type": "image/svg+xml" }
                ]
            });
            return Ok(text_resp(
                StatusCode::OK,
                "application/manifest+json; charset=utf-8",
                manifest.to_string(),
            ));
        }
        (Method::GET, "/sw.js") => {
            let sw = r#"
const CACHE = 'droplane-v19';
self.addEventListener('install', (e) => {
  self.skipWaiting();
});
self.addEventListener('activate', (e) => {
  e.waitUntil(
    caches.keys().then((keys) => Promise.all(keys.filter((k) => k !== CACHE).map((k) => caches.delete(k))))
      .then(() => self.clients.claim())
  );
});
self.addEventListener('fetch', (e) => {
  return;
});
"#;
            return Ok(text_resp(
                StatusCode::OK,
                "application/javascript; charset=utf-8",
                sw,
            ));
        }
        (Method::GET, "/DropLane.apk") => {
            const DROPLANE_APK: &[u8] = include_bytes!("../DropLane.apk");
            return Ok(Response::builder()
                .status(StatusCode::OK)
                .header(header::CONTENT_TYPE, "application/vnd.android.package-archive")
                .header(header::CONTENT_DISPOSITION, "attachment; filename=\"DropLane.apk\"")
                .header(header::CONTENT_LENGTH, DROPLANE_APK.len().to_string())
                .body(full_bytes(DROPLANE_APK))
                .unwrap());
        }
        (Method::GET, "/api/health") => {
            return Ok(json_resp(
                StatusCode::OK,
                serde_json::json!({ "ok": true, "app": "DropLane", "version": "4.9.0" }),
            ));
        }
        (Method::GET, "/api/qr") => {
            let q = parse_query(req.uri());
            let text = q
                .get("text")
                .or_else(|| q.get("url"))
                .cloned()
                .unwrap_or_default();
            if q.get("format").map(|s| s.as_str()) == Some("json") {
                if let Some(mat) = qr::encode_matrix(&text) {
                    return Ok(json_resp(
                        StatusCode::OK,
                        serde_json::json!({ "size": mat.len(), "matrix": mat }),
                    ));
                }
            } else if let Some(svg) = qr::render_svg(&text) {
                return Ok(text_resp(StatusCode::OK, "image/svg+xml; charset=utf-8", svg));
            }
            return Ok(json_resp(
                StatusCode::BAD_REQUEST,
                serde_json::json!({ "error": "Text too long for QR" }),
            ));
        }
        (Method::POST, "/api/auth/verify") => {
            #[derive(Deserialize)]
            struct Body {
                pin: String,
            }
            let Ok(b) = read_json_body::<Body>(req).await else {
                return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "ok": false })));
            };
            let mut st = state.lock().unwrap();
            if st.config.pin.is_empty() || st.config.pin == b.pin.trim() {
                let tok = next_id("tok");
                st.auth_tokens.insert(tok.clone());
                return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "token": tok })));
            }
            return Ok(json_resp(
                StatusCode::UNAUTHORIZED,
                serde_json::json!({ "ok": false, "error": "Wrong PIN" }),
            ));
        }
        (Method::GET, "/api/info") => {
            let authorized = is_authorized(&req, remote, &state);
            let q = parse_query(req.uri());
            let q_dev_id = q.get("device_id").cloned();
            let ips = win::detect_all_lan_ips();
            let hostname = win::pc_hostname().to_lowercase();
            let mut st = state.lock().unwrap();
            if let Some(ts) = st.shutdown_at_ms {
                if now_ms() >= ts {
                    st.shutdown_at_ms = None;
                }
            }
            let port = st.config.port;
            let lan_urls: Vec<String> = ips
                .iter()
                .filter(|ip| !win::is_tailscale_ip(ip))
                .map(|ip| format!("http://{ip}:{port}"))
                .collect();
            let tailscale_urls: Vec<String> = ips
                .iter()
                .filter(|ip| win::is_tailscale_ip(ip))
                .map(|ip| format!("http://{ip}:{port}"))
                .collect();
            let all_urls: Vec<String> = ips.iter().map(|ip| format!("http://{ip}:{port}")).collect();
            let local_hostname_url = format!("http://{hostname}.local:{port}");
            if !authorized {
                return Ok(json_resp(
                    StatusCode::OK,
                    serde_json::json!({
                        "pc_id": st.config.pc_id,
                        "device_name": st.config.device_name,
                        "port": port,
                        "is_host": false,
                        "authorized": false,
                    }),
                ));
            }
            let approved = if is_host {
                true
            } else if let Some(ref did) = q_dev_id {
                st.is_device_approved(did)
            } else {
                true
            };
            let device_camera_sync = q_dev_id
                .as_deref()
                .and_then(|did| st.config.saved_devices.iter().find(|d| d.id == did))
                .map(|d| d.camera_sync)
                .unwrap_or(st.config.auto_camera_sync);
            let devices = st.device_views();
            let pending_devices: Vec<_> = st.pending_devices.values().cloned().collect();
            let remote_url_now = st.config.remote_url.clone();
            let remote_key_now = if is_host { st.config.remote_key.clone() } else { String::new() };
            let peer_devices = if is_host { st.config.peer_devices.clone() } else { Vec::new() };
            let invite_url = if is_host && !remote_url_now.is_empty() && !remote_key_now.is_empty() {
                format!("{remote_url_now}/?key={remote_key_now}")
            } else {
                remote_url_now.clone()
            };
            let synced_count = st.synced_photos.len();
            let ret_days = st.config.chat_media_retention_days;
            let vol_info = crate::audio::get_master_volume().ok();
            let phone_online = has_online_mobile(&st);
            let pending_clip_ids = pending_clip_ids_snapshot();
            let annotated_clipboard = annotate_clipboard_items(&st.clipboard, &pending_clip_ids);
            let pending_clip_count = st
                .clipboard
                .iter()
                .filter(|c| c.sender_type != "mobile" && pending_clip_ids.iter().any(|id| id == &c.id))
                .count();
            let pending_to_phone_count = st.offers.len() + pending_clip_count;
            let resp = json_resp(
                StatusCode::OK,
                serde_json::json!({
                    "pc_id": st.config.pc_id,
                    "device_name": st.config.device_name,
                    "hostname": win::pc_hostname(),
                    "port": port,
                    "is_host": is_host,
                    "approved": approved,
                    "authorized": true,
                    "lan_urls": if lan_urls.is_empty() { all_urls } else { lan_urls },
                    "tailscale_urls": tailscale_urls,
                    "local_hostname_url": local_hostname_url,
                    "save_dir": st.config.save_dir.clone(),
                    "recent_folders": if is_host { st.config.recent_folders.clone() } else { Vec::new() },
                    "auto_accept": st.config.auto_accept,
                    "skip_duplicates": st.config.skip_duplicates,
                    "sound_enabled": st.config.sound_enabled,
                    "receive_paused": st.config.receive_paused,
                    "auto_sort_files": st.config.auto_sort_files,
                    "auto_unzip": st.config.auto_unzip,
                    "auto_open_links": st.config.auto_open_links,
                    "allow_remote_power": st.config.allow_remote_power,
                    "sendto_mode": st.config.sendto_mode,
                    "use_droplane_subfolder": st.config.use_droplane_subfolder,
                    "auto_start_enabled": win::is_autostart_enabled(),
                    "auto_camera_sync": device_camera_sync,
                    "otp_auto_chat": st.config.otp_auto_chat,
                    "chat_media_retention_days": ret_days,
                    "folder_rules": st.config.folder_rules,
                    "mirror_sync_enabled": st.config.mirror_sync_enabled,
                    "mirror_sync_dir": st.config.mirror_sync_dir,
                    "remote_url": remote_url_now,
                    "remote_key": remote_key_now,
                    "remote_invite_url": invite_url,
                    "peer_devices": peer_devices,
                    "synced_photos_count": synced_count,
                    "theme": st.config.theme,
                    "devices": devices,
                    "pending_devices": if is_host { pending_devices } else { Vec::new() },
                    "selection": if is_host { st.selection.clone() } else { Vec::new() },
                    "transfers": st.transfers,
                    "offers": st.offers,
                    "clipboard": annotated_clipboard,
                    "phone_online": phone_online,
                    "pending_to_phone_count": pending_to_phone_count,
                    "phone_notifications": st.phone_notifications,
                    "sms_messages": st.sms_messages,
                    "shutdown_at_ms": st.shutdown_at_ms,
                    "keep_awake": win::is_keep_awake(),
                    "pc_volume": vol_info.map(|(l, m)| serde_json::json!({ "level": l, "muted": m })),
                    "phone_battery": {
                        "level": st.phone_battery_level,
                        "charging": st.phone_battery_charging,
                    },
                    "last_phone_location": if is_host { st.last_phone_location.clone() } else { None },
                    "pc_audio_active": crate::audio::PC_AUDIO_ACTIVE.load(std::sync::atomic::Ordering::Relaxed),
                    "active_tab_hint": st.active_tab_hint,
                }),
            );
            drop(st);
            return Ok(resp);
        }
        _ => {}
    }

    // Public Single-File Burn / Expiring Share Link Download
    if method == Method::GET && path.starts_with("/s/") {
        let token = path.trim_start_matches("/s/");
        let found = {
            let mut st = state.lock().unwrap();
            let now = now_ms();
            st.share_links.retain(|_, v| v.expires_at > now);
            if let Some(link) = st.share_links.get_mut(token) {
                let p = link.disk_path.clone();
                let n = link.name.clone();
                let mut remove = false;
                if let Some(rem) = link.remaining_downloads.as_mut() {
                    if *rem <= 1 {
                        remove = true;
                    } else {
                        *rem -= 1;
                    }
                }
                if remove {
                    st.share_links.remove(token);
                }
                Some((p, n))
            } else {
                None
            }
        };
        if let Some((disk_path, name)) = found {
            return Ok(stream_file_response(&req, &disk_path, &name, false).await);
        }
        return Ok(text_resp(
            StatusCode::GONE,
            "text/html; charset=utf-8",
            "<h3>This SwiftShare link has expired or reached its download limit.</h3>",
        ));
    }

    // All remaining /api/* routes require authorization
    if !is_authorized(&req, remote, &state) {
        return Ok(json_resp(
            StatusCode::UNAUTHORIZED,
            serde_json::json!({ "error": "Unauthorized" }),
        ));
    }

    // SSE real-time stream
    if method == Method::GET && path == "/api/events" {
        let q = parse_query(req.uri());
        let dev_id = q
            .get("device_id")
            .cloned()
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| next_id("dev"));
        let dev_name = q.get("name").cloned().unwrap_or_else(|| "My Phone".to_string());
        let dev_type = q.get("type").cloned().unwrap_or_else(|| "mobile".to_string());
        let phone_port: u16 = q.get("phone_port").and_then(|s| s.parse().ok()).unwrap_or(0);
        let is_client_device = !is_host && dev_id != state.lock().unwrap().config.pc_id;

        let (needs_approval, rx, initial_pending_offers, initial_pending_clips) = {
            let mut st = state.lock().unwrap();
            if is_client_device {
                // Silently register the device on SSE connect so opening both apps never spams approval popups.
                // Approval prompts are only triggered when a transfer is actually initiated.
                st.upsert_connected_device(&dev_id, &dev_name, &dev_type, &remote.ip().to_string(), phone_port);
                let devs = st.device_views();
                st.emit_sse("devices_updated", serde_json::json!({ "devices": devs }));
                let matching_offers: Vec<SendOffer> = st
                    .offers
                    .iter()
                    .filter(|o| {
                        o.target_device_id
                            .as_deref()
                            .map(|t| t.is_empty() || t == dev_id)
                            .unwrap_or(true)
                    })
                    .cloned()
                    .collect();
                let pending_ids = pending_clip_ids_snapshot();
                let has_pending_clips = st.clipboard.iter().any(|c| {
                    c.sender_type != "mobile" && pending_ids.iter().any(|id| id == &c.id)
                });
                let clips_payload = if has_pending_clips {
                    Some(annotate_clipboard_items(&st.clipboard, &pending_ids))
                } else {
                    None
                };
                (false, Some(st.sse_tx.subscribe()), matching_offers, clips_payload)
            } else {
                (false, Some(st.sse_tx.subscribe()), Vec::new(), None)
            }
        };
        if needs_approval {
            return Ok(json_resp(
                StatusCode::FORBIDDEN,
                serde_json::json!({ "ok": false, "pending_approval": true, "error": "Waiting for approval on PC" }),
            ));
        }
        let mut rx = rx.unwrap();

        let (tx, body_rx) = mpsc::channel::<Result<Frame<Bytes>, std::io::Error>>(64);
        let st_cleanup = Arc::clone(&state);
        let dev_id_clone = dev_id.clone();

        tokio::spawn(async move {
            let init_msg = format!(
                "event: connected\ndata: {}\n\n",
                serde_json::json!({ "device_id": dev_id_clone })
            );
            if tx.send(Ok(Frame::data(Bytes::from(init_msg)))).await.is_err() {
                if is_client_device {
                    let mut st = st_cleanup.lock().unwrap();
                    st.disconnect_device_stream(&dev_id_clone);
                    let devs = st.device_views();
                    st.emit_sse("devices_updated", serde_json::json!({ "devices": devs }));
                }
                return;
            }

            // Immediately replay any persisted PC -> Phone offers and undelivered chat/clipboard items
            for off in initial_pending_offers {
                let payload = serde_json::json!({
                    "event": "offer_created",
                    "data": { "offer": off }
                });
                let sse_line = format!("data: {payload}\n\n");
                if tx.send(Ok(Frame::data(Bytes::from(sse_line)))).await.is_err() {
                    break;
                }
            }
            if let Some(clips) = initial_pending_clips {
                let payload = serde_json::json!({
                    "event": "clipboard_updated",
                    "data": { "items": clips }
                });
                let sse_line = format!("data: {payload}\n\n");
                let _ = tx.send(Ok(Frame::data(Bytes::from(sse_line)))).await;
            }

            let mut keepalive = tokio::time::interval(std::time::Duration::from_secs(15));

            loop {
                tokio::select! {
                    _ = keepalive.tick() => {
                        if tx.send(Ok(Frame::data(Bytes::from_static(b": keepalive\n\n")))).await.is_err() {
                            break;
                        }
                    }
                    res = rx.recv() => {
                        match res {
                            Ok(payload) => {
                                let sse_line = format!("data: {payload}\n\n");
                                if tx.send(Ok(Frame::data(Bytes::from(sse_line)))).await.is_err() {
                                    break;
                                }
                            }
                            Err(tokio::sync::broadcast::error::RecvError::Lagged(_)) => continue,
                            Err(_) => break,
                        }
                    }
                }
            }

            if is_client_device {
                let mut st = st_cleanup.lock().unwrap();
                st.disconnect_device_stream(&dev_id_clone);
                let devs = st.device_views();
                st.emit_sse("devices_updated", serde_json::json!({ "devices": devs }));
            }
        });

        let body = ChannelBody { rx: body_rx }.boxed();
        return Ok(Response::builder()
            .status(StatusCode::OK)
            .header(header::CONTENT_TYPE, "text/event-stream")
            .header(header::CACHE_CONTROL, "no-cache")
            .header(header::CONNECTION, "keep-alive")
            .body(body)
            .unwrap());
    }

    // Device pairing / update / delete
    if method == Method::POST && path == "/api/device/rename" {
        #[derive(Deserialize)]
        struct Body {
            id: String,
            name: String,
            device_type: Option<String>,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let mut st = state.lock().unwrap();
        if let Some(d) = st.config.saved_devices.iter_mut().find(|x| x.id == b.id) {
            if !b.name.trim().is_empty() {
                d.name = b.name.trim().chars().take(36).collect();
            }
            if let Some(dt) = &b.device_type {
                d.device_type = dt.clone();
            }
        }
        if let Some(o) = st.online_devices.get_mut(&b.id) {
            if !b.name.trim().is_empty() {
                o.name = b.name.trim().chars().take(36).collect();
            }
            if let Some(dt) = &b.device_type {
                o.device_type = dt.clone();
            }
        }
        st.save_config();
        let devs = st.device_views();
        let saved_devs = st.config.saved_devices.clone();
        let mode = st.config.sendto_mode.clone();
        st.emit_sse("devices_updated", serde_json::json!({ "devices": devs }));
        tokio::task::spawn_blocking(move || win::sync_device_sendto_shortcuts(&saved_devs, &mode));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "devices": devs })));
    }

    if is_host && method == Method::POST && path == "/api/devices/approve" {
        #[derive(Deserialize)]
        struct Body {
            id: String,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let mut st = state.lock().unwrap();
        let ok = st.approve_pending_device(&b.id);
        let devs = st.device_views();
        let pend: Vec<_> = st.pending_devices.values().cloned().collect();
        let saved_devs = st.config.saved_devices.clone();
        let mode = st.config.sendto_mode.clone();
        st.emit_sse("devices_updated", serde_json::json!({ "devices": devs }));
        st.emit_sse("pending_devices_updated", serde_json::json!({ "pending": pend }));
        st.emit_sse("device_approved", serde_json::json!({ "id": b.id }));
        tokio::task::spawn_blocking(move || win::sync_device_sendto_shortcuts(&saved_devs, &mode));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": ok, "devices": devs, "pending": pend })));
    }

    if is_host && method == Method::POST && path == "/api/devices/reject" {
        #[derive(Deserialize)]
        struct Body {
            id: String,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let mut st = state.lock().unwrap();
        st.pending_devices.remove(&b.id);
        st.rejected_device_ids.insert(b.id);
        let pend: Vec<_> = st.pending_devices.values().cloned().collect();
        st.emit_sse("pending_devices_updated", serde_json::json!({ "pending": pend }));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "pending": pend })));
    }

    if method == Method::POST && path == "/api/devices/camera-sync" {
        #[derive(Deserialize)]
        struct Body {
            id: String,
            enabled: bool,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let mut st = state.lock().unwrap();
        if let Some(d) = st.config.saved_devices.iter_mut().find(|x| x.id == b.id) {
            d.camera_sync = b.enabled;
        }
        st.save_config();
        let devs = st.device_views();
        st.emit_sse("devices_updated", serde_json::json!({ "devices": devs }));
        st.emit_sse(
            "settings_updated",
            serde_json::json!({ "device_id": b.id, "auto_camera_sync": b.enabled }),
        );
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "devices": devs })));
    }

    if method == Method::POST && path == "/api/pair" {
        if !is_host {
            return Ok(json_resp(StatusCode::FORBIDDEN, serde_json::json!({ "error": "Host only" })));
        }
        #[derive(Deserialize)]
        struct Body {
            id: String,
            paired: Option<bool>,
            remove: Option<bool>,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let mut st = state.lock().unwrap();
        if b.remove.unwrap_or(false) {
            st.config.saved_devices.retain(|d| d.id != b.id);
        } else if let Some(d) = st.config.saved_devices.iter_mut().find(|d| d.id == b.id) {
            d.paired = b.paired.unwrap_or(!d.paired);
        }
        st.save_config();
        let devs = st.device_views();
        let saved_devs = st.config.saved_devices.clone();
        let mode = st.config.sendto_mode.clone();
        st.emit_sse("devices_updated", serde_json::json!({ "devices": devs }));
        tokio::task::spawn_blocking(move || win::sync_device_sendto_shortcuts(&saved_devs, &mode));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "devices": devs })));
    }

    if method == Method::POST && path == "/api/ping" {
        #[derive(Deserialize, Default)]
        struct Body {
            loud: Option<bool>,
            device_id: Option<String>,
        }
        let b = read_json_body::<Body>(req).await.unwrap_or_default();
        let from = state.lock().unwrap().config.device_name.clone();
        state.lock().unwrap().emit_sse(
            "ping",
            serde_json::json!({
                "from": from,
                "loud": b.loud.unwrap_or(true),
                "target_device_id": b.device_id,
            }),
        );
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
    }

    if method == Method::POST && path == "/api/phone/location" {
        #[derive(Deserialize)]
        struct Body {
            device_id: Option<String>,
            device_name: Option<String>,
            lat: f64,
            lon: f64,
            accuracy: Option<f64>,
            gps_enabled: Option<bool>,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let loc = PhoneLocation {
            device_id: b.device_id.unwrap_or_default(),
            device_name: b.device_name.unwrap_or_else(|| "Phone".to_string()),
            lat: b.lat,
            lon: b.lon,
            accuracy: b.accuracy.unwrap_or(0.0),
            gps_enabled: b.gps_enabled.unwrap_or(true),
            ts: now_ms(),
        };
        let mut st = state.lock().unwrap();
        st.last_phone_location = Some(loc.clone());
        st.emit_sse("phone_location", serde_json::json!({ "location": loc }));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
    }

    if method == Method::POST && path == "/api/power" {
        #[derive(Deserialize)]
        struct Body {
            action: String,
            minutes: Option<u64>,
        }
        let allowed = state.lock().unwrap().config.allow_remote_power;
        if !allowed && !is_host {
            return Ok(json_resp(
                StatusCode::FORBIDDEN,
                serde_json::json!({ "ok": false, "error": "Permission not granted (Enable Remote Power in PC Settings)" }),
            ));
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        match win::execute_power_action(&b.action, b.minutes) {
            Ok((msg, opt_mins)) => {
                let mut st = state.lock().unwrap();
                if let Some(m) = opt_mins {
                    st.shutdown_at_ms = if m == 0 {
                        None
                    } else {
                        Some(now_ms() + m * 60_000)
                    };
                    let shut_at = st.shutdown_at_ms;
                    st.emit_sse("power_updated", serde_json::json!({ "shutdown_at_ms": shut_at, "message": msg }));
                }
                let shut_at = st.shutdown_at_ms;
                return Ok(json_resp(
                    StatusCode::OK,
                    serde_json::json!({
                        "ok": true,
                        "message": msg,
                        "shutdown_at_ms": shut_at,
                        "keep_awake": win::is_keep_awake(),
                    }),
                ));
            }
            Err(e) => return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "ok": false, "error": e }))),
        }
    }

    if method == Method::POST && path == "/api/phone/notification" {
        #[derive(Deserialize)]
        struct Body {
            app: Option<String>,
            title: Option<String>,
            text: Option<String>,
            ts: Option<u64>,
            kind: Option<String>,
            otp: Option<String>,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let app = b.app.unwrap_or_else(|| "Phone".to_string()).trim().to_string();
        let title = b.title.unwrap_or_default().trim().to_string();
        let text = b.text.unwrap_or_default().trim().to_string();
        if title.is_empty() && text.is_empty() {
            return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "ignored": true })));
        }
        let combined = format!("{title} {text}");
        let detected_otp = b.otp
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .or_else(|| extract_otp(&combined));
        let lower_comb = combined.to_ascii_lowercase();
        let lower_app = app.to_ascii_lowercase();
        let kind = b.kind
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| {
                if detected_otp.is_some() {
                    "otp".to_string()
                } else if lower_comb.contains("missed call")
                    || lower_comb.contains("missed voice call")
                    || combined.contains("মিসড কল")
                    || lower_app.contains("missed")
                    || ((lower_app.contains("dialer") || lower_app.contains("phone")) && lower_comb.contains("missed"))
                {
                    "missed_call".to_string()
                } else {
                    String::new()
                }
            });
        let now = b.ts.unwrap_or_else(now_ms);
        let mut toast_otp: Option<(String, String)> = None;
        let mut toast_missed: Option<(String, String)> = None;
        let item = {
            let mut st = state.lock().unwrap();
            let is_dup = st.phone_notifications.first().map(|p| {
                p.app == app
                    && p.title == title
                    && p.text == text
                    && now.saturating_sub(p.ts) < 5000
            }).unwrap_or(false);
            if is_dup {
                return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "dedup": true })));
            }
            let item = PhoneNotification {
                id: next_id("ntf"),
                app: app.clone(),
                title: title.clone(),
                text: text.clone(),
                ts: now,
                otp: detected_otp.clone(),
                kind: kind.clone(),
            };
            st.phone_notifications.insert(0, item.clone());
            if st.phone_notifications.len() > 60 {
                st.phone_notifications.truncate(60);
            }
            let all = st.phone_notifications.clone();
            st.emit_sse(
                "phone_notifs_updated",
                serde_json::json!({ "notifications": all, "latest": item }),
            );
            if let Some(ref code) = detected_otp {
                st.emit_sse(
                    "otp_detected",
                    serde_json::json!({ "otp": code, "app": app, "title": title, "text": text, "ts": now }),
                );
                toast_otp = Some((app.clone(), code.clone()));
            } else if kind == "missed_call" {
                toast_missed = Some((title.clone(), text.clone()));
            }
            item
        };
        if let Some((src_app, code)) = toast_otp {
            win::show_windows_toast(&format!("DropLane • OTP ({src_app})"), &format!("Code: {code}"));
        } else if let Some((t, tx)) = toast_missed {
            win::show_windows_toast("DropLane • Missed Call", &format!("{t} {tx}"));
        } else {
            let show_all = state.lock().unwrap().config.otp_auto_chat;
            if show_all && (!title.is_empty() || !text.is_empty()) {
                let label = if app.is_empty() { "Phone Message".to_string() } else { app.clone() };
                win::show_windows_toast(&format!("{label} • {title}"), &text);
            }
        }
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "item": item, "otp": detected_otp })));
    }

    if method == Method::POST && path == "/api/phone/sms-sync" {
        #[derive(Deserialize)]
        struct Body {
            messages: Vec<SmsMessage>,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let now = now_ms();
        let mut new_otps: Vec<(String, String, String, String, u64)> = Vec::new();
        let count = {
            let mut st = state.lock().unwrap();
            let prev_ids: std::collections::HashSet<String> =
                st.sms_messages.iter().map(|m| m.id.clone()).collect();
            let had_prev = !prev_ids.is_empty();
            let mut msgs = b.messages;
            msgs.sort_by(|a, b| b.ts.cmp(&a.ts));
            if msgs.len() > 1000 {
                msgs.truncate(1000);
            }
            // Detect OTPs in newly arrived incoming SMS (msg_type == 1) even if NotificationListener is off/redacted
            for m in msgs.iter().take(15) {
                if m.msg_type != 1 {
                    continue;
                }
                let is_new = if had_prev {
                    !prev_ids.contains(&m.id)
                } else {
                    now.saturating_sub(m.ts) < 5 * 60 * 1000
                };
                if !is_new {
                    continue;
                }
                let sender = if !m.contact_name.trim().is_empty() {
                    m.contact_name.trim().to_string()
                } else if !m.address.trim().is_empty() {
                    m.address.trim().to_string()
                } else {
                    "SMS".to_string()
                };
                let combined = format!("{sender} {}", m.body);
                if let Some(code) = extract_otp(&combined) {
                    let already = st.phone_notifications.iter().take(10).any(|n| {
                        n.otp.as_deref() == Some(code.as_str())
                            && (n.text == m.body || m.ts.saturating_sub(n.ts) < 60_000)
                    });
                    if !already {
                        let item = PhoneNotification {
                            id: next_id("ntf"),
                            app: "SMS".to_string(),
                            title: sender.clone(),
                            text: m.body.clone(),
                            ts: if m.ts > 0 { m.ts } else { now },
                            otp: Some(code.clone()),
                            kind: "otp".to_string(),
                        };
                        st.phone_notifications.insert(0, item.clone());
                        if st.phone_notifications.len() > 60 {
                            st.phone_notifications.truncate(60);
                        }
                        let all_notifs = st.phone_notifications.clone();
                        st.emit_sse(
                            "phone_notifs_updated",
                            serde_json::json!({ "notifications": all_notifs, "latest": item }),
                        );
                        st.emit_sse(
                            "otp_detected",
                            serde_json::json!({
                                "otp": code,
                                "app": "SMS",
                                "title": sender,
                                "text": m.body,
                                "ts": item.ts
                            }),
                        );
                        new_otps.push(("SMS".to_string(), sender, m.body.clone(), code, item.ts));
                    }
                }
            }
            st.sms_messages = msgs.clone();
            st.emit_sse("sms_updated", serde_json::json!({ "messages": msgs }));
            st.sms_messages.len()
        };
        for (src_app, _, _, code, _) in new_otps {
            win::show_windows_toast(&format!("DropLane • OTP ({src_app})"), &format!("Code: {code}"));
        }
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "count": count })));
    }

    if is_host && method == Method::POST && path == "/api/phone/sync-sms-request" {
        let st = state.lock().unwrap();
        st.emit_sse("sync_sms", serde_json::json!({ "ts": now_ms() }));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
    }

    if method == Method::GET && path == "/api/phone/sms" {
        let msgs = state.lock().unwrap().sms_messages.clone();
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "messages": msgs })));
    }

    if method == Method::DELETE && path == "/api/phone/sms" {
        let mut st = state.lock().unwrap();
        st.sms_messages.clear();
        st.emit_sse("sms_updated", serde_json::json!({ "messages": [] }));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
    }

    if method == Method::GET && path == "/api/phone/notifications" {
        let notifs = state.lock().unwrap().phone_notifications.clone();
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "notifications": notifs })));
    }

    if method == Method::DELETE && path == "/api/phone/notifications" {
        let mut st = state.lock().unwrap();
        st.phone_notifications.clear();
        st.emit_sse("phone_notifs_updated", serde_json::json!({ "notifications": [] }));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
    }

    if method == Method::POST && path == "/api/phone/battery" {
        #[derive(Deserialize)]
        struct Body {
            level: u8,
            charging: Option<bool>,
            device_name: Option<String>,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let charging = b.charging.unwrap_or(false);
        let dev_name = b.device_name.unwrap_or_else(|| "Phone".to_string());
        let mut trigger_low = false;
        let mut trigger_full = false;
        {
            let mut st = state.lock().unwrap();
            st.phone_battery_level = Some(b.level);
            st.phone_battery_charging = charging;
            st.emit_sse(
                "battery_updated",
                serde_json::json!({ "level": b.level, "charging": charging, "device_name": dev_name }),
            );
            if b.level <= 30 && !charging && !st.phone_battery_alerted_low {
                st.phone_battery_alerted_low = true;
                trigger_low = true;
                let item = PhoneNotification {
                    id: next_id("ntf"),
                    app: "Battery".to_string(),
                    title: format!("{dev_name} Battery Low ({}%)", b.level),
                    text: "Phone battery dropped below 30%. Please connect charger.".to_string(),
                    ts: now_ms(),
                    otp: None,
                    kind: "battery".to_string(),
                };
                st.phone_notifications.insert(0, item.clone());
                if st.phone_notifications.len() > 60 {
                    st.phone_notifications.truncate(60);
                }
                let all = st.phone_notifications.clone();
                st.emit_sse(
                    "phone_notifs_updated",
                    serde_json::json!({ "notifications": all, "latest": item }),
                );
                st.emit_sse(
                    "battery_low",
                    serde_json::json!({ "level": b.level, "device_name": dev_name }),
                );
            } else if b.level >= 35 || charging {
                st.phone_battery_alerted_low = false;
            }
            if b.level >= 100 && charging && !st.phone_battery_alerted_full {
                st.phone_battery_alerted_full = true;
                trigger_full = true;
                let item = PhoneNotification {
                    id: next_id("ntf"),
                    app: "Battery".to_string(),
                    title: format!("{dev_name} Charged 100%"),
                    text: "Phone is fully charged. You can unplug the charger.".to_string(),
                    ts: now_ms(),
                    otp: None,
                    kind: "battery".to_string(),
                };
                st.phone_notifications.insert(0, item.clone());
                if st.phone_notifications.len() > 60 {
                    st.phone_notifications.truncate(60);
                }
                let all = st.phone_notifications.clone();
                st.emit_sse(
                    "phone_notifs_updated",
                    serde_json::json!({ "notifications": all, "latest": item }),
                );
                st.emit_sse(
                    "battery_full",
                    serde_json::json!({ "level": b.level, "device_name": dev_name }),
                );
            } else if b.level < 98 || !charging {
                st.phone_battery_alerted_full = false;
            }
        }
        if trigger_low {
            let msg = format!("{dev_name} battery is at {}% (below 30%) — connect charger!", b.level);
            win::show_windows_toast("DropLane • Phone Battery Low", &msg);
        }
        if trigger_full {
            let msg = format!("{dev_name} is 100% charged — unplug charger!");
            win::show_windows_toast("DropLane • Phone Charged 100%", &msg);
        }
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "low_alert": trigger_low, "full_alert": trigger_full })));
    }

    if method == Method::POST && path == "/api/phone/camera-sync" {
        #[derive(Deserialize)]
        struct Body {
            enabled: bool,
            device_id: Option<String>,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let mut st = state.lock().unwrap();
        if let Some(ref did) = b.device_id {
            if let Some(d) = st.config.saved_devices.iter_mut().find(|x| x.id == *did) {
                d.camera_sync = b.enabled;
            }
            let devs = st.device_views();
            st.emit_sse("devices_updated", serde_json::json!({ "devices": devs }));
        } else {
            st.config.auto_camera_sync = b.enabled;
        }
        st.save_config();
        st.emit_sse(
            "settings_updated",
            serde_json::json!({ "auto_camera_sync": b.enabled, "device_id": b.device_id }),
        );
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "auto_camera_sync": b.enabled })));
    }

    if method == Method::POST && path == "/api/phone/settings" {
        #[derive(Deserialize)]
        struct Body {
            save_dir: Option<String>,
            folder_rules: Option<Vec<FolderRule>>,
            theme: Option<String>,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let mut st = state.lock().unwrap();
        if let Some(sd) = b.save_dir {
            let trimmed = sd.trim();
            if trimmed.is_empty() {
                return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Save location cannot be empty" })));
            }
            let p = PathBuf::from(trimmed);
            if let Err(e) = std::fs::create_dir_all(&p) {
                return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": format!("Could not set location: {e}") })));
            }
            let resolved = p.to_string_lossy().to_string();
            st.config.save_dir = resolved.clone();
            st.remember_folder(&resolved);
        }
        if let Some(rules) = b.folder_rules {
            let cleaned: Vec<FolderRule> = rules
                .into_iter()
                .filter_map(|r| {
                    let ext: String = r
                        .ext
                        .trim()
                        .trim_start_matches('.')
                        .to_ascii_lowercase()
                        .chars()
                        .filter(|c| c.is_ascii_alphanumeric() || *c == '_' || *c == '-')
                        .take(12)
                        .collect();
                    let folder: String = r
                        .folder
                        .trim()
                        .chars()
                        .filter(|c| !matches!(c, '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|'))
                        .take(40)
                        .collect();
                    let folder = folder.trim().trim_matches('.').to_string();
                    if ext.is_empty() || folder.is_empty() {
                        None
                    } else {
                        Some(FolderRule { ext, folder })
                    }
                })
                .take(60)
                .collect();
            st.config.folder_rules = cleaned;
        }
        if let Some(th) = b.theme {
            if th == "light" || th == "dark" {
                st.config.theme = th;
            }
        }
        st.save_config();
        let save_dir = st.config.save_dir.clone();
        let rules = st.config.folder_rules.clone();
        let theme = st.config.theme.clone();
        st.emit_sse(
            "settings_updated",
            serde_json::json!({ "ok": true, "save_dir": save_dir, "folder_rules": rules, "theme": theme }),
        );
        return Ok(json_resp(
            StatusCode::OK,
            serde_json::json!({ "ok": true, "save_dir": save_dir, "folder_rules": rules, "theme": theme }),
        ));
    }

    if method == Method::POST && path == "/api/audio/stop" {
        crate::audio::stop_all_audio();
        crate::audio::emit_audio_state(&state);
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
    }

    if method == Method::GET && path == "/api/audio/volume" {
        return match crate::audio::get_master_volume() {
            Ok((level, muted)) => Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "level": level, "muted": muted }))),
            Err(e) => Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "ok": false, "error": e }))),
        };
    }

    if method == Method::POST && path == "/api/audio/volume" {
        #[derive(Deserialize)]
        struct Body {
            level: Option<u8>,
            muted: Option<bool>,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        return match crate::audio::set_master_volume(b.level, b.muted) {
            Ok((level, muted)) => Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "level": level, "muted": muted }))),
            Err(e) => Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "ok": false, "error": e }))),
        };
    }

    // HTTP chunked PCM stream (32kHz mono 16-bit LE) so PC Audio also works over HTTPS / Remote Tunnel!
    if method == Method::GET && path == "/api/audio/stream" {
        let mut rx = crate::audio::subscribe_audio_stream();
        let (tx, body_rx) = mpsc::channel::<Result<Frame<Bytes>, std::io::Error>>(64);
        tokio::spawn(async move {
            let _guard = crate::audio::AudioStreamGuard;
            loop {
                if crate::audio::PC_AUDIO_STOP_REQ.load(std::sync::atomic::Ordering::Relaxed) {
                    break;
                }
                match rx.recv().await {
                    Ok(chunk) => {
                        if !chunk.is_empty() && tx.send(Ok(Frame::data(chunk))).await.is_err() {
                            break;
                        }
                    }
                    Err(tokio::sync::broadcast::error::RecvError::Lagged(_)) => continue,
                    Err(tokio::sync::broadcast::error::RecvError::Closed) => break,
                }
            }
        });
        let body = ChannelBody { rx: body_rx }.boxed();
        return Ok(Response::builder()
            .status(StatusCode::OK)
            .header(header::CONTENT_TYPE, "application/octet-stream")
            .header(header::CACHE_CONTROL, "no-store")
            .header("x-droplane-audio-rate", crate::audio::AUDIO_SAMPLE_RATE.to_string())
            .body(body)
            .unwrap());
    }

    // Remote Internet Tunnel (Cloudflare Quick Tunnel) — host only
    if is_host && method == Method::GET && path == "/api/tunnel/status" {
        return Ok(json_resp(StatusCode::OK, tunnel::status_json(&state)));
    }
    if is_host && method == Method::POST && path == "/api/tunnel/install" {
        let st_clone = Arc::clone(&state);
        let res = tokio::task::spawn_blocking(move || tunnel::install_cloudflared(st_clone))
            .await
            .unwrap_or_else(|_| Err("Install task panicked".to_string()));
        return match res {
            Ok(()) => Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "tunnel": tunnel::status_json(&state) }))),
            Err(e) => Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "ok": false, "error": e }))),
        };
    }
    if is_host && method == Method::POST && path == "/api/tunnel/start" {
        let port = state.lock().unwrap().config.port;
        return match tunnel::start_tunnel(Arc::clone(&state), port) {
            Ok(()) => Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "tunnel": tunnel::status_json(&state) }))),
            Err(e) => Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "ok": false, "error": e }))),
        };
    }
    if is_host && method == Method::POST && path == "/api/tunnel/stop" {
        tunnel::stop_tunnel(Some(&state));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "tunnel": tunnel::status_json(&state) })));
    }
    if is_host && method == Method::POST && path == "/api/tunnel/rotate-key" {
        let mut st = state.lock().unwrap();
        st.config.remote_key = tunnel::generate_remote_key();
        st.save_config();
        drop(st);
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "tunnel": tunnel::status_json(&state) })));
    }

    // PC <-> PC Remote Peer management & direct HTTP/HTTPS sending
    if is_host && method == Method::POST && path == "/api/peer/save" {
        #[derive(Deserialize)]
        struct Body {
            name: Option<String>,
            url: String,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let (clean_url, extracted_key) = split_peer_url_and_key(&b.url);
        if clean_url.is_empty() {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Invalid peer URL" })));
        }
        let display = b
            .name
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| {
                clean_url
                    .trim_start_matches("https://")
                    .trim_start_matches("http://")
                    .chars()
                    .take(28)
                    .collect()
            });
        let mut st = state.lock().unwrap();
        if let Some(existing) = st.config.peer_devices.iter_mut().find(|p| p.url.eq_ignore_ascii_case(&clean_url)) {
            existing.name = display;
            if !extracted_key.is_empty() {
                existing.access_key = extracted_key;
            }
            existing.last_used = now_ms();
        } else {
            st.config.peer_devices.push(PeerDevice {
                id: next_id("peer"),
                name: display,
                url: clean_url,
                access_key: extracted_key,
                last_used: now_ms(),
            });
        }
        st.save_config();
        let peers = st.config.peer_devices.clone();
        st.emit_sse("peers_updated", serde_json::json!({ "peers": peers }));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "peers": peers })));
    }
    if is_host && method == Method::POST && path == "/api/peer/remove" {
        #[derive(Deserialize)]
        struct Body {
            id: String,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let mut st = state.lock().unwrap();
        st.config.peer_devices.retain(|p| p.id != b.id);
        st.save_config();
        let peers = st.config.peer_devices.clone();
        st.emit_sse("peers_updated", serde_json::json!({ "peers": peers }));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "peers": peers })));
    }
    if is_host && method == Method::POST && path == "/api/peer/send" {
        #[derive(Deserialize)]
        struct Body {
            peer_id: String,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let (peer, files, sender_name) = {
            let st = state.lock().unwrap();
            let Some(peer) = st.config.peer_devices.iter().find(|p| p.id == b.peer_id).cloned() else {
                return Ok(json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "error": "Peer not found" })));
            };
            let files: Vec<(String, u64, PathBuf)> = st
                .selection
                .iter()
                .filter(|s| !s.is_dir)
                .map(|s| (s.name.clone(), s.size, PathBuf::from(&s.path)))
                .collect();
            (peer, files, st.config.device_name.clone())
        };
        if files.is_empty() {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Select file(s) first (folders not supported for peer send yet)" })));
        }
        let peer_url = peer.url.trim_end_matches('/').to_string();
        let peer_key = peer.access_key.clone();
        let send_res = tokio::task::spawn_blocking(move || -> Result<usize, String> {
            let mut sent = 0usize;
            for (name, size, disk_path) in files {
                let enc_name = percent_encoding::utf8_percent_encode(&name, percent_encoding::NON_ALPHANUMERIC).to_string();
                let enc_sender = percent_encoding::utf8_percent_encode(&sender_name, percent_encoding::NON_ALPHANUMERIC).to_string();
                let target = format!("{peer_url}/api/upload/stream?name={enc_name}&rel={enc_name}&size={size}&sender={enc_sender}");
                let mut cmd = std::process::Command::new("curl.exe");
                cmd.args(["-fsS", "--max-time", "300", "-X", "POST", "--data-binary"]);
                cmd.arg(format!("@{}", disk_path.to_string_lossy()));
                if !peer_key.is_empty() {
                    cmd.args(["-H", &format!("x-droplane-key: {peer_key}")]);
                }
                cmd.arg(&target);
                #[cfg(windows)]
                {
                    use std::os::windows::process::CommandExt;
                    cmd.creation_flags(0x0800_0000);
                }
                let out = cmd.output().map_err(|e| format!("Send failed: {e}"))?;
                if !out.status.success() {
                    let err = String::from_utf8_lossy(&out.stderr).trim().to_string();
                    return Err(if err.is_empty() { format!("Failed sending {name}") } else { err });
                }
                sent += 1;
            }
            Ok(sent)
        })
        .await
        .unwrap_or_else(|_| Err("Send task failed".to_string()));
        return match send_res {
            Ok(count) => Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "sent": count }))),
            Err(e) => Ok(json_resp(StatusCode::BAD_GATEWAY, serde_json::json!({ "ok": false, "error": e }))),
        };
    }

    if is_host && method == Method::POST && path == "/api/hotspot/open" {
        win::open_hotspot_settings();
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
    }

    if is_host && method == Method::POST && path == "/api/open-url" {
        #[derive(Deserialize)]
        struct Body {
            url: String,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let u = b.url.trim();
        if u.starts_with("http://") || u.starts_with("https://") {
            let url_owned = u.to_string();
            let _ = std::thread::spawn(move || { let _ = open::that(url_owned); });
            return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
        }
        return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Invalid URL" })));
    }

    if is_host && method == Method::POST && path == "/api/device/pause" {
        #[derive(Deserialize)]
        struct Body {
            id: String,
            paused: Option<bool>,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let mut st = state.lock().unwrap();
        if let Some(d) = st.config.saved_devices.iter_mut().find(|d| d.id == b.id) {
            d.paused = b.paused.unwrap_or(!d.paused);
        }
        st.save_config();
        let devs = st.device_views();
        let saved_devs = st.config.saved_devices.clone();
        let mode = st.config.sendto_mode.clone();
        st.emit_sse("devices_updated", serde_json::json!({ "devices": devs }));
        tokio::task::spawn_blocking(move || win::sync_device_sendto_shortcuts(&saved_devs, &mode));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "devices": devs })));
    }

    if is_host && method == Method::POST && path == "/api/discovery/scan" {
        let mut found_count = 0usize;
        if let Ok(sock) = UdpSocket::bind("0.0.0.0:0").await {
            let _ = sock.set_broadcast(true);
            let _ = sock.send_to(b"DROPLANE_SCAN_PHONE", "255.255.255.255:4750").await;
            for ip_str in win::detect_all_lan_ips() {
                if let Ok(ip) = ip_str.parse::<std::net::Ipv4Addr>() {
                    let oct = ip.octets();
                    let bcast = std::net::Ipv4Addr::new(oct[0], oct[1], oct[2], 255);
                    let _ = sock.send_to(b"DROPLANE_SCAN_PHONE", SocketAddr::from((bcast, 4750))).await;
                }
            }
            let deadline = tokio::time::Instant::now() + std::time::Duration::from_millis(850);
            let mut buf = [0u8; 1024];
            while tokio::time::Instant::now() < deadline {
                let left = deadline - tokio::time::Instant::now();
                let Ok(Ok((len, from))) = tokio::time::timeout(left, sock.recv_from(&mut buf)).await else {
                    break;
                };
                if let Ok(v) = serde_json::from_slice::<serde_json::Value>(&buf[..len]) {
                    if v.get("app").and_then(|x| x.as_str()) == Some("DropLanePhone") {
                        let id = v.get("id").and_then(|x| x.as_str()).unwrap_or("").to_string();
                        let name = v.get("name").and_then(|x| x.as_str()).unwrap_or("Phone").to_string();
                        let pport = v.get("phone_port").and_then(|x| x.as_u64()).unwrap_or(4748) as u16;
                        if !id.is_empty() {
                            let mut st = state.lock().unwrap();
                            st.upsert_connected_device(&id, &name, "mobile", &from.ip().to_string(), pport);
                            found_count += 1;
                        }
                    }
                }
            }
        }
        let devs = {
            let st = state.lock().unwrap();
            let d = st.device_views();
            let saved = st.config.saved_devices.clone();
            let mode = st.config.sendto_mode.clone();
            if found_count > 0 {
                tokio::task::spawn_blocking(move || win::sync_device_sendto_shortcuts(&saved, &mode));
            }
            st.emit_sse("devices_updated", serde_json::json!({ "devices": d }));
            d
        };
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "found": found_count, "devices": devs })));
    }

    if method == Method::POST && path == "/api/offer/reject" {
        #[derive(Deserialize)]
        struct Body {
            offer_id: Option<String>,
            device_name: Option<String>,
            reason: Option<String>,
        }
        let b = read_json_body::<Body>(req).await.unwrap_or(Body {
            offer_id: None,
            device_name: None,
            reason: None,
        });
        let mut st = state.lock().unwrap();
        if let Some(oid) = &b.offer_id {
            st.offers.retain(|o| o.id != *oid);
        }
        sync_offers_to_pending_store(&st.offers);
        let offs = st.offers.clone();
        st.emit_sse("offers_updated", serde_json::json!({ "offers": offs }));
        st.emit_sse(
            "offer_rejected",
            serde_json::json!({
                "device_name": b.device_name.unwrap_or_else(|| "Phone".to_string()),
                "reason": b.reason.unwrap_or_else(|| "Permission not granted".to_string()),
            }),
        );
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
    }

    // Host-only Phone Contacts CSV Export / Import proxy
    if is_host && method == Method::GET && path == "/api/phone/contacts/export" {
        let q = parse_query(req.uri());
        let dev_id = q.get("dev").cloned().unwrap_or_default();
        let target = {
            let st = state.lock().unwrap();
            st.device_views().into_iter().find(|d| {
                d.online && d.phone_port > 0 && (dev_id.is_empty() || d.id == dev_id)
            })
        };
        let Some(dev) = target else {
            return Ok(json_resp(
                StatusCode::BAD_REQUEST,
                serde_json::json!({ "error": "Connect DropLane Android app on phone first" }),
            ));
        };
        match phone_http_get_bytes(&dev.ip, dev.phone_port, "/contacts/export").await {
            Ok((status, body)) if status == 200 => {
                return Ok(Response::builder()
                    .status(StatusCode::OK)
                    .header(header::CONTENT_TYPE, "text/csv; charset=utf-8")
                    .header(
                        header::CONTENT_DISPOSITION,
                        "attachment; filename=\"contacts_backup.csv\"",
                    )
                    .header(header::CACHE_CONTROL, "no-store")
                    .body(full_bytes(body))
                    .unwrap());
            }
            Ok((status, body)) => {
                let msg = String::from_utf8_lossy(&body).to_string();
                return Ok(Response::builder()
                    .status(StatusCode::from_u16(status).unwrap_or(StatusCode::BAD_GATEWAY))
                    .header(header::CONTENT_TYPE, "text/plain; charset=utf-8")
                    .body(full_bytes(msg.into_bytes()))
                    .unwrap());
            }
            Err(e) => {
                return Ok(json_resp(
                    StatusCode::BAD_GATEWAY,
                    serde_json::json!({ "error": e }),
                ));
            }
        }
    }

    if is_host && method == Method::POST && path == "/api/phone/contacts/import" {
        let q = parse_query(req.uri());
        let dev_id = q.get("dev").cloned().unwrap_or_default();
        let target = {
            let st = state.lock().unwrap();
            st.device_views().into_iter().find(|d| {
                d.online && d.phone_port > 0 && (dev_id.is_empty() || d.id == dev_id)
            })
        };
        let Some(dev) = target else {
            return Ok(json_resp(
                StatusCode::BAD_REQUEST,
                serde_json::json!({ "error": "Connect DropLane Android app on phone first" }),
            ));
        };
        let csv_bytes = match req.into_body().collect().await {
            Ok(col) => col.to_bytes().to_vec(),
            Err(e) => {
                return Ok(json_resp(
                    StatusCode::BAD_REQUEST,
                    serde_json::json!({ "error": format!("Read body failed: {e}") }),
                ));
            }
        };
        if csv_bytes.len() > 10 * 1024 * 1024 {
            return Ok(json_resp(
                StatusCode::PAYLOAD_TOO_LARGE,
                serde_json::json!({ "error": "CSV file too large" }),
            ));
        }
        match phone_http_post_bytes(
            &dev.ip,
            dev.phone_port,
            "/contacts/import",
            "text/csv; charset=utf-8",
            &csv_bytes,
        )
        .await
        {
            Ok((status, body)) => {
                let ct = if body.first() == Some(&b'{') {
                    "application/json; charset=utf-8"
                } else {
                    "text/plain; charset=utf-8"
                };
                return Ok(Response::builder()
                    .status(StatusCode::from_u16(status).unwrap_or(StatusCode::OK))
                    .header(header::CONTENT_TYPE, ct)
                    .body(full_bytes(body))
                    .unwrap());
            }
            Err(e) => {
                return Ok(json_resp(
                    StatusCode::BAD_GATEWAY,
                    serde_json::json!({ "error": e }),
                ));
            }
        }
    }

    // Host-only Phone Internal Storage Explorer proxy (requires DropLane APK running on phone)
    if is_host && method == Method::GET && path == "/api/phone/files" {
        let q = parse_query(req.uri());
        let dev_id = q.get("dev").cloned().unwrap_or_default();
        let req_path = q.get("path").cloned().unwrap_or_default();
        let target = {
            let st = state.lock().unwrap();
            st.device_views()
                .into_iter()
                .find(|d| d.id == dev_id && d.online && d.phone_port > 0)
        };
        let Some(dev) = target else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Install & open DropLane Android app on phone first" })));
        };
        let enc_path = percent_encoding::utf8_percent_encode(&req_path, percent_encoding::NON_ALPHANUMERIC).to_string();
        let uri_path = format!("/list?path={enc_path}");
        match phone_http_get_bytes(&dev.ip, dev.phone_port, &uri_path).await {
            Ok((status, body)) => {
                return Ok(Response::builder()
                    .status(StatusCode::from_u16(status).unwrap_or(StatusCode::OK))
                    .header(header::CONTENT_TYPE, "application/json; charset=utf-8")
                    .body(full_bytes(body))
                    .unwrap());
            }
            Err(e) => return Ok(json_resp(StatusCode::BAD_GATEWAY, serde_json::json!({ "error": e }))),
        }
    }

    if is_host && method == Method::GET && (path == "/api/phone/thumb" || path == "/api/phone/file") {
        let q = parse_query(req.uri());
        let dev_id = q.get("dev").cloned().unwrap_or_default();
        let req_path = q.get("path").cloned().unwrap_or_default();
        let target = {
            let st = state.lock().unwrap();
            st.device_views()
                .into_iter()
                .find(|d| d.id == dev_id && d.online && d.phone_port > 0)
        };
        let Some(dev) = target else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Phone offline" })));
        };
        let enc_path = percent_encoding::utf8_percent_encode(&req_path, percent_encoding::NON_ALPHANUMERIC).to_string();
        if path == "/api/phone/thumb" {
            let uri_path = format!("/thumb?path={enc_path}");
            match phone_http_get_bytes(&dev.ip, dev.phone_port, &uri_path).await {
                Ok((status, body)) if status == 200 && !body.is_empty() => {
                    return Ok(Response::builder()
                        .status(StatusCode::OK)
                        .header(header::CONTENT_TYPE, "image/jpeg")
                        .header(header::CACHE_CONTROL, "no-store")
                        .body(full_bytes(body))
                        .unwrap());
                }
                _ => {
                    return Ok(json_resp(
                        StatusCode::NOT_FOUND,
                        serde_json::json!({ "error": "Preview not available" }),
                    ));
                }
            }
        }
        let uri_path = format!("/file?path={enc_path}");
        match phone_http_open(&dev.ip, dev.phone_port, &uri_path).await {
            Ok((status, mut stream, leftover)) if status == 200 => {
                let ctype = mime_for_path(Path::new(&req_path));
                let (tx, body_rx) = mpsc::channel::<Result<Frame<Bytes>, std::io::Error>>(16);
                tokio::spawn(async move {
                    if !leftover.is_empty() {
                        if tx.send(Ok(Frame::data(Bytes::from(leftover)))).await.is_err() {
                            return;
                        }
                    }
                    let mut buf = vec![0u8; 128 * 1024];
                    loop {
                        match stream.read(&mut buf).await {
                            Ok(0) => break,
                            Ok(n) => {
                                if tx
                                    .send(Ok(Frame::data(Bytes::copy_from_slice(&buf[..n]))))
                                    .await
                                    .is_err()
                                {
                                    break;
                                }
                            }
                            Err(_) => break,
                        }
                    }
                });
                return Ok(Response::builder()
                    .status(StatusCode::OK)
                    .header(header::CONTENT_TYPE, ctype)
                    .header(header::CACHE_CONTROL, "no-store")
                    .body(ChannelBody { rx: body_rx }.boxed())
                    .unwrap());
            }
            Ok((status, _, _)) => {
                return Ok(json_resp(
                    StatusCode::from_u16(status).unwrap_or(StatusCode::BAD_GATEWAY),
                    serde_json::json!({ "error": "Phone returned an error" }),
                ));
            }
            Err(e) => return Ok(json_resp(StatusCode::BAD_GATEWAY, serde_json::json!({ "error": e }))),
        }
    }

    if is_host && method == Method::POST && path == "/api/phone/pick-dest" {
        let default_dir = state.lock().unwrap().config.save_dir.clone();
        let picked = tokio::task::spawn_blocking(move || {
            let mut dlg = rfd::FileDialog::new()
                .set_title("Choose destination folder for files from Phone");
            let def_path = PathBuf::from(&default_dir);
            if def_path.is_dir() {
                dlg = dlg.set_directory(&def_path);
            }
            dlg.pick_folder().map(|p| p.to_string_lossy().to_string())
        })
        .await
        .ok()
        .flatten();
        return match picked {
            Some(dir) => Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "cancelled": false, "dir": dir }))),
            None => Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": false, "cancelled": true }))),
        };
    }

    if is_host && method == Method::POST && path == "/api/phone/pull/cancel" {
        #[derive(Deserialize, Default)]
        struct Body {
            job_id: Option<String>,
            transfer_id: Option<String>,
        }
        let b = read_json_body::<Body>(req).await.unwrap_or_default();
        let mut cancelled_count = 0usize;
        {
            let st = state.lock().unwrap();
            if let Some(jid) = b.job_id.as_deref().filter(|s| !s.is_empty()) {
                if let Some(flag) = st.pull_cancels.get(jid) {
                    flag.store(true, std::sync::atomic::Ordering::SeqCst);
                    cancelled_count += 1;
                }
            }
            if let Some(tid) = b.transfer_id.as_deref().filter(|s| !s.is_empty()) {
                if let Some(flag) = st.pull_cancels.get(tid) {
                    flag.store(true, std::sync::atomic::Ordering::SeqCst);
                    cancelled_count += 1;
                }
            }
            if b.job_id.as_deref().unwrap_or("").is_empty() && b.transfer_id.as_deref().unwrap_or("").is_empty() {
                for flag in st.pull_cancels.values() {
                    flag.store(true, std::sync::atomic::Ordering::SeqCst);
                    cancelled_count += 1;
                }
            }
        }
        return Ok(json_resp(
            StatusCode::OK,
            serde_json::json!({ "ok": true, "cancelled": cancelled_count > 0, "count": cancelled_count }),
        ));
    }

    if is_host && method == Method::POST && path == "/api/phone/pull" {
        #[derive(Deserialize)]
        struct Body {
            dev: String,
            path: String,
            name: String,
            dest_dir: Option<String>,
            expected_size: Option<u64>,
            job_id: Option<String>,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let (dev_opt, default_save_dir) = {
            let st = state.lock().unwrap();
            let d = st
                .device_views()
                .into_iter()
                .find(|d| d.id == b.dev && d.online && d.phone_port > 0);
            (d, PathBuf::from(&st.config.save_dir))
        };
        let Some(dev) = dev_opt else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Phone offline" })));
        };
        let save_dir = if let Some(custom) = b.dest_dir.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            PathBuf::from(custom)
        } else {
            let def_for_dlg = default_save_dir.clone();
            let picked = tokio::task::spawn_blocking(move || {
                let mut dlg = rfd::FileDialog::new()
                    .set_title("Choose destination folder for file from Phone");
                if def_for_dlg.is_dir() {
                    dlg = dlg.set_directory(&def_for_dlg);
                }
                dlg.pick_folder()
            })
            .await
            .ok()
            .flatten();
            let Some(chosen) = picked else {
                return Ok(json_resp(
                    StatusCode::OK,
                    serde_json::json!({ "ok": false, "cancelled": true }),
                ));
            };
            chosen
        };
        let enc_path = percent_encoding::utf8_percent_encode(&b.path, percent_encoding::NON_ALPHANUMERIC).to_string();
        let uri_path = format!("/file?path={enc_path}");
        let safe_name = ensure_filename_with_ext(&b.name, None);
        let clean_name = sanitize_rel_path(&safe_name);
        let dest = unique_dest_path(&save_dir.join(&clean_name));
        if let Some(p) = dest.parent() {
            let _ = std::fs::create_dir_all(p);
        }
        let transfer_id = next_id("tr");
        let job_id = b.job_id.clone().unwrap_or_else(|| transfer_id.clone());
        let expected_size = b.expected_size.unwrap_or(0);
        let cancel_flag = Arc::new(std::sync::atomic::AtomicBool::new(false));
        {
            let mut st = state.lock().unwrap();
            st.pull_cancels.insert(transfer_id.clone(), Arc::clone(&cancel_flag));
            st.pull_cancels.insert(job_id.clone(), Arc::clone(&cancel_flag));
            st.push_transfer(TransferRecord {
                id: transfer_id.clone(),
                direction: "receive".to_string(),
                name: safe_name.clone(),
                size: expected_size,
                received_bytes: 0,
                speed_bps: 0,
                status: "active".to_string(),
                peer_name: dev.name.clone(),
                saved_path: None,
                ts: now_ms(),
            });
            let transfers = st.transfers.clone();
            st.emit_sse("transfers_updated", serde_json::json!({ "transfers": transfers }));
            st.emit_sse(
                "phone_pull_progress",
                serde_json::json!({
                    "job_id": job_id,
                    "transfer_id": transfer_id,
                    "name": safe_name,
                    "received": 0,
                    "total": expected_size,
                    "speed_bps": 0,
                    "pct": 0,
                    "status": "active"
                }),
            );
        }
        let st_prog = Arc::clone(&state);
        let tid_prog = transfer_id.clone();
        let jid_prog = job_id.clone();
        let name_prog = safe_name.clone();
        let res = phone_http_download_to_file(
            &dev.ip,
            dev.phone_port,
            &uri_path,
            &dest,
            expected_size,
            Arc::clone(&cancel_flag),
            move |received, total, speed_bps| {
                let pct = if total > 0 {
                    ((received as f64 / total as f64) * 100.0).min(100.0).round() as u64
                } else {
                    0
                };
                let mut st = st_prog.lock().unwrap();
                if let Some(tr) = st.transfers.iter_mut().find(|t| t.id == tid_prog) {
                    if total > 0 {
                        tr.size = total;
                    }
                    tr.received_bytes = received;
                    tr.speed_bps = speed_bps;
                }
                let transfers = st.transfers.clone();
                st.emit_sse("transfers_updated", serde_json::json!({ "transfers": transfers }));
                st.emit_sse(
                    "phone_pull_progress",
                    serde_json::json!({
                        "job_id": jid_prog,
                        "transfer_id": tid_prog,
                        "name": name_prog,
                        "received": received,
                        "total": total,
                        "speed_bps": speed_bps,
                        "pct": pct,
                        "status": "active"
                    }),
                );
            },
        )
        .await;
        match res {
            Ok((bytes_saved, speed_bps)) => {
                let saved_str = dest.to_string_lossy().to_string();
                let mut st = state.lock().unwrap();
                st.pull_cancels.remove(&transfer_id);
                st.pull_cancels.remove(&job_id);
                st.record_stat(bytes_saved, speed_bps);
                if let Some(tr) = st.transfers.iter_mut().find(|t| t.id == transfer_id) {
                    tr.size = bytes_saved;
                    tr.received_bytes = bytes_saved;
                    tr.speed_bps = speed_bps;
                    tr.status = "done".to_string();
                    tr.saved_path = Some(saved_str.clone());
                }
                let transfers = st.transfers.clone();
                let stats = st.stats.clone();
                st.emit_sse("transfers_updated", serde_json::json!({ "transfers": transfers, "stats": stats }));
                st.emit_sse(
                    "phone_pull_progress",
                    serde_json::json!({
                        "job_id": job_id,
                        "transfer_id": transfer_id,
                        "name": safe_name,
                        "received": bytes_saved,
                        "total": bytes_saved,
                        "speed_bps": speed_bps,
                        "pct": 100,
                        "status": "done",
                        "direction": "receive",
                        "saved_path": saved_str
                    }),
                );
                st.emit_sse(
                    "receive_done",
                    serde_json::json!({ "name": safe_name, "saved_path": saved_str, "from_phone_explorer": true }),
                );
                return Ok(json_resp(
                    StatusCode::OK,
                    serde_json::json!({ "ok": true, "saved_path": saved_str, "bytes": bytes_saved, "speed_bps": speed_bps, "dest_dir": save_dir.to_string_lossy() }),
                ));
            }
            Err(e) if e == "__CANCELLED__" => {
                let _ = std::fs::remove_file(&dest);
                let mut st = state.lock().unwrap();
                st.pull_cancels.remove(&transfer_id);
                st.pull_cancels.remove(&job_id);
                st.update_transfer_progress(&transfer_id, 0, 0, "cancelled", None);
                let transfers = st.transfers.clone();
                st.emit_sse("transfers_updated", serde_json::json!({ "transfers": transfers }));
                st.emit_sse(
                    "phone_pull_progress",
                    serde_json::json!({
                        "job_id": job_id,
                        "transfer_id": transfer_id,
                        "name": safe_name,
                        "status": "cancelled",
                        "direction": "receive"
                    }),
                );
                return Ok(json_resp(
                    StatusCode::OK,
                    serde_json::json!({ "ok": false, "cancelled": true }),
                ));
            }
            Err(e) => {
                let _ = std::fs::remove_file(&dest);
                let mut st = state.lock().unwrap();
                st.pull_cancels.remove(&transfer_id);
                st.pull_cancels.remove(&job_id);
                st.update_transfer_progress(&transfer_id, 0, 0, "error", None);
                let transfers = st.transfers.clone();
                st.emit_sse("transfers_updated", serde_json::json!({ "transfers": transfers }));
                st.emit_sse(
                    "phone_pull_progress",
                    serde_json::json!({
                        "job_id": job_id,
                        "transfer_id": transfer_id,
                        "name": safe_name,
                        "status": "error",
                        "direction": "receive",
                        "error": e
                    }),
                );
                return Ok(json_resp(StatusCode::BAD_GATEWAY, serde_json::json!({ "ok": false, "error": e })));
            }
        }
    }

    // Host-only selection & settings routes
    if is_host && method == Method::POST && path == "/api/selection/pick-files" {
        let picked = tokio::task::spawn_blocking(|| {
            rfd::FileDialog::new()
                .set_title("Select files to send")
                .pick_files()
                .unwrap_or_default()
                .into_iter()
                .map(|p| p.to_string_lossy().to_string())
                .collect::<Vec<_>>()
        })
        .await
        .unwrap_or_default();

        let mut st = state.lock().unwrap();
        st.add_paths_to_selection(&picked);
        let sel = st.selection.clone();
        st.emit_sse("selection_updated", serde_json::json!({ "selection": sel }));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "selection": sel })));
    }

    if is_host && method == Method::POST && path == "/api/selection/pick-folder" {
        let picked = tokio::task::spawn_blocking(|| {
            rfd::FileDialog::new()
                .set_title("Select folder to send")
                .pick_folder()
                .map(|p| vec![p.to_string_lossy().to_string()])
                .unwrap_or_default()
        })
        .await
        .unwrap_or_default();

        let mut st = state.lock().unwrap();
        st.add_paths_to_selection(&picked);
        let sel = st.selection.clone();
        st.emit_sse("selection_updated", serde_json::json!({ "selection": sel }));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "selection": sel })));
    }

    if is_host && method == Method::POST && path == "/api/selection/add-paths" {
        #[derive(Deserialize)]
        struct Body {
            paths: Vec<String>,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let mut st = state.lock().unwrap();
        st.add_paths_to_selection(&b.paths);
        let sel = st.selection.clone();
        st.emit_sse("selection_updated", serde_json::json!({ "selection": sel }));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "selection": sel })));
    }

    if is_host && method == Method::DELETE && path == "/api/selection" {
        let mut st = state.lock().unwrap();
        st.selection.clear();
        st.emit_sse("selection_updated", serde_json::json!({ "selection": [] }));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "selection": [] })));
    }

    if is_host && method == Method::DELETE && path.starts_with("/api/selection/") {
        let id = path.trim_start_matches("/api/selection/");
        let mut st = state.lock().unwrap();
        st.selection.retain(|s| s.id != id);
        let sel = st.selection.clone();
        st.emit_sse("selection_updated", serde_json::json!({ "selection": sel }));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "selection": sel })));
    }

    if is_host && method == Method::POST && path == "/api/send" {
        #[derive(Deserialize)]
        struct Body {
            target_device_id: Option<String>,
        }
        let b = read_json_body::<Body>(req)
            .await
            .unwrap_or(Body { target_device_id: None });

        let mut st = state.lock().unwrap();
        if st.selection.is_empty() {
            return Ok(json_resp(
                StatusCode::BAD_REQUEST,
                serde_json::json!({ "error": "No files selected" }),
            ));
        }

        let target_name = if let Some(tid) = &b.target_device_id {
            st.device_views()
                .into_iter()
                .find(|d| &d.id == tid)
                .map(|d| d.name)
                .unwrap_or_else(|| "Device".to_string())
        } else {
            "Connected Phone".to_string()
        };

        let items: Vec<OfferItem> = st
            .selection
            .iter()
            .map(|s| OfferItem {
                id: next_id("itm"),
                name: s.name.clone(),
                size: s.size,
                is_dir: s.is_dir,
                file_count: s.file_count,
                ext: s.ext.clone(),
                disk_path: PathBuf::from(&s.path),
            })
            .collect();
        let total_size: u64 = items.iter().map(|i| i.size).sum();

        let offer = SendOffer {
            id: next_id("off"),
            target_device_id: b.target_device_id.clone(),
            target_name: target_name.clone(),
            sender_name: st.config.device_name.clone(),
            total_size,
            items,
            created_at: now_ms(),
        };

        let label = if offer.items.len() == 1 {
            offer.items[0].name.clone()
        } else {
            format!("{} items", offer.items.len())
        };
        let phone_online = has_online_mobile(&st);
        st.push_transfer(TransferRecord {
            id: offer.id.clone(),
            direction: "send".to_string(),
            name: label,
            size: total_size,
            received_bytes: if phone_online { total_size } else { 0 },
            speed_bps: 0,
            status: if phone_online { "done".to_string() } else { "queued".to_string() },
            peer_name: target_name,
            saved_path: None,
            ts: now_ms(),
        });

        st.offers.insert(0, offer.clone());
        if st.offers.len() > 20 {
            st.offers.truncate(20);
        }
        sync_offers_to_pending_store(&st.offers);
        let transfers = st.transfers.clone();
        st.emit_sse("offer_created", serde_json::json!({ "offer": offer }));
        st.emit_sse("transfers_updated", serde_json::json!({ "transfers": transfers }));
        let status_text = if phone_online {
            "Sending to phone"
        } else {
            "Queued for delivery when both devices are online"
        };
        return Ok(json_resp(
            StatusCode::OK,
            serde_json::json!({
                "ok": true,
                "offer": offer,
                "phone_online": phone_online,
                "queued_for_phone": !phone_online,
                "status_text": status_text
            }),
        ));
    }

    if is_host && method == Method::POST && path == "/api/settings" {
        #[derive(Deserialize)]
        struct Body {
            device_name: Option<String>,
            save_dir: Option<String>,
            auto_accept: Option<bool>,
            skip_duplicates: Option<bool>,
            sound_enabled: Option<bool>,
            minimize_to_tray: Option<bool>,
            show_tray_icon: Option<bool>,
            receive_paused: Option<bool>,
            auto_sort_files: Option<bool>,
            auto_unzip: Option<bool>,
            auto_open_links: Option<bool>,
            allow_remote_power: Option<bool>,
            per_device_sendto: Option<bool>,
            sendto_mode: Option<String>,
            use_droplane_subfolder: Option<bool>,
            auto_camera_sync: Option<bool>,
            otp_auto_chat: Option<bool>,
            chat_media_retention_days: Option<u32>,
            folder_rules: Option<Vec<FolderRule>>,
            mirror_sync_enabled: Option<bool>,
            mirror_sync_dir: Option<String>,
            remote_url: Option<String>,
            theme: Option<String>,
            pin: Option<String>,
            send_to_enabled: Option<bool>,
            auto_start_enabled: Option<bool>,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };

        if let Some(st_flag) = b.send_to_enabled {
            win::set_sendto_enabled(st_flag);
        }
        if let Some(as_flag) = b.auto_start_enabled {
            win::set_autostart_enabled(as_flag);
        }

        let mut st = state.lock().unwrap();
        if let Some(dn) = b.device_name {
            let trimmed = dn.trim();
            if !trimmed.is_empty() {
                st.config.device_name = trimmed.chars().take(36).collect();
            }
        }
        if let Some(sd) = b.save_dir {
            let p = PathBuf::from(sd.trim());
            if std::fs::create_dir_all(&p).is_ok() {
                let resolved = p.to_string_lossy().to_string();
                st.config.save_dir = resolved.clone();
                st.remember_folder(&resolved);
            }
        }
        if let Some(aa) = b.auto_accept {
            st.config.auto_accept = aa;
        }
        if let Some(sd) = b.skip_duplicates {
            st.config.skip_duplicates = sd;
        }
        if let Some(se) = b.sound_enabled {
            st.config.sound_enabled = se;
        }
        if let Some(mt) = b.minimize_to_tray {
            st.config.minimize_to_tray = mt;
        }
        if let Some(st_tray) = b.show_tray_icon {
            st.config.show_tray_icon = st_tray;
            on_tray_toggle(st_tray);
        }
        if let Some(rp) = b.receive_paused {
            st.config.receive_paused = rp;
        }
        if let Some(asf) = b.auto_sort_files {
            st.config.auto_sort_files = asf;
        }
        if let Some(au) = b.auto_unzip {
            st.config.auto_unzip = au;
        }
        if let Some(aol) = b.auto_open_links {
            st.config.auto_open_links = aol;
        }
        if let Some(arp) = b.allow_remote_power {
            st.config.allow_remote_power = arp;
        }
        if let Some(pds) = b.per_device_sendto {
            st.config.per_device_sendto = pds;
        }
        if let Some(ref mode) = b.sendto_mode {
            if matches!(mode.as_str(), "device_only" | "droplane_only" | "both" | "off") {
                st.config.sendto_mode = mode.clone();
            }
        }
        if let Some(sub_flag) = b.use_droplane_subfolder {
            st.config.use_droplane_subfolder = sub_flag;
            let adjusted = win::apply_subfolder_pref(Path::new(&st.config.save_dir), sub_flag);
            let _ = std::fs::create_dir_all(&adjusted);
            let adj_str = adjusted.to_string_lossy().to_string();
            st.config.save_dir = adj_str.clone();
            st.remember_folder(&adj_str);
        }
        if let Some(acs) = b.auto_camera_sync {
            st.config.auto_camera_sync = acs;
        }
        if let Some(oac) = b.otp_auto_chat {
            st.config.otp_auto_chat = oac;
        }
        if let Some(days) = b.chat_media_retention_days {
            st.config.chat_media_retention_days = days;
            let _ = cleanup_old_chat_media(&mut st);
        }
        if let Some(rules) = b.folder_rules {
            st.config.folder_rules = rules
                .into_iter()
                .filter(|r| !r.ext.trim().is_empty() && !r.folder.trim().is_empty())
                .collect();
        }
        if let Some(ms_en) = b.mirror_sync_enabled {
            st.config.mirror_sync_enabled = ms_en;
        }
        if let Some(ms_dir) = b.mirror_sync_dir {
            let trimmed = ms_dir.trim();
            if trimmed.is_empty() {
                st.config.mirror_sync_dir = String::new();
            } else {
                let p = PathBuf::from(trimmed);
                if std::fs::create_dir_all(&p).is_ok() {
                    st.config.mirror_sync_dir = p.to_string_lossy().to_string();
                }
            }
        }
        if let Some(ru) = b.remote_url {
            st.config.remote_url = ru.trim().trim_end_matches('/').to_string();
        }
        if b.send_to_enabled.is_some() || b.per_device_sendto.is_some() || b.sendto_mode.is_some() {
            let devs = st.config.saved_devices.clone();
            let mode = st.config.sendto_mode.clone();
            tokio::task::spawn_blocking(move || win::sync_device_sendto_shortcuts(&devs, &mode));
        }
        if let Some(th) = b.theme {
            if th == "light" || th == "dark" {
                st.config.theme = th;
            }
        }
        if let Some(pin) = b.pin {
            st.config.pin = pin.trim().chars().take(32).collect();
            st.auth_tokens.clear();
        }
        st.save_config();
        let cam_sync = st.config.auto_camera_sync;
        let save_dir_now = st.config.save_dir.clone();
        let rules_now = st.config.folder_rules.clone();
        st.emit_sse(
            "settings_updated",
            serde_json::json!({
                "ok": true,
                "auto_camera_sync": cam_sync,
                "save_dir": save_dir_now,
                "folder_rules": rules_now,
            }),
        );
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "save_dir": save_dir_now })));
    }

    if is_host && method == Method::POST && path == "/api/settings/pick-save-dir" {
        let picked = tokio::task::spawn_blocking(|| {
            rfd::FileDialog::new()
                .set_title("Choose folder for received files")
                .pick_folder()
                .map(|p| p.to_string_lossy().to_string())
        })
        .await
        .ok()
        .flatten();

        if let Some(raw_dir) = picked {
            let mut st = state.lock().unwrap();
            let target = win::apply_subfolder_pref(Path::new(&raw_dir), st.config.use_droplane_subfolder);
            let _ = std::fs::create_dir_all(&target);
            let dir = target.to_string_lossy().to_string();
            st.config.save_dir = dir.clone();
            st.remember_folder(&dir);
            st.save_config();
            st.emit_sse("settings_updated", serde_json::json!({ "save_dir": dir }));
            return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "save_dir": dir })));
        }
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": false, "cancelled": true })));
    }

    if is_host && method == Method::POST && path == "/api/firewall/allow" {
        let port = state.lock().unwrap().config.port;
        let ok = tokio::task::spawn_blocking(move || win::allow_firewall_port(port))
            .await
            .unwrap_or(false);
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": ok })));
    }

    if method == Method::GET && path == "/api/stats" {
        let st = state.lock().unwrap();
        let disk = win::disk_space(Path::new(&st.config.save_dir))
            .map(|(free, total)| serde_json::json!({ "free": free, "total": total }));
        return Ok(json_resp(
            StatusCode::OK,
            serde_json::json!({ "stats": st.stats, "disk": disk }),
        ));
    }

    if is_host && method == Method::POST && path == "/api/open-save-dir" {
        #[derive(Deserialize, Default)]
        struct Body {
            subfolder: Option<String>,
            mirror: Option<bool>,
        }
        let b = read_json_body::<Body>(req).await.unwrap_or_default();
        let target = {
            let st = state.lock().unwrap();
            if b.mirror.unwrap_or(false) && !st.config.mirror_sync_dir.trim().is_empty() {
                PathBuf::from(st.config.mirror_sync_dir.trim())
            } else if let Some(sub) = b.subfolder.filter(|s| !s.trim().is_empty()) {
                let clean = sub.replace(['/', '\\', ':', '.'], "");
                PathBuf::from(&st.config.save_dir).join(clean.trim())
            } else {
                PathBuf::from(&st.config.save_dir)
            }
        };
        match win::try_open_folder_in_explorer(&target) {
            Ok(()) => return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true }))),
            Err(e) => return Ok(json_resp(StatusCode::INTERNAL_SERVER_ERROR, serde_json::json!({ "ok": false, "error": e }))),
        }
    }

    if is_host && method == Method::POST && path == "/api/open-file" {
        #[derive(Deserialize)]
        struct Body {
            path: String,
            reveal: Option<bool>,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "ok": false, "error": "Bad JSON" })));
        };
        let p = PathBuf::from(&b.path);
        let res = if b.reveal.unwrap_or(true) {
            win::try_reveal_file_in_explorer(&p)
        } else {
            win::try_open_file_default(&p)
        };
        return match res {
            Ok(()) => Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true }))),
            Err(e) => Ok(json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "ok": false, "error": e }))),
        };
    }

    if is_host && method == Method::POST && path == "/api/window/show" {
        on_open_window();
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
    }

    if is_host && method == Method::POST && path == "/api/app/quit" {
        on_quit();
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
    }

    // ---- Phone -> PC High-Speed Continuous Raw Stream Upload ----

    if method == Method::GET && path == "/api/upload/offset" {
        let q = parse_query(req.uri());
        let raw_rel = q.get("rel").cloned().unwrap_or_else(|| "file.bin".to_string());
        let total_size: u64 = q.get("size").and_then(|s| s.parse().ok()).unwrap_or(0);
        let save_dir = PathBuf::from(&state.lock().unwrap().config.save_dir);
        let clean_rel = sanitize_rel_path(&raw_rel);
        let key = resume_part_name(&clean_rel.to_string_lossy(), total_size);
        let part_path = save_dir.join(".droplane_tmp").join(key);
        let offset = std::fs::metadata(&part_path).map(|m| m.len()).unwrap_or(0);
        let safe_offset = if total_size > 0 && offset <= total_size { offset } else { 0 };
        return Ok(json_resp(
            StatusCode::OK,
            serde_json::json!({ "ok": true, "offset": safe_offset }),
        ));
    }

    if method == Method::GET && path == "/api/upload/check" {
        let q = parse_query(req.uri());
        let raw_rel = q.get("rel").cloned().unwrap_or_else(|| "file.bin".to_string());
        let total_size: u64 = q.get("size").and_then(|s| s.parse().ok()).unwrap_or(0);
        let dev_id = q.get("device_id").map(|s| s.as_str());
        let sender_name = q.get("sender").map(|s| s.as_str());
        let clean_rel = sanitize_rel_path(&raw_rel);
        let (save_dir, skip_dupes, blocked) = {
            let mut st = state.lock().unwrap();
            if !is_host {
                if let Some(did) = dev_id {
                    if !did.trim().is_empty() && !st.is_device_approved(did) {
                        st.upsert_connected_device(did, sender_name.unwrap_or("Phone"), "mobile", &remote.ip().to_string(), 0);
                        let devs = st.device_views();
                        st.emit_sse("devices_updated", serde_json::json!({ "devices": devs }));
                    }
                }
            }
            let blk = st.is_receive_blocked(dev_id, &remote.ip().to_string(), sender_name).map(|s| s.to_string());
            (PathBuf::from(&st.config.save_dir), st.config.skip_duplicates, blk)
        };
        if let Some(msg) = blocked {
            return Ok(json_resp(
                StatusCode::FORBIDDEN,
                serde_json::json!({ "ok": false, "error": msg }),
            ));
        }
        let mut skipped = false;
        let dest_candidate = save_dir.join(&clean_rel);
        if skip_dupes {
            if let Ok(m) = std::fs::metadata(&dest_candidate) {
                if m.is_file() && m.len() == total_size {
                    skipped = true;
                }
            }
        }
        return Ok(json_resp(
            StatusCode::OK,
            serde_json::json!({
                "ok": true,
                "skipped": skipped,
                "saved_path": if skipped { dest_candidate.to_string_lossy().to_string() } else { String::new() },
            }),
        ));
    }

    if method == Method::POST && path == "/api/upload/stream" {
        let q = parse_query(req.uri());
        let content_type_hdr = req
            .headers()
            .get(header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .map(|s| s.to_string());
        let raw_name = q
            .get("name")
            .cloned()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_default();
        let raw_rel_q = q
            .get("rel")
            .cloned()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| raw_name.clone());
        let raw_name_resolved = ensure_filename_with_ext(
            if raw_name.is_empty() { &raw_rel_q } else { &raw_name },
            content_type_hdr.as_deref(),
        );
        let raw_rel = if raw_rel_q.is_empty() {
            raw_name_resolved.clone()
        } else {
            // Preserve folder prefix from rel while applying resolved filename/extension
            let mut pb = sanitize_rel_path(&raw_rel_q);
            let rel_fname = pb.file_name().and_then(|n| n.to_str()).unwrap_or("");
            let rel_has_ext = Path::new(rel_fname).extension().and_then(|e| e.to_str()).map(|e| !e.is_empty()).unwrap_or(false);
            let resolved_has_ext = Path::new(&raw_name_resolved).extension().and_then(|e| e.to_str()).map(|e| !e.is_empty()).unwrap_or(false);
            if rel_fname.is_empty() || (!rel_has_ext && resolved_has_ext) || (rel_fname.eq_ignore_ascii_case("file.bin") && !raw_name_resolved.eq_ignore_ascii_case("file.bin")) {
                pb.set_file_name(&raw_name_resolved);
            }
            pb.to_string_lossy().replace('\\', "/")
        };
        let total_size: u64 = q
            .get("size")
            .and_then(|s| s.parse().ok())
            .or_else(|| {
                req.headers()
                    .get(header::CONTENT_LENGTH)
                    .and_then(|v| v.to_str().ok())
                    .and_then(|s| s.parse().ok())
            })
            .unwrap_or(0);
        let sender_name = q
            .get("sender")
            .cloned()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| "Phone".to_string());
        let dev_id = q.get("device_id").cloned();

        let is_auto_photo = q.get("auto_photo").map(|s| s == "1").unwrap_or(false);
        let clean_rel = sanitize_rel_path(&raw_rel);
        let clean_name = clean_rel
            .file_name()
            .map(|n| n.to_string_lossy().to_string())
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| raw_name_resolved.clone());

        let (save_dir, skip_dupes, blocked) = {
            let mut st = state.lock().unwrap();
            if !is_host {
                if let Some(ref did) = dev_id {
                    if !did.trim().is_empty() && !st.is_device_approved(did) {
                        st.upsert_connected_device(did, &sender_name, "mobile", &remote.ip().to_string(), 0);
                        let devs = st.device_views();
                        st.emit_sse("devices_updated", serde_json::json!({ "devices": devs }));
                    }
                }
            }
            let blk = st.is_receive_blocked(dev_id.as_deref(), &remote.ip().to_string(), Some(&sender_name)).map(|s| s.to_string());
            (PathBuf::from(&st.config.save_dir), st.config.skip_duplicates, blk)
        };
        if let Some(msg) = blocked {
            let mut body = req.into_body();
            while let Some(res) = body.frame().await {
                if res.is_err() {
                    break;
                }
            }
            return Ok(json_resp(
                StatusCode::FORBIDDEN,
                serde_json::json!({ "ok": false, "error": msg }),
            ));
        }
        if skip_dupes {
            let dest_candidate = save_dir.join(&clean_rel);
            if let Ok(m) = std::fs::metadata(&dest_candidate) {
                if m.is_file() && m.len() == total_size {
                    let mut body = req.into_body();
                    while let Some(res) = body.frame().await {
                        if res.is_err() {
                            break;
                        }
                    }
                    return Ok(json_resp(
                        StatusCode::OK,
                        serde_json::json!({
                            "ok": true,
                            "skipped": true,
                            "saved_path": dest_candidate.to_string_lossy(),
                            "save_dir": save_dir.to_string_lossy(),
                        }),
                    ));
                }
            }
        }

        let tmp_dir = save_dir.join(".droplane_tmp");
        if std::fs::create_dir_all(&tmp_dir).is_err() {
            return Ok(json_resp(
                StatusCode::INTERNAL_SERVER_ERROR,
                serde_json::json!({ "error": "Cannot create save directory" }),
            ));
        }

        let req_offset: u64 = q.get("offset").and_then(|s| s.parse().ok()).unwrap_or(0);
        let transfer_id = next_id("tr");
        let part_key = resume_part_name(&clean_rel.to_string_lossy(), total_size);
        let part_path = tmp_dir.join(part_key);

        let existing_len = std::fs::metadata(&part_path).map(|m| m.len()).unwrap_or(0);
        let can_append = req_offset > 0 && req_offset == existing_len;
        let std_file_res = if can_append {
            std::fs::OpenOptions::new().create(true).append(true).open(&part_path)
        } else {
            std::fs::File::create(&part_path)
        };
        let Ok(std_file) = std_file_res else {
            return Ok(json_resp(
                StatusCode::INTERNAL_SERVER_ERROR,
                serde_json::json!({ "error": "Cannot create file" }),
            ));
        };
        let mut writer = tokio::io::BufWriter::with_capacity(512 * 1024, tokio::fs::File::from_std(std_file));

        {
            let mut st = state.lock().unwrap();
            st.push_transfer(TransferRecord {
                id: transfer_id.clone(),
                direction: "receive".to_string(),
                name: clean_name.clone(),
                size: total_size,
                received_bytes: if can_append { req_offset } else { 0 },
                speed_bps: 0,
                status: "active".to_string(),
                peer_name: sender_name.clone(),
                saved_path: None,
                ts: now_ms(),
            });
            let transfers = st.transfers.clone();
            st.emit_sse("transfers_updated", serde_json::json!({ "transfers": transfers }));
        }

        let started = std::time::Instant::now();
        let mut last_emit = std::time::Instant::now();
        let mut bytes_written = if can_append { req_offset } else { 0u64 };
        let base_written = bytes_written;
        let mut body = req.into_body();

        while let Some(frame_res) = body.frame().await {
            match frame_res {
                Ok(frame) => {
                    if let Some(data) = frame.data_ref() {
                        if writer.write_all(data).await.is_err() {
                            return Ok(json_resp(
                                StatusCode::INTERNAL_SERVER_ERROR,
                                serde_json::json!({ "error": "Disk write error" }),
                            ));
                        }
                        bytes_written += data.len() as u64;
                        if last_emit.elapsed() >= std::time::Duration::from_millis(200) {
                            last_emit = std::time::Instant::now();
                            let elapsed = started.elapsed().as_secs_f64().max(0.05);
                            let delta = bytes_written.saturating_sub(base_written);
                            let speed = (delta as f64 / elapsed) as u64;
                            let mut st = state.lock().unwrap();
                            st.update_transfer_progress(&transfer_id, bytes_written, speed, "active", None);
                            let transfers = st.transfers.clone();
                            st.emit_sse("transfers_updated", serde_json::json!({ "transfers": transfers }));
                        }
                    }
                }
                Err(_) => {
                    let _ = writer.flush().await;
                    drop(writer);
                    // Keep .part on network drop so big file can resume from exact byte offset!
                    let mut st = state.lock().unwrap();
                    st.update_transfer_progress(&transfer_id, bytes_written, 0, "error", None);
                    let transfers = st.transfers.clone();
                    st.emit_sse("transfers_updated", serde_json::json!({ "transfers": transfers }));
                    return Ok(json_resp(
                        StatusCode::BAD_REQUEST,
                        serde_json::json!({ "error": "Upload interrupted (resumable)" }),
                    ));
                }
            }
        }
        let _ = writer.flush().await;
        drop(writer);

        let (smart_sort, auto_unzip, folder_rules) = {
            let st = state.lock().unwrap();
            (st.config.auto_sort_files, st.config.auto_unzip, st.config.folder_rules.clone())
        };
        let target_base = win::smart_dest_dir_with_rules(&save_dir, &clean_name, smart_sort, is_auto_photo, &folder_rules);
        if is_auto_photo {
            let mut st = state.lock().unwrap();
            if !st.synced_photos.iter().any(|p| p == &clean_name) {
                st.synced_photos.insert(0, clean_name.clone());
                if st.synced_photos.len() > 200 {
                    st.synced_photos.truncate(200);
                }
                st.config.synced_photos = st.synced_photos.clone();
                st.save_config();
            }
            let cnt = st.synced_photos.len();
            st.emit_sse("settings_updated", serde_json::json!({ "synced_photos_count": cnt }));
        }
        let raw_dest = target_base.join(clean_rel);
        if let Some(parent) = raw_dest.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let mut final_dest = unique_dest_path(&raw_dest);
        if std::fs::rename(&part_path, &final_dest).is_err() {
            let _ = std::fs::copy(&part_path, &final_dest);
            let _ = std::fs::remove_file(&part_path);
        }
        if auto_unzip
            && final_dest
                .extension()
                .and_then(|e| e.to_str())
                .map(|e| e.eq_ignore_ascii_case("zip"))
                .unwrap_or(false)
        {
            let zp = final_dest.clone();
            if let Ok(Some(extracted_dir)) = tokio::task::spawn_blocking(move || win::extract_zip_to_folder(&zp)).await {
                final_dest = extracted_dir;
            }
        }

        let elapsed = started.elapsed().as_secs_f64().max(0.05);
        let delta = bytes_written.saturating_sub(base_written);
        let speed = (delta as f64 / elapsed) as u64;
        let saved_str = final_dest.to_string_lossy().to_string();
        let mut st = state.lock().unwrap();
        st.record_stat(bytes_written, speed);
        st.update_transfer_progress(
            &transfer_id,
            bytes_written,
            speed,
            "done",
            Some(saved_str.clone()),
        );
        let transfers = st.transfers.clone();
        let save_dir_str = st.config.save_dir.clone();
        let stats = st.stats.clone();
        st.emit_sse("transfers_updated", serde_json::json!({ "transfers": transfers, "stats": stats }));
        st.emit_sse(
            "receive_done",
            serde_json::json!({
                "id": transfer_id,
                "name": clean_name,
                "size": bytes_written,
                "peer_name": sender_name,
                "saved_path": saved_str,
                "save_dir": save_dir_str,
                "auto_photo": is_auto_photo,
            }),
        );
        drop(st);
        // Bring PC window forward so the centered incoming-file popup is immediately visible.
        if !is_auto_photo {
            on_open_window();
        } else {
            win::show_windows_toast("DropLane • Cam Sync", &format!("Saved {clean_name}"));
        }
        return Ok(json_resp(
            StatusCode::OK,
            serde_json::json!({ "ok": true, "saved_path": saved_str, "save_dir": save_dir_str, "speed_bps": speed }),
        ));
    }

    // ---- Phone -> PC Streaming & Chunked Upload ----

    if method == Method::POST && path == "/api/upload/init" {
        #[derive(Deserialize)]
        struct Body {
            filename: String,
            relative_path: Option<String>,
            size: u64,
            total_chunks: usize,
            chunk_size: u64,
            sender_name: Option<String>,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Invalid init payload" })));
        };
        let upload_id = next_id("upl");
        let transfer_id = next_id("tr");
        let clean_rel = sanitize_rel_path(b.relative_path.as_deref().unwrap_or(&b.filename));
        let clean_name = clean_rel
            .file_name()
            .map(|n| n.to_string_lossy().to_string())
            .unwrap_or_else(|| "file.bin".to_string());

        let (save_dir, skip_dupes, sender_name, blocked) = {
            let st = state.lock().unwrap();
            let sn = b
                .sender_name
                .filter(|s| !s.trim().is_empty())
                .unwrap_or_else(|| "Phone".to_string());
            let blk = st.is_receive_blocked(None, &remote.ip().to_string(), Some(&sn));
            (
                PathBuf::from(&st.config.save_dir),
                st.config.skip_duplicates,
                sn,
                blk,
            )
        };
        if let Some(msg) = blocked {
            return Ok(json_resp(
                StatusCode::FORBIDDEN,
                serde_json::json!({ "ok": false, "error": msg }),
            ));
        }
        if skip_dupes {
            let dest_candidate = save_dir.join(&clean_rel);
            if let Ok(m) = std::fs::metadata(&dest_candidate) {
                if m.is_file() && m.len() == b.size {
                    return Ok(json_resp(
                        StatusCode::OK,
                        serde_json::json!({
                            "ok": true,
                            "skipped": true,
                            "saved_path": dest_candidate.to_string_lossy(),
                            "save_dir": save_dir.to_string_lossy(),
                        }),
                    ));
                }
            }
        }
        let tmp_dir = save_dir.join(".droplane_tmp");
        if std::fs::create_dir_all(&tmp_dir).is_err() {
            return Ok(json_resp(
                StatusCode::INTERNAL_SERVER_ERROR,
                serde_json::json!({ "error": "Cannot create save directory" }),
            ));
        }
        let part_path = tmp_dir.join(format!("{upload_id}.part"));
        if let Ok(f) = std::fs::File::create(&part_path) {
            let _ = f.set_len(b.size);
        } else {
            return Ok(json_resp(
                StatusCode::INTERNAL_SERVER_ERROR,
                serde_json::json!({ "error": "Cannot allocate part file" }),
            ));
        }

        let mut st = state.lock().unwrap();
        st.uploads.insert(
            upload_id.clone(),
            UploadSession {
                upload_id: upload_id.clone(),
                transfer_id: transfer_id.clone(),
                filename: clean_name.clone(),
                relative_path: clean_rel.to_string_lossy().to_string(),
                size: b.size,
                chunk_size: b.chunk_size.max(1024),
                total_chunks: b.total_chunks.max(1),
                received_chunks: Default::default(),
                bytes_written: 0,
                part_path,
                dest_dir: save_dir,
                sender_name: sender_name.clone(),
                started_at: std::time::Instant::now(),
            },
        );
        st.push_transfer(TransferRecord {
            id: transfer_id.clone(),
            direction: "receive".to_string(),
            name: clean_name,
            size: b.size,
            received_bytes: 0,
            speed_bps: 0,
            status: "active".to_string(),
            peer_name: sender_name,
            saved_path: None,
            ts: now_ms(),
        });
        let transfers = st.transfers.clone();
        st.emit_sse("transfers_updated", serde_json::json!({ "transfers": transfers }));

        return Ok(json_resp(
            StatusCode::OK,
            serde_json::json!({ "ok": true, "upload_id": upload_id, "transfer_id": transfer_id }),
        ));
    }

    if method == Method::PUT && path.starts_with("/api/upload/chunk/") {
        let rest = path.trim_start_matches("/api/upload/chunk/");
        let Some((upload_id, idx_str)) = rest.split_once('/') else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad chunk path" })));
        };
        let Ok(chunk_idx) = idx_str.parse::<usize>() else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad chunk index" })));
        };

        let (part_path, offset, transfer_id, started_at) = {
            let st = state.lock().unwrap();
            let Some(sess) = st.uploads.get(upload_id) else {
                return Ok(json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "error": "Session not found" })));
            };
            (
                sess.part_path.clone(),
                (chunk_idx as u64) * sess.chunk_size,
                sess.transfer_id.clone(),
                sess.started_at,
            )
        };

        let mut file = match tokio::task::spawn_blocking(move || {
            let mut f = std::fs::OpenOptions::new().write(true).open(&part_path)?;
            f.seek(SeekFrom::Start(offset))?;
            Ok::<_, std::io::Error>(f)
        })
        .await
        {
            Ok(Ok(f)) => tokio::fs::File::from_std(f),
            _ => {
                return Ok(json_resp(
                    StatusCode::INTERNAL_SERVER_ERROR,
                    serde_json::json!({ "error": "Failed opening part file" }),
                ));
            }
        };

        let mut body = req.into_body();
        let mut chunk_bytes = 0u64;
        while let Some(frame_res) = body.frame().await {
            match frame_res {
                Ok(frame) => {
                    if let Some(data) = frame.data_ref() {
                        if file.write_all(data).await.is_err() {
                            return Ok(json_resp(
                                StatusCode::INTERNAL_SERVER_ERROR,
                                serde_json::json!({ "error": "Disk write error" }),
                            ));
                        }
                        chunk_bytes += data.len() as u64;
                    }
                }
                Err(_) => {
                    return Ok(json_resp(
                        StatusCode::BAD_REQUEST,
                        serde_json::json!({ "error": "Stream interrupted" }),
                    ));
                }
            }
        }
        let _ = file.flush().await;

        let mut st = state.lock().unwrap();
        if let Some(sess) = st.uploads.get_mut(upload_id) {
            if sess.received_chunks.insert(chunk_idx) {
                sess.bytes_written = (sess.bytes_written + chunk_bytes).min(sess.size);
            }
            let bw = sess.bytes_written;
            let elapsed = started_at.elapsed().as_secs_f64().max(0.05);
            let speed = (bw as f64 / elapsed) as u64;
            st.update_transfer_progress(&transfer_id, bw, speed, "active", None);
            let transfers = st.transfers.clone();
            st.emit_sse("transfers_updated", serde_json::json!({ "transfers": transfers }));
        }

        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
    }

    if method == Method::POST && path.starts_with("/api/upload/complete/") {
        let upload_id = path.trim_start_matches("/api/upload/complete/");
        let sess = {
            let mut st = state.lock().unwrap();
            st.uploads.remove(upload_id)
        };
        let Some(sess) = sess else {
            return Ok(json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "error": "Session not found" })));
        };

        let target_rel = sanitize_rel_path(&sess.relative_path);
        let raw_dest = sess.dest_dir.join(target_rel);
        if let Some(parent) = raw_dest.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let final_dest = unique_dest_path(&raw_dest);
        if std::fs::rename(&sess.part_path, &final_dest).is_err() {
            // Cross-device fallback copy
            if std::fs::copy(&sess.part_path, &final_dest).is_err() {
                let mut st = state.lock().unwrap();
                st.update_transfer_progress(&sess.transfer_id, sess.bytes_written, 0, "error", None);
                return Ok(json_resp(
                    StatusCode::INTERNAL_SERVER_ERROR,
                    serde_json::json!({ "error": "Failed saving file" }),
                ));
            }
            let _ = std::fs::remove_file(&sess.part_path);
        }

        let elapsed = sess.started_at.elapsed().as_secs_f64().max(0.05);
        let speed = (sess.size as f64 / elapsed) as u64;
        let saved_str = final_dest.to_string_lossy().to_string();
        let mut st = state.lock().unwrap();
        st.record_stat(sess.size, speed);
        st.update_transfer_progress(
            &sess.transfer_id,
            sess.size,
            speed,
            "done",
            Some(saved_str.clone()),
        );
        let transfers = st.transfers.clone();
        let save_dir_str = st.config.save_dir.clone();
        let stats = st.stats.clone();
        st.emit_sse("transfers_updated", serde_json::json!({ "transfers": transfers, "stats": stats }));
        st.emit_sse(
            "receive_done",
            serde_json::json!({
                "id": sess.transfer_id,
                "name": sess.filename,
                "size": sess.size,
                "peer_name": sess.sender_name,
                "saved_path": saved_str,
                "save_dir": save_dir_str,
            }),
        );
        drop(st);
        on_open_window();
        return Ok(json_resp(
            StatusCode::OK,
            serde_json::json!({ "ok": true, "saved_path": saved_str, "save_dir": save_dir_str }),
        ));
    }

    if method == Method::GET && path.starts_with("/api/upload/status/") {
        let upload_id = path.trim_start_matches("/api/upload/status/");
        let st = state.lock().unwrap();
        if let Some(sess) = st.uploads.get(upload_id) {
            let chunks: Vec<usize> = sess.received_chunks.iter().copied().collect();
            return Ok(json_resp(
                StatusCode::OK,
                serde_json::json!({ "ok": true, "received_chunks": chunks }),
            ));
        }
        return Ok(json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "error": "Not found" })));
    }

    if method == Method::DELETE && path.starts_with("/api/upload/cancel/") {
        let upload_id = path.trim_start_matches("/api/upload/cancel/");
        let sess = state.lock().unwrap().uploads.remove(upload_id);
        if let Some(s) = sess {
            let _ = std::fs::remove_file(&s.part_path);
            let mut st = state.lock().unwrap();
            st.transfers.retain(|t| t.id != s.transfer_id);
            let transfers = st.transfers.clone();
            st.emit_sse("transfers_updated", serde_json::json!({ "transfers": transfers }));
        }
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
    }

    if method == Method::DELETE && path == "/api/transfers" {
        let mut st = state.lock().unwrap();
        st.transfers.clear();
        st.emit_sse("transfers_updated", serde_json::json!({ "transfers": [] }));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
    }

    // ---- Image Thumbnails (Selection & Offer) ----

    if is_host && method == Method::GET && path.starts_with("/api/selection/thumb/") {
        let item_id = path.trim_start_matches("/api/selection/thumb/");
        let disk_path = {
            let st = state.lock().unwrap();
            st.selection
                .iter()
                .find(|s| s.id == item_id && !s.is_dir)
                .map(|s| PathBuf::from(&s.path))
        };
        if let Some(p) = disk_path {
            if let Some(resp) = serve_image_thumb(&p).await {
                return Ok(resp);
            }
        }
        return Ok(json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "error": "Not found" })));
    }

    if is_host && method == Method::GET && path == "/api/received/thumb" {
        let q = parse_query(req.uri());
        if let Some(raw_p) = q.get("path") {
            let p = PathBuf::from(raw_p);
            let allowed = {
                let st = state.lock().unwrap();
                let save_dir = PathBuf::from(&st.config.save_dir);
                win::is_allowed_received_path(&p, &save_dir)
                    || st
                        .transfers
                        .iter()
                        .any(|t| t.saved_path.as_deref() == Some(raw_p.as_str()))
            };
            if allowed {
                if let Some(resp) = serve_image_thumb(&p).await {
                    return Ok(resp);
                }
            }
        }
        return Ok(json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "error": "Not found" })));
    }

    if is_host && method == Method::GET && path.starts_with("/api/selection/preview/") {
        let item_id = path.trim_start_matches("/api/selection/preview/");
        let found = {
            let st = state.lock().unwrap();
            st.selection
                .iter()
                .find(|s| s.id == item_id && !s.is_dir)
                .map(|s| (PathBuf::from(&s.path), s.name.clone()))
        };
        if let Some((p, name)) = found {
            return Ok(stream_file_response(&req, &p, &name, true).await);
        }
        return Ok(json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "error": "Not found" })));
    }

    if method == Method::POST && path == "/api/media/control" {
        #[derive(Deserialize)]
        struct Body {
            action: String,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        match win::send_media_key(&b.action) {
            Ok(msg) => return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "message": msg }))),
            Err(e) => return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "ok": false, "error": e }))),
        }
    }

    if method == Method::POST && path == "/api/clipboard/delivered" {
        #[derive(Deserialize, Default)]
        struct Body {
            ids: Option<Vec<String>>,
        }
        let b = read_json_body::<Body>(req).await.unwrap_or_default();
        let changed = mark_clips_delivered(b.ids.as_deref());
        if changed {
            let st = state.lock().unwrap();
            let pending_ids = pending_clip_ids_snapshot();
            let items = annotate_clipboard_items(&st.clipboard, &pending_ids);
            st.emit_sse("clipboard_updated", serde_json::json!({ "items": items }));
        }
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "changed": changed })));
    }

    if method == Method::POST && path == "/api/clipboard/read" {
        #[derive(Deserialize)]
        struct Body {
            reader_type: Option<String>,
        }
        let b = read_json_body::<Body>(req).await.unwrap_or(Body { reader_type: None });
        let reader_type = b.reader_type.unwrap_or_else(|| if is_host { "pc".to_string() } else { "mobile".to_string() });
        let now = now_ms();
        let mut st = state.lock().unwrap();
        let mut changed = false;
        let mut ack_ids: Vec<String> = Vec::new();
        for item in st.clipboard.iter_mut() {
            if !item.read && item.sender_type != reader_type {
                item.read = true;
                item.read_ts = now;
                changed = true;
            }
            if reader_type == "mobile" && item.sender_type != "mobile" {
                ack_ids.push(item.id.clone());
            }
        }
        let deliv_changed = if reader_type == "mobile" && !ack_ids.is_empty() {
            mark_clips_delivered(Some(&ack_ids))
        } else {
            false
        };
        if changed || deliv_changed {
            st.config.chat_history = st.clipboard.clone();
            st.save_config();
            let pending_ids = pending_clip_ids_snapshot();
            let items = annotate_clipboard_items(&st.clipboard, &pending_ids);
            st.emit_sse("clipboard_updated", serde_json::json!({ "items": items }));
        }
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "changed": changed || deliv_changed })));
    }

    if method == Method::POST && path == "/api/chat/cleanup" {
        let mut st = state.lock().unwrap();
        let removed = cleanup_old_chat_media(&mut st);
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "removed": removed })));
    }

    if method == Method::GET && path == "/api/phone/synced-photos" {
        let photos = state.lock().unwrap().synced_photos.clone();
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "photos": photos })));
    }

    if method == Method::POST && path == "/api/phone/synced-photos/clear" {
        let mut st = state.lock().unwrap();
        st.synced_photos.clear();
        st.config.synced_photos.clear();
        st.save_config();
        st.emit_sse("settings_updated", serde_json::json!({ "synced_photos_count": 0 }));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
    }

    if is_host && method == Method::POST && path == "/api/settings/pick-mirror-dir" {
        let picked = tokio::task::spawn_blocking(|| {
            rfd::FileDialog::new()
                .set_title("Choose Two-Way Mirror Sync Folder")
                .pick_folder()
        })
        .await
        .ok()
        .flatten();
        if let Some(p) = picked {
            let p_str = p.to_string_lossy().to_string();
            let mut st = state.lock().unwrap();
            st.config.mirror_sync_dir = p_str.clone();
            st.save_config();
            st.emit_sse("settings_updated", serde_json::json!({ "mirror_sync_dir": p_str }));
            return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "dir": p_str })));
        }
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": false })));
    }

    if method == Method::GET && path == "/api/mirror/manifest" {
        let (enabled, dir_str) = {
            let st = state.lock().unwrap();
            (st.config.mirror_sync_enabled, st.config.mirror_sync_dir.clone())
        };
        if !enabled || dir_str.trim().is_empty() {
            return Ok(json_resp(StatusCode::OK, serde_json::json!({ "enabled": false, "dir": "", "files": [] })));
        }
        let dir = PathBuf::from(&dir_str);
        let mut files = Vec::new();
        if dir.is_dir() {
            if let Ok(rd) = std::fs::read_dir(&dir) {
                for entry in rd.flatten() {
                    if let Ok(meta) = entry.metadata() {
                        if meta.is_file() {
                            let name = entry.file_name().to_string_lossy().to_string();
                            let modified_ms = meta
                                .modified()
                                .ok()
                                .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                                .map(|d| d.as_millis() as u64)
                                .unwrap_or(0);
                            files.push(serde_json::json!({
                                "name": name,
                                "size": meta.len(),
                                "modified_ms": modified_ms,
                            }));
                        }
                    }
                }
            }
        }
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "enabled": true, "dir": dir_str, "files": files })));
    }

    if method == Method::GET && path == "/api/link/preview" {
        let q = parse_query(req.uri());
        let raw_url = q.get("url").cloned().unwrap_or_default().trim().to_string();
        if !(raw_url.starts_with("http://") || raw_url.starts_with("https://")) || raw_url.contains([' ', '\n', '\r', '"', '\'']) {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Invalid URL" })));
        }
        let host_part = raw_url
            .split("://")
            .nth(1)
            .unwrap_or("")
            .split(['/', '?', '#'])
            .next()
            .unwrap_or("")
            .split('@')
            .last()
            .unwrap_or("")
            .to_ascii_lowercase();
        let host_only = host_part.split(':').next().unwrap_or("");
        if host_only.is_empty()
            || host_only == "localhost"
            || host_only.starts_with("127.")
            || host_only == "0.0.0.0"
            || host_only.starts_with("169.254.")
            || host_part.starts_with("[::1]")
        {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Blocked host" })));
        }
        let url_clone = raw_url.clone();
        let html_opt = tokio::task::spawn_blocking(move || {
            let mut cmd = std::process::Command::new("curl.exe");
            cmd.args(["-sL", "--max-time", "4", "--max-filesize", "262144", "-A", "DropLane/1.0", &url_clone]);
            #[cfg(windows)]
            {
                use std::os::windows::process::CommandExt;
                cmd.creation_flags(0x0800_0000);
            }
            cmd.output().ok().map(|o| String::from_utf8_lossy(&o.stdout).to_string())
        })
        .await
        .ok()
        .flatten();
        if let Some(html) = html_opt {
            let title = extract_meta_content(&html, "og:title")
                .or_else(|| extract_html_tag(&html, "<title", "</title>"))
                .map(|s| decode_html_entities(&s))
                .unwrap_or_default();
            let description = extract_meta_content(&html, "og:description")
                .or_else(|| extract_meta_content(&html, "description"))
                .map(|s| decode_html_entities(&s))
                .unwrap_or_default();
            let image = extract_meta_content(&html, "og:image")
                .map(|s| decode_html_entities(&s))
                .unwrap_or_default();
            return Ok(json_resp(StatusCode::OK, serde_json::json!({
                "ok": true,
                "url": raw_url,
                "title": title,
                "description": description,
                "image": image,
            })));
        }
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": false, "url": raw_url })));
    }

    // ---- Live Clipboard & Quick Text Sync ----

    if method == Method::GET && path == "/api/clipboard" {
        let pending_ids = pending_clip_ids_snapshot();
        let items = annotate_clipboard_items(&state.lock().unwrap().clipboard, &pending_ids);
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "items": items })));
    }

    if method == Method::POST && path == "/api/clipboard" {
        #[derive(Deserialize)]
        struct Body {
            text: String,
            sender_name: Option<String>,
            sender_type: Option<String>,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let txt = b.text.replace("\r\n", "\n").replace('\r', "\n");
        if txt.trim().is_empty() {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Empty text" })));
        }
        let mut st = state.lock().unwrap();
        let item = ClipboardItem {
            id: next_id("clp"),
            text: txt.clone(),
            sender_name: b
                .sender_name
                .filter(|s| !s.trim().is_empty())
                .unwrap_or_else(|| if is_host { st.config.device_name.clone() } else { "Phone".to_string() }),
            sender_type: b
                .sender_type
                .unwrap_or_else(|| if is_host { "pc".to_string() } else { "mobile".to_string() }),
            ts: now_ms(),
            kind: "text".to_string(),
            media_url: String::new(),
            media_name: String::new(),
            pinned: false,
            read: false,
            read_ts: 0,
        };
        if st.config.auto_open_links && item.sender_type != "pc" && (txt.starts_with("http://") || txt.starts_with("https://")) {
            let url_open = txt.clone();
            std::thread::spawn(move || { let _ = open::that(url_open); });
        }
        st.clipboard.insert(0, item.clone());
        if st.clipboard.len() > 80 {
            st.clipboard.truncate(80);
        }
        st.config.chat_history = st.clipboard.clone();
        st.save_config();
        let phone_online = has_online_mobile(&st);
        let from_pc = item.sender_type != "mobile";
        if from_pc {
            mark_clip_undelivered(&item.id);
        }
        prune_pending_clips(&st.clipboard);
        let pending_ids = pending_clip_ids_snapshot();
        let items = annotate_clipboard_items(&st.clipboard, &pending_ids);
        let item_json = annotate_clipboard_item(&item, &pending_ids);
        st.emit_sse("clipboard_updated", serde_json::json!({ "items": items, "latest": item_json }));
        let should_toast = item.sender_type != "pc";
        let toast_title = format!("DropLane • {}", item.sender_name);
        let toast_body = item.text.clone();
        drop(st);
        if should_toast {
            win::show_windows_toast(&toast_title, &toast_body);
        }
        let queued_for_phone = from_pc && !phone_online;
        let status_text = if queued_for_phone {
            "Queued for delivery when both devices are online"
        } else {
            "Sent"
        };
        return Ok(json_resp(
            StatusCode::OK,
            serde_json::json!({
                "ok": true,
                "item": item_json,
                "phone_online": phone_online,
                "queued_for_phone": queued_for_phone,
                "status_text": status_text
            }),
        ));
    }

    if is_host && method == Method::POST && path == "/api/clipboard/push-pc" {
        let txt = tokio::task::spawn_blocking(win::read_pc_clipboard_text)
            .await
            .ok()
            .flatten();
        let Some(txt) = txt else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "PC clipboard has no text" })));
        };
        let mut st = state.lock().unwrap();
        let item = ClipboardItem {
            id: next_id("clp"),
            text: txt,
            sender_name: st.config.device_name.clone(),
            sender_type: "pc".to_string(),
            ts: now_ms(),
            kind: "text".to_string(),
            media_url: String::new(),
            media_name: String::new(),
            pinned: false,
            read: false,
            read_ts: 0,
        };
        st.clipboard.insert(0, item.clone());
        if st.clipboard.len() > 80 {
            st.clipboard.truncate(80);
        }
        st.config.chat_history = st.clipboard.clone();
        st.save_config();
        let phone_online = has_online_mobile(&st);
        let from_pc = item.sender_type != "mobile";
        if from_pc {
            mark_clip_undelivered(&item.id);
        }
        prune_pending_clips(&st.clipboard);
        let pending_ids = pending_clip_ids_snapshot();
        let items = annotate_clipboard_items(&st.clipboard, &pending_ids);
        let item_json = annotate_clipboard_item(&item, &pending_ids);
        st.emit_sse("clipboard_updated", serde_json::json!({ "items": items, "latest": item_json }));
        let should_toast = item.sender_type != "pc";
        let toast_title = format!("DropLane • {}", item.sender_name);
        let toast_body = item.text.clone();
        drop(st);
        if should_toast {
            win::show_windows_toast(&toast_title, &toast_body);
        }
        let queued_for_phone = from_pc && !phone_online;
        let status_text = if queued_for_phone {
            "Queued for delivery when both devices are online"
        } else {
            "Sent"
        };
        return Ok(json_resp(
            StatusCode::OK,
            serde_json::json!({
                "ok": true,
                "item": item_json,
                "phone_online": phone_online,
                "queued_for_phone": queued_for_phone,
                "status_text": status_text
            }),
        ));
    }

    if method == Method::POST && path == "/api/chat/media" {
        let q = parse_query(req.uri());
        let content_type_hdr = req
            .headers()
            .get(header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .map(|s| s.to_string());
        let raw_name = q.get("name").cloned().unwrap_or_default();
        let resolved_name = ensure_filename_with_ext(&raw_name, content_type_hdr.as_deref());
        let clean_name = sanitize_rel_path(&resolved_name)
            .file_name()
            .map(|n| n.to_string_lossy().to_string())
            .filter(|s| !s.is_empty())
            .unwrap_or(resolved_name);
        let ext_lower = Path::new(&clean_name)
            .extension()
            .and_then(|e| e.to_str())
            .unwrap_or("")
            .to_ascii_lowercase();
        let req_kind = q.get("kind").map(|s| s.as_str()).unwrap_or("");
        let kind = if req_kind == "audio" {
            "audio".to_string()
        } else {
            match ext_lower.as_str() {
                "png" | "jpg" | "jpeg" | "webp" | "gif" | "bmp" | "svg" | "heic" | "avif" => "image".to_string(),
                "mp3" | "wav" | "ogg" | "m4a" | "flac" | "aac" => "audio".to_string(),
                "mp4" | "mov" | "mkv" | "avi" | "m4v" | "webm" => "video".to_string(),
                _ => "file".to_string(),
            }
        };
        let stored_name = format!("{}_{}", next_id("med"), clean_name);
        let media_dir = win::app_data_dir().join("chat_media");
        let _ = std::fs::create_dir_all(&media_dir);
        let dest = media_dir.join(&stored_name);

        let Ok(file) = tokio::fs::File::create(&dest).await else {
            return Ok(json_resp(StatusCode::INTERNAL_SERVER_ERROR, serde_json::json!({ "error": "Failed creating chat file" })));
        };
        let mut writer = tokio::io::BufWriter::with_capacity(256 * 1024, file);
        let mut written: u64 = 0;
        let max_bytes: u64 = 500 * 1024 * 1024;
        let mut too_big = false;
        let mut write_err = false;
        let mut body = req.into_body();
        while let Some(frame_res) = body.frame().await {
            match frame_res {
                Ok(frame) => {
                    if let Some(d) = frame.data_ref() {
                        written += d.len() as u64;
                        if written > max_bytes {
                            too_big = true;
                            break;
                        }
                        if writer.write_all(d).await.is_err() {
                            write_err = true;
                            break;
                        }
                    }
                }
                Err(_) => break,
            }
        }
        let _ = writer.flush().await;
        drop(writer);
        if too_big {
            let _ = tokio::fs::remove_file(&dest).await;
            return Ok(json_resp(StatusCode::PAYLOAD_TOO_LARGE, serde_json::json!({ "error": "Max 500 MB for chat attachment" })));
        }
        if written == 0 || write_err {
            let _ = tokio::fs::remove_file(&dest).await;
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Failed saving chat attachment" })));
        }
        let url_rel = format!("/api/chat/media/{stored_name}");
        let mut st = state.lock().unwrap();
        let item = ClipboardItem {
            id: next_id("clp"),
            text: format!("{} ({} KB)", clean_name, (written / 1024).max(1)),
            sender_name: q
                .get("sender_name")
                .cloned()
                .filter(|s| !s.trim().is_empty())
                .unwrap_or_else(|| if is_host { st.config.device_name.clone() } else { "Phone".to_string() }),
            sender_type: q
                .get("sender_type")
                .cloned()
                .unwrap_or_else(|| if is_host { "pc".to_string() } else { "mobile".to_string() }),
            ts: now_ms(),
            kind,
            media_url: url_rel,
            media_name: clean_name.clone(),
            pinned: false,
            read: false,
            read_ts: 0,
        };
        st.clipboard.insert(0, item.clone());
        if st.clipboard.len() > 80 {
            st.clipboard.truncate(80);
        }
        st.config.chat_history = st.clipboard.clone();
        st.save_config();
        let phone_online = has_online_mobile(&st);
        let from_pc = item.sender_type != "mobile";
        if from_pc {
            mark_clip_undelivered(&item.id);
        }
        prune_pending_clips(&st.clipboard);
        let pending_ids = pending_clip_ids_snapshot();
        let items = annotate_clipboard_items(&st.clipboard, &pending_ids);
        let item_json = annotate_clipboard_item(&item, &pending_ids);
        st.emit_sse("clipboard_updated", serde_json::json!({ "items": items, "latest": item_json }));
        let mut saved_path: Option<String> = None;
        if q.get("autosave").map(|s| s.as_str()) == Some("1") {
            let target_dir = win::smart_dest_dir(Path::new(&st.config.save_dir), &clean_name, st.config.auto_sort_files);
            if std::fs::create_dir_all(&target_dir).is_ok() {
                let target = unique_dest_path(&target_dir.join(&clean_name));
                if std::fs::copy(&dest, &target).is_ok() {
                    saved_path = Some(target.to_string_lossy().to_string());
                }
            }
        }
        let queued_for_phone = from_pc && !phone_online;
        let status_text = if queued_for_phone {
            "Queued for delivery when both devices are online"
        } else {
            "Sent"
        };
        return Ok(json_resp(
            StatusCode::OK,
            serde_json::json!({
                "ok": true,
                "item": item_json,
                "saved_path": saved_path,
                "phone_online": phone_online,
                "queued_for_phone": queued_for_phone,
                "status_text": status_text
            }),
        ));
    }

    if is_host && method == Method::POST && path == "/api/chat/save" {
        #[derive(Deserialize)]
        struct Body {
            id: String,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let found = {
            let st = state.lock().unwrap();
            st.clipboard
                .iter()
                .find(|c| c.id == b.id && !c.media_url.is_empty())
                .map(|c| {
                    let stored = Path::new(&c.media_url)
                        .file_name()
                        .map(|n| n.to_string_lossy().to_string())
                        .unwrap_or_default();
                    (
                        stored,
                        c.media_name.clone(),
                        PathBuf::from(&st.config.save_dir),
                        st.config.auto_sort_files,
                    )
                })
        };
        if let Some((stored, media_name, save_dir, smart_sort)) = found {
            let src = win::app_data_dir().join("chat_media").join(&stored);
            if src.is_file() {
                let target_base = win::smart_dest_dir(&save_dir, &media_name, smart_sort);
                let _ = std::fs::create_dir_all(&target_base);
                let dest = unique_dest_path(&target_base.join(&media_name));
                if std::fs::copy(&src, &dest).is_ok() {
                    return Ok(json_resp(
                        StatusCode::OK,
                        serde_json::json!({ "ok": true, "saved_path": dest.to_string_lossy() }),
                    ));
                }
            }
        }
        return Ok(json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "error": "Chat file not found" })));
    }

    if method == Method::GET && path.starts_with("/api/chat/media/") {
        let name = path.trim_start_matches("/api/chat/media/");
        let clean = Path::new(name).file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_default();
        let p = win::app_data_dir().join("chat_media").join(&clean);
        if p.is_file() {
            return Ok(stream_file_response(&req, &p, &clean, true).await);
        }
        return Ok(json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "error": "Not found" })));
    }

    if is_host && method == Method::POST && path == "/api/chat/open" {
        #[derive(Deserialize)]
        struct Body {
            media_url: String,
        }
        if let Ok(b) = read_json_body::<Body>(req).await {
            let name = b.media_url.split('?').next().unwrap_or("").trim_start_matches("/api/chat/media/");
            let clean = Path::new(name).file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_default();
            let p = win::app_data_dir().join("chat_media").join(&clean);
            if p.is_file() {
                let _ = open::that(&p);
                return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
            }
        }
        return Ok(json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "ok": false, "error": "File not found" })));
    }

    if method == Method::POST && path.starts_with("/api/clipboard/") && path.ends_with("/pin") {
        let id = path
            .trim_start_matches("/api/clipboard/")
            .trim_end_matches("/pin");
        let mut st = state.lock().unwrap();
        if let Some(c) = st.clipboard.iter_mut().find(|c| c.id == id) {
            c.pinned = !c.pinned;
        }
        st.config.chat_history = st.clipboard.clone();
        st.save_config();
        let items = st.clipboard.clone();
        st.emit_sse("clipboard_updated", serde_json::json!({ "items": items }));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "items": items })));
    }

    if method == Method::DELETE && path == "/api/clipboard" {
        let mut st = state.lock().unwrap();
        let media_dir = win::app_data_dir().join("chat_media");
        for c in &st.clipboard {
            if !c.media_url.is_empty() {
                if let Some(fname) = c.media_url.split('?').next().and_then(|u| u.rsplit('/').next()) {
                    let clean = Path::new(fname).file_name().unwrap_or_default();
                    if !clean.is_empty() {
                        let _ = std::fs::remove_file(media_dir.join(clean));
                    }
                }
            }
        }
        st.clipboard.clear();
        st.config.chat_history.clear();
        st.save_config();
        clear_pending_clips();
        st.emit_sse("clipboard_updated", serde_json::json!({ "items": [] }));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
    }

    if method == Method::DELETE && path.starts_with("/api/clipboard/") {
        let id = path.trim_start_matches("/api/clipboard/");
        let mut st = state.lock().unwrap();
        let media_dir = win::app_data_dir().join("chat_media");
        for c in st.clipboard.iter().filter(|c| c.id == id && !c.media_url.is_empty()) {
            if let Some(fname) = c.media_url.split('?').next().and_then(|u| u.rsplit('/').next()) {
                let clean = Path::new(fname).file_name().unwrap_or_default();
                if !clean.is_empty() {
                    let _ = std::fs::remove_file(media_dir.join(clean));
                }
            }
        }
        st.clipboard.retain(|c| c.id != id);
        st.config.chat_history = st.clipboard.clone();
        st.save_config();
        remove_clip_from_pending(id);
        let pending_ids = pending_clip_ids_snapshot();
        let items = annotate_clipboard_items(&st.clipboard, &pending_ids);
        st.emit_sse("clipboard_updated", serde_json::json!({ "items": items }));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
    }

    // ---- Shared PC Folder Browser (Vault) ----

    if method == Method::GET && path == "/api/vault" {
        let q = parse_query(req.uri());
        let rel = q.get("dir").cloned().unwrap_or_default();
        let recursive = q.get("recursive").map(|v| v == "1" || v == "true").unwrap_or(false);
        let save_dir = PathBuf::from(&state.lock().unwrap().config.save_dir);
        let _ = std::fs::create_dir_all(&save_dir);
        let Some(target) = resolve_safe_in_dir(&save_dir, &rel) else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Invalid path" })));
        };
        let mut items = Vec::new();
        if recursive {
            for ent in WalkDir::new(&target)
                .max_depth(4)
                .into_iter()
                .filter_entry(|e| {
                    if e.depth() == 0 {
                        return true;
                    }
                    let nm = e.file_name().to_string_lossy();
                    nm != ".droplane_tmp" && nm != ".swiftshare_tmp" && !nm.starts_with('.')
                })
                .flatten()
            {
                if ent.depth() == 0 {
                    continue;
                }
                let Ok(meta) = ent.metadata() else { continue };
                if !meta.is_file() {
                    continue;
                }
                let name = ent.file_name().to_string_lossy().to_string();
                let ext = ent
                    .path()
                    .extension()
                    .and_then(|e| e.to_str())
                    .unwrap_or("")
                    .to_lowercase();
                let Ok(sub_rel) = ent.path().strip_prefix(&save_dir) else { continue };
                let rel_path = sub_rel.to_string_lossy().replace('\\', "/");
                let modified_ms = meta
                    .modified()
                    .ok()
                    .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                    .map(|d| d.as_millis() as u64)
                    .unwrap_or(0);
                items.push(serde_json::json!({
                    "name": name,
                    "rel_path": rel_path,
                    "is_dir": false,
                    "size": meta.len(),
                    "ext": ext,
                    "modified_ms": modified_ms,
                }));
            }
        } else if let Ok(rd) = std::fs::read_dir(&target) {
            for ent in rd.flatten() {
                let name = ent.file_name().to_string_lossy().to_string();
                if name == ".droplane_tmp" || name == ".swiftshare_tmp" || name.starts_with('.') {
                    continue;
                }
                let Ok(meta) = ent.metadata() else { continue };
                let is_dir = meta.is_dir();
                let ext = if is_dir {
                    "folder".to_string()
                } else {
                    ent.path()
                        .extension()
                        .and_then(|e| e.to_str())
                        .unwrap_or("")
                        .to_lowercase()
                };
                let rel_path = if rel.is_empty() {
                    name.clone()
                } else {
                    format!("{}/{}", rel.trim_matches('/'), name)
                };
                let modified_ms = meta
                    .modified()
                    .ok()
                    .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                    .map(|d| d.as_millis() as u64)
                    .unwrap_or(0);
                items.push(serde_json::json!({
                    "name": name,
                    "rel_path": rel_path,
                    "is_dir": is_dir,
                    "size": if is_dir { 0 } else { meta.len() },
                    "ext": ext,
                    "modified_ms": modified_ms,
                }));
            }
        }
        items.sort_by(|a, b| {
            let ad = a["is_dir"].as_bool().unwrap_or(false);
            let bd = b["is_dir"].as_bool().unwrap_or(false);
            bd.cmp(&ad).then_with(|| {
                b["modified_ms"]
                    .as_u64()
                    .unwrap_or(0)
                    .cmp(&a["modified_ms"].as_u64().unwrap_or(0))
            })
        });
        if recursive && items.len() > 250 {
            items.truncate(250);
        }
        return Ok(json_resp(
            StatusCode::OK,
            serde_json::json!({ "dir": rel.trim_matches('/'), "items": items }),
        ));
    }

    if method == Method::POST && path == "/api/vault/mkdir" {
        #[derive(Deserialize)]
        struct Body {
            dir: Option<String>,
            name: String,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let clean_name = sanitize_rel_path(&b.name);
        if clean_name.as_os_str().is_empty() {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Invalid folder name" })));
        }
        let save_dir = PathBuf::from(&state.lock().unwrap().config.save_dir);
        let Some(parent) = resolve_safe_in_dir(&save_dir, b.dir.as_deref().unwrap_or("")) else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Invalid path" })));
        };
        let target = parent.join(clean_name);
        if std::fs::create_dir_all(&target).is_err() {
            return Ok(json_resp(StatusCode::INTERNAL_SERVER_ERROR, serde_json::json!({ "error": "Failed creating folder" })));
        }
        state.lock().unwrap().emit_sse("vault_updated", serde_json::json!({}));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
    }

    if is_host && method == Method::DELETE && path == "/api/vault" {
        let q = parse_query(req.uri());
        let rel = q.get("path").cloned().unwrap_or_default();
        if rel.is_empty() {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Path required" })));
        }
        let save_dir = PathBuf::from(&state.lock().unwrap().config.save_dir);
        if let Some(target) = resolve_safe_in_dir(&save_dir, &rel) {
            if target.is_dir() {
                let _ = std::fs::remove_dir_all(&target);
            } else {
                let _ = std::fs::remove_file(&target);
            }
            state.lock().unwrap().emit_sse("vault_updated", serde_json::json!({}));
            return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
        }
        return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Invalid path" })));
    }

    if method == Method::GET && path == "/api/vault/thumb" {
        let q = parse_query(req.uri());
        let rel = q.get("path").cloned().unwrap_or_default();
        let save_dir = PathBuf::from(&state.lock().unwrap().config.save_dir);
        if let Some(target) = resolve_safe_in_dir(&save_dir, &rel) {
            if let Some(resp) = serve_image_thumb(&target).await {
                return Ok(resp);
            }
        }
        return Ok(json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "error": "Not found" })));
    }

    if method == Method::GET && path == "/api/vault/download" {
        let q = parse_query(req.uri());
        let rel = q.get("path").cloned().unwrap_or_default();
        let preview = q.get("preview").map(|v| v == "1").unwrap_or(false);
        let save_dir = PathBuf::from(&state.lock().unwrap().config.save_dir);
        if let Some(target) = resolve_safe_in_dir(&save_dir, &rel) {
            if target.is_file() {
                let name = target
                    .file_name()
                    .map(|n| n.to_string_lossy().to_string())
                    .unwrap_or_else(|| "file".to_string());
                return Ok(stream_file_response(&req, &target, &name, preview).await);
            }
        }
        return Ok(json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "error": "File not found" })));
    }

    if method == Method::GET && path == "/api/vault/zip" {
        let q = parse_query(req.uri());
        let rel = q.get("path").cloned().unwrap_or_default();
        let save_dir = PathBuf::from(&state.lock().unwrap().config.save_dir);
        if let Some(target) = resolve_safe_in_dir(&save_dir, &rel) {
            if target.is_dir() {
                let name = target
                    .file_name()
                    .map(|n| n.to_string_lossy().to_string())
                    .unwrap_or_else(|| "DropLane_Folder".to_string());
                return Ok(stream_folder_zip_response(target, name));
            }
        }
        return Ok(json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "error": "Folder not found" })));
    }

    // ---- Temporary & Burn-After-Download Share Links ----

    if method == Method::POST && path == "/api/share-link" {
        #[derive(Deserialize)]
        struct Body {
            source: String, // "selection" | "vault"
            target: String,
            max_downloads: Option<usize>,
            ttl_seconds: Option<u64>,
        }
        let Ok(b) = read_json_body::<Body>(req).await else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "Bad JSON" })));
        };
        let resolved: Option<(PathBuf, String, u64)> = if b.source == "selection" && is_host {
            let st = state.lock().unwrap();
            st.selection
                .iter()
                .find(|s| s.id == b.target && !s.is_dir)
                .map(|s| (PathBuf::from(&s.path), s.name.clone(), s.size))
        } else if b.source == "vault" {
            let save_dir = PathBuf::from(&state.lock().unwrap().config.save_dir);
            resolve_safe_in_dir(&save_dir, &b.target).and_then(|p| {
                let meta = std::fs::metadata(&p).ok()?;
                if meta.is_file() {
                    let name = p.file_name()?.to_string_lossy().to_string();
                    Some((p, name, meta.len()))
                } else {
                    None
                }
            })
        } else {
            None
        };

        let Some((disk_path, name, size)) = resolved else {
            return Ok(json_resp(StatusCode::BAD_REQUEST, serde_json::json!({ "error": "File not found" })));
        };
        let tok = next_id("s");
        let ttl_ms = b.ttl_seconds.unwrap_or(3600).max(60) * 1000;
        let expires_at = now_ms() + ttl_ms;
        let max_dl = b.max_downloads.filter(|&m| m > 0);
        let ips = win::detect_all_lan_ips();
        let primary_ip = ips.first().cloned().unwrap_or_else(|| "127.0.0.1".to_string());
        let port = {
            let mut st = state.lock().unwrap();
            st.share_links.insert(
                tok.clone(),
                ShareLink {
                    token: tok.clone(),
                    disk_path,
                    name: name.clone(),
                    size,
                    remaining_downloads: max_dl,
                    expires_at,
                },
            );
            st.config.port
        };
        let url = format!("http://{primary_ip}:{port}/s/{tok}");
        return Ok(json_resp(
            StatusCode::OK,
            serde_json::json!({ "ok": true, "token": tok, "url": url, "name": name, "max_downloads": max_dl, "expires_at": expires_at }),
        ));
    }

    // ---- PC -> Phone Streaming Downloads & Range + Folder ZIP ----

    if method == Method::DELETE && path == "/api/offers" {
        let mut st = state.lock().unwrap();
        st.offers.clear();
        sync_offers_to_pending_store(&st.offers);
        st.emit_sse("offers_updated", serde_json::json!({ "offers": [] }));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true })));
    }

    if method == Method::DELETE && path.starts_with("/api/offers/") {
        let oid = path.trim_start_matches("/api/offers/");
        let mut st = state.lock().unwrap();
        st.offers.retain(|o| o.id != oid);
        sync_offers_to_pending_store(&st.offers);
        let mut tr_changed = false;
        for tr in st.transfers.iter_mut() {
            if tr.id == oid && tr.status == "queued" {
                tr.status = "done".to_string();
                tr.received_bytes = tr.size;
                tr_changed = true;
            }
        }
        if tr_changed {
            let transfers = st.transfers.clone();
            st.emit_sse("transfers_updated", serde_json::json!({ "transfers": transfers }));
        }
        let offs = st.offers.clone();
        st.emit_sse("offers_updated", serde_json::json!({ "offers": offs }));
        return Ok(json_resp(StatusCode::OK, serde_json::json!({ "ok": true, "offers": offs })));
    }

    if method == Method::GET && path.starts_with("/api/offer/") {
        let rest = path.trim_start_matches("/api/offer/");
        let parts: Vec<&str> = rest.split('/').collect();
        if parts.len() == 3 && parts[1] == "thumb" {
            let offer_id = parts[0];
            let item_id = parts[2];
            let disk_path = {
                let st = state.lock().unwrap();
                st.offers
                    .iter()
                    .find(|o| o.id == offer_id)
                    .and_then(|o| o.items.iter().find(|i| i.id == item_id && !i.is_dir))
                    .map(|i| i.disk_path.clone())
            };
            if let Some(p) = disk_path {
                if let Some(resp) = serve_image_thumb(&p).await {
                    return Ok(resp);
                }
            }
            return Ok(json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "error": "Not found" })));
        }
        if parts.len() == 2 && parts[1] == "zip" {
            let offer_id = parts[0];
            let items = {
                let st = state.lock().unwrap();
                st.offers
                    .iter()
                    .find(|o| o.id == offer_id)
                    .map(|o| o.items.clone())
            };
            let Some(items) = items else {
                return Ok(json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "error": "Offer not found" })));
            };

            let (tx, body_rx) = mpsc::channel::<Result<Frame<Bytes>, std::io::Error>>(32);
            std::thread::spawn(move || {
                let mut zip = StreamZip::new(ChannelWriter::new(tx));
                for item in &items {
                    if item.is_dir {
                        let base = &item.disk_path;
                        let root_name = &item.name;
                        for entry in WalkDir::new(base).into_iter().flatten() {
                            if entry.file_type().is_file() {
                                if let Ok(rel) = entry.path().strip_prefix(base) {
                                    let entry_name = format!(
                                        "{}/{}",
                                        root_name,
                                        rel.to_string_lossy().replace('\\', "/")
                                    );
                                    let _ = zip.add_file(&entry_name, entry.path());
                                }
                            }
                        }
                    } else {
                        let _ = zip.add_file(&item.name, &item.disk_path);
                    }
                }
                let _ = zip.finish();
            });

            let body = ChannelBody { rx: body_rx }.boxed();
            return Ok(Response::builder()
                .status(StatusCode::OK)
                .header(header::CONTENT_TYPE, "application/zip")
                .header(
                    header::CONTENT_DISPOSITION,
                    "attachment; filename=\"DropLane_Bundle.zip\"",
                )
                .body(body)
                .unwrap());
        }

        if parts.len() == 3 && parts[1] == "item" {
            let offer_id = parts[0];
            let item_id = parts[2];
            let item = {
                let st = state.lock().unwrap();
                st.offers
                    .iter()
                    .find(|o| o.id == offer_id)
                    .and_then(|o| o.items.iter().find(|i| i.id == item_id))
                    .cloned()
            };
            let Some(item) = item else {
                return Ok(json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "error": "Item not found" })));
            };

            if item.is_dir {
                return Ok(stream_folder_zip_response(item.disk_path, item.name));
            }
            let preview = parse_query(req.uri()).get("preview").map(|v| v == "1").unwrap_or(false);
            if preview {
                return Ok(stream_file_response(&req, &item.disk_path, &item.name, true).await);
            }
            return Ok(stream_offer_file_with_progress(
                &req,
                &item.disk_path,
                &item.name,
                Arc::clone(&state),
                format!("send_{offer_id}_{item_id}"),
            )
            .await);
        }
    }

    Ok(json_resp(
        StatusCode::NOT_FOUND,
        serde_json::json!({ "error": "Not found" }),
    ))
}

async fn phone_http_open(ip: &str, port: u16, uri_path: &str) -> Result<(u16, TcpStream, Vec<u8>), String> {
    let (status, _len, stream, leftover) = phone_http_open_with_len(ip, port, uri_path).await?;
    Ok((status, stream, leftover))
}

async fn phone_http_open_with_len(ip: &str, port: u16, uri_path: &str) -> Result<(u16, u64, TcpStream, Vec<u8>), String> {
    let mut stream = tokio::time::timeout(
        std::time::Duration::from_secs(5),
        TcpStream::connect(format!("{ip}:{port}")),
    )
    .await
    .map_err(|_| "Phone connection timeout".to_string())?
    .map_err(|e| format!("Phone connect error: {e}"))?;
    let _ = stream.set_nodelay(true);

    let req_hdr = format!("GET {uri_path} HTTP/1.1\r\nHost: {ip}:{port}\r\nConnection: close\r\n\r\n");
    stream
        .write_all(req_hdr.as_bytes())
        .await
        .map_err(|e| format!("Write error: {e}"))?;

    let mut hdr_buf = Vec::with_capacity(4096);
    let mut tmp = [0u8; 4096];
    let split_idx = loop {
        let n = stream.read(&mut tmp).await.map_err(|e| format!("Read error: {e}"))?;
        if n == 0 {
            return Err("Unexpected EOF reading phone headers".to_string());
        }
        hdr_buf.extend_from_slice(&tmp[..n]);
        if let Some(pos) = hdr_buf.windows(4).position(|w| w == b"\r\n\r\n") {
            break pos;
        }
        if hdr_buf.len() > 32768 {
            return Err("Header too large".to_string());
        }
    };

    let hdr_str = String::from_utf8_lossy(&hdr_buf[..split_idx]);
    let status = hdr_str
        .lines()
        .next()
        .and_then(|l| l.split_whitespace().nth(1))
        .and_then(|c| c.parse::<u16>().ok())
        .unwrap_or(200);
    let mut content_len: u64 = 0;
    for line in hdr_str.lines().skip(1) {
        if let Some((k, v)) = line.split_once(':') {
            if k.trim().eq_ignore_ascii_case("content-length") {
                if let Ok(n) = v.trim().parse::<u64>() {
                    content_len = n;
                }
            }
        }
    }
    let leftover = hdr_buf[split_idx + 4..].to_vec();
    Ok((status, content_len, stream, leftover))
}

async fn phone_http_get_bytes(ip: &str, port: u16, uri_path: &str) -> Result<(u16, Vec<u8>), String> {
    let (status, mut stream, mut body) = phone_http_open(ip, port, uri_path).await?;
    let mut buf = [0u8; 65536];
    loop {
        let n = stream.read(&mut buf).await.map_err(|e| format!("Read error: {e}"))?;
        if n == 0 {
            break;
        }
        body.extend_from_slice(&buf[..n]);
    }
    Ok((status, body))
}

async fn phone_http_post_bytes(
    ip: &str,
    port: u16,
    uri_path: &str,
    content_type: &str,
    payload: &[u8],
) -> Result<(u16, Vec<u8>), String> {
    let addr = format!("{ip}:{port}");
    let mut stream = tokio::time::timeout(
        std::time::Duration::from_secs(5),
        TcpStream::connect(&addr),
    )
    .await
    .map_err(|_| "Phone connection timed out".to_string())?
    .map_err(|e| format!("Phone offline: {e}"))?;
    let req_head = format!(
        "POST {uri_path} HTTP/1.1\r\nHost: {addr}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        payload.len()
    );
    stream
        .write_all(req_head.as_bytes())
        .await
        .map_err(|e| format!("Write header failed: {e}"))?;
    stream
        .write_all(payload)
        .await
        .map_err(|e| format!("Write body failed: {e}"))?;
    let mut resp = Vec::new();
    let mut buf = [0u8; 16384];
    loop {
        let n = stream.read(&mut buf).await.map_err(|e| format!("Read error: {e}"))?;
        if n == 0 {
            break;
        }
        resp.extend_from_slice(&buf[..n]);
    }
    let Some(split_idx) = resp.windows(4).position(|w| w == b"\r\n\r\n") else {
        return Err("Invalid response from phone".to_string());
    };
    let head = String::from_utf8_lossy(&resp[..split_idx]);
    let status = head
        .lines()
        .next()
        .and_then(|l| l.split_whitespace().nth(1))
        .and_then(|s| s.parse::<u16>().ok())
        .unwrap_or(502);
    Ok((status, resp[split_idx + 4..].to_vec()))
}

async fn stream_offer_file_with_progress(
    req: &Request<Incoming>,
    disk_path: &Path,
    display_name: &str,
    state: SharedState,
    job_id: String,
) -> Response<BoxBody> {
    let Ok(mut file) = tokio::fs::File::open(disk_path).await else {
        return json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "error": "File missing" }));
    };
    let Ok(meta) = file.metadata().await else {
        return json_resp(StatusCode::NOT_FOUND, serde_json::json!({ "error": "Stat failed" }));
    };
    let total = meta.len();
    let mut start = 0u64;
    let mut end = total.saturating_sub(1);
    let mut partial = false;
    if let Some(range_hdr) = req.headers().get(header::RANGE).and_then(|v| v.to_str().ok()) {
        if let Some(spec) = range_hdr.strip_prefix("bytes=") {
            if let Some((s, e)) = spec.split_once('-') {
                if let Ok(sv) = s.parse::<u64>() {
                    start = sv.min(total.saturating_sub(1));
                    partial = true;
                }
                if !e.is_empty() {
                    if let Ok(ev) = e.parse::<u64>() {
                        end = ev.min(total.saturating_sub(1));
                    }
                }
            }
        }
    }
    let len = if total == 0 { 0 } else { end.saturating_sub(start) + 1 };
    if start > 0 {
        let _ = file.seek(SeekFrom::Start(start)).await;
    }

    let cancel_flag = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let saved_path_str = disk_path.to_string_lossy().to_string();
    let name_owned = display_name.to_string();
    {
        let mut st = state.lock().unwrap();
        st.pull_cancels.insert(job_id.clone(), Arc::clone(&cancel_flag));
        st.emit_sse(
            "phone_pull_progress",
            serde_json::json!({
                "job_id": job_id,
                "name": name_owned,
                "received": 0,
                "total": len,
                "speed_bps": 0,
                "pct": 0,
                "status": "active",
                "direction": "send",
                "saved_path": saved_path_str
            }),
        );
    }

    let (tx, body_rx) = mpsc::channel::<Result<Frame<Bytes>, std::io::Error>>(16);
    tokio::spawn(async move {
        let started = std::time::Instant::now();
        let mut last_emit = std::time::Instant::now();
        let mut remaining = len;
        let mut sent = 0u64;
        let mut buf = vec![0u8; 256 * 1024];
        let mut was_cancelled = false;
        let mut had_err = false;
        while remaining > 0 {
            if cancel_flag.load(std::sync::atomic::Ordering::Relaxed) {
                was_cancelled = true;
                break;
            }
            let want = (remaining as usize).min(buf.len());
            match file.read(&mut buf[..want]).await {
                Ok(0) => break,
                Ok(n) => {
                    remaining -= n as u64;
                    sent += n as u64;
                    if tx
                        .send(Ok(Frame::data(Bytes::copy_from_slice(&buf[..n]))))
                        .await
                        .is_err()
                    {
                        had_err = true;
                        break;
                    }
                    if last_emit.elapsed() >= std::time::Duration::from_millis(120) {
                        last_emit = std::time::Instant::now();
                        let secs = started.elapsed().as_secs_f64().max(0.05);
                        let speed = (sent as f64 / secs) as u64;
                        let pct = if len > 0 { ((sent as f64 / len as f64) * 100.0).min(100.0).round() as u64 } else { 100 };
                        let st = state.lock().unwrap();
                        st.emit_sse(
                            "phone_pull_progress",
                            serde_json::json!({
                                "job_id": job_id,
                                "name": name_owned,
                                "received": sent,
                                "total": len,
                                "speed_bps": speed,
                                "pct": pct,
                                "status": "active",
                                "direction": "send",
                                "saved_path": saved_path_str
                            }),
                        );
                    }
                }
                Err(e) => {
                    let _ = tx.send(Err(e)).await;
                    had_err = true;
                    break;
                }
            }
        }
        let secs = started.elapsed().as_secs_f64().max(0.001);
        let speed = (sent as f64 / secs) as u64;
        let mut st = state.lock().unwrap();
        st.pull_cancels.remove(&job_id);
        let final_status = if was_cancelled { "cancelled" } else if had_err { "error" } else { "done" };
        if !had_err && !was_cancelled {
            st.record_stat(sent, speed);
        }
        st.emit_sse(
            "phone_pull_progress",
            serde_json::json!({
                "job_id": job_id,
                "name": name_owned,
                "received": sent,
                "total": len,
                "speed_bps": speed,
                "pct": if final_status == "done" { 100 } else { 0 },
                "status": final_status,
                "direction": "send",
                "saved_path": saved_path_str
            }),
        );
    });

    let encoded = percent_encoding::utf8_percent_encode(
        display_name,
        percent_encoding::NON_ALPHANUMERIC,
    )
    .to_string();
    let mut builder = Response::builder()
        .status(if partial { StatusCode::PARTIAL_CONTENT } else { StatusCode::OK })
        .header(header::CONTENT_TYPE, mime_for_path(disk_path))
        .header(header::ACCEPT_RANGES, "bytes")
        .header(header::CONTENT_LENGTH, len.to_string())
        .header(
            header::CONTENT_DISPOSITION,
            format!("attachment; filename*=UTF-8''{encoded}"),
        );
    if partial && total > 0 {
        builder = builder.header(
            header::CONTENT_RANGE,
            format!("bytes {start}-{end}/{total}"),
        );
    }
    builder.body(ChannelBody { rx: body_rx }.boxed()).unwrap()
}

async fn phone_http_download_to_file<F>(
    ip: &str,
    port: u16,
    uri_path: &str,
    dest: &Path,
    expected_size: u64,
    cancel: Arc<std::sync::atomic::AtomicBool>,
    mut on_progress: F,
) -> Result<(u64, u64), String>
where
    F: FnMut(u64, u64, u64),
{
    let started = std::time::Instant::now();
    let mut last_emit = std::time::Instant::now();
    let (status, content_len, mut stream, leftover) = phone_http_open_with_len(ip, port, uri_path).await?;
    if status >= 400 {
        return Err(format!("Phone returned HTTP {status}"));
    }
    if cancel.load(std::sync::atomic::Ordering::Relaxed) {
        return Err("__CANCELLED__".to_string());
    }
    let total_expected = if content_len > 0 { content_len } else { expected_size };
    let f = std::fs::File::create(dest).map_err(|e| format!("Create file failed: {e}"))?;
    let mut writer = std::io::BufWriter::with_capacity(512 * 1024, f);
    let mut total: u64 = 0;
    if !leftover.is_empty() {
        writer.write_all(&leftover).map_err(|e| format!("Write failed: {e}"))?;
        total += leftover.len() as u64;
    }
    let mut buf = vec![0u8; 256 * 1024];
    loop {
        if cancel.load(std::sync::atomic::Ordering::Relaxed) {
            drop(writer);
            drop(stream);
            return Err("__CANCELLED__".to_string());
        }
        let read_res = tokio::time::timeout(
            std::time::Duration::from_secs(30),
            stream.read(&mut buf),
        )
        .await
        .map_err(|_| "Read timeout".to_string())?;
        let n = read_res.map_err(|e| format!("Read failed: {e}"))?;
        if n == 0 {
            break;
        }
        if cancel.load(std::sync::atomic::Ordering::Relaxed) {
            drop(writer);
            drop(stream);
            return Err("__CANCELLED__".to_string());
        }
        writer.write_all(&buf[..n]).map_err(|e| format!("Write failed: {e}"))?;
        total += n as u64;
        if last_emit.elapsed() >= std::time::Duration::from_millis(120) {
            last_emit = std::time::Instant::now();
            let secs = started.elapsed().as_secs_f64().max(0.05);
            let speed = (total as f64 / secs) as u64;
            on_progress(total, total_expected.max(total), speed);
        }
    }
    writer.flush().map_err(|e| format!("Flush failed: {e}"))?;
    let secs = started.elapsed().as_secs_f64().max(0.001);
    let speed = (total as f64 / secs) as u64;
    on_progress(total, total_expected.max(total), speed);
    Ok((total, speed))
}

fn ext_from_content_type(ct: &str) -> Option<&'static str> {
    let base = ct.split(';').next().unwrap_or("").trim().to_ascii_lowercase();
    match base.as_str() {
        "application/pdf" => Some("pdf"),
        "image/jpeg" | "image/jpg" => Some("jpg"),
        "image/png" => Some("png"),
        "image/webp" => Some("webp"),
        "image/gif" => Some("gif"),
        "image/heic" => Some("heic"),
        "image/heif" => Some("heif"),
        "image/bmp" => Some("bmp"),
        "image/svg+xml" => Some("svg"),
        "video/mp4" => Some("mp4"),
        "video/webm" => Some("webm"),
        "video/quicktime" => Some("mov"),
        "video/x-matroska" => Some("mkv"),
        "audio/mpeg" | "audio/mp3" => Some("mp3"),
        "audio/wav" | "audio/x-wav" => Some("wav"),
        "audio/ogg" => Some("ogg"),
        "audio/mp4" | "audio/x-m4a" | "audio/aac" => Some("m4a"),
        "audio/flac" => Some("flac"),
        "text/plain" => Some("txt"),
        "text/csv" => Some("csv"),
        "text/html" => Some("html"),
        "application/json" => Some("json"),
        "application/zip" => Some("zip"),
        "application/x-rar-compressed" | "application/vnd.rar" => Some("rar"),
        "application/x-7z-compressed" => Some("7z"),
        "application/vnd.android.package-archive" => Some("apk"),
        "application/msword" => Some("doc"),
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" => Some("docx"),
        "application/vnd.ms-excel" => Some("xls"),
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" => Some("xlsx"),
        "application/vnd.ms-powerpoint" => Some("ppt"),
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" => Some("pptx"),
        _ => None,
    }
}

fn ensure_filename_with_ext(raw_name: &str, content_type: Option<&str>) -> String {
    let trimmed = raw_name.trim().trim_matches('"');
    let base_name = if trimmed.is_empty() {
        format!("file_{}", now_ms())
    } else {
        trimmed.to_string()
    };
    let lower = base_name.to_ascii_lowercase();
    let has_real_ext = Path::new(&base_name)
        .extension()
        .and_then(|e| e.to_str())
        .map(|e| !e.is_empty() && !e.eq_ignore_ascii_case("bin"))
        .unwrap_or(false);
    if has_real_ext {
        return base_name;
    }
    if let Some(ct_ext) = content_type.and_then(ext_from_content_type) {
        if lower.ends_with(".bin") && base_name.len() > 4 {
            let stem = &base_name[..base_name.len() - 4];
            return format!("{stem}.{ct_ext}");
        }
        if !lower.contains('.') {
            return format!("{base_name}.{ct_ext}");
        }
    }
    base_name
}

fn split_peer_url_and_key(raw: &str) -> (String, String) {
    let mut s = raw.trim().to_string();
    if s.is_empty() {
        return (String::new(), String::new());
    }
    if !(s.starts_with("http://") || s.starts_with("https://")) {
        s = format!("http://{s}");
    }
    let mut key = String::new();
    let base = if let Some(qidx) = s.find('?') {
        let query = &s[qidx + 1..];
        for pair in query.split('&') {
            if let Some((k, v)) = pair.split_once('=') {
                if k == "key" || k == "token" {
                    key = percent_decode_str(v).decode_utf8_lossy().trim().to_string();
                }
            }
        }
        s[..qidx].trim_end_matches('/').to_string()
    } else {
        s.trim_end_matches('/').to_string()
    };
    let lower = base.to_ascii_lowercase();
    let final_url = if lower.starts_with("http://") {
        let after = &base[7..];
        let host_part = after.split('/').next().unwrap_or("");
        if !host_part.contains(':') && !host_part.is_empty() {
            format!("http://{host_part}:4747")
        } else {
            base
        }
    } else {
        base
    };
    (final_url, key)
}

fn resume_part_name(rel: &str, size: u64) -> String {
    let mut hash: u64 = 0xcbf29ce484222325;
    for b in rel.as_bytes() {
        hash ^= *b as u64;
        hash = hash.wrapping_mul(0x100000001b3);
    }
    format!("res_{hash:016x}_{size}.part")
}

fn extract_otp(text: &str) -> Option<String> {
    let lower = text.to_ascii_lowercase();
    let has_kw = lower.contains("otp")
        || lower.contains("code")
        || lower.contains("pin")
        || lower.contains("verify")
        || lower.contains("verification")
        || lower.contains("passcode")
        || lower.contains("one-time")
        || lower.contains("one time")
        || lower.contains("security")
        || lower.contains("2fa")
        || lower.contains("mfa")
        || lower.contains("auth")
        || lower.contains("login")
        || lower.contains("sign in")
        || lower.contains("sign-in")
        || lower.contains("is your")
        || lower.contains("secret")
        || lower.contains("token")
        || lower.contains("valid for")
        || lower.contains("bkash")
        || lower.contains("nagad")
        || lower.contains("rocket")
        || text.contains("ওটিপি")
        || text.contains("কোড");
    if !has_kw {
        return None;
    }
    // Check hyphenated/spaced 6-digit OTPs first (e.g. 123-456 or 123 456)
    let chars: Vec<char> = text.chars().collect();
    for i in 0..chars.len().saturating_sub(6) {
        let sep = chars[i + 3];
        if (sep == '-' || sep == ' ')
            && chars[i].is_ascii_digit()
            && chars[i + 1].is_ascii_digit()
            && chars[i + 2].is_ascii_digit()
            && chars[i + 4].is_ascii_digit()
            && chars[i + 5].is_ascii_digit()
            && chars[i + 6].is_ascii_digit()
        {
            let before_ok = i == 0 || !chars[i - 1].is_ascii_digit();
            let after_ok = i + 7 >= chars.len() || !chars[i + 7].is_ascii_digit();
            if before_ok && after_ok {
                return Some(format!(
                    "{}{}{}{}{}{}",
                    chars[i], chars[i + 1], chars[i + 2], chars[i + 4], chars[i + 5], chars[i + 6]
                ));
            }
        }
    }
    let mut digits = String::new();
    let mut candidates: Vec<String> = Vec::new();
    for ch in text.chars() {
        if ch.is_ascii_digit() {
            digits.push(ch);
        } else if !digits.is_empty() {
            if (4..=8).contains(&digits.len()) {
                candidates.push(digits.clone());
            }
            digits.clear();
        }
    }
    if (4..=8).contains(&digits.len()) {
        candidates.push(digits);
    }
    let first = candidates.first().cloned();
    candidates.into_iter().find(|c| c.len() == 6).or(first)
}

fn cleanup_old_chat_media(st: &mut AppState) -> usize {
    let days = st.config.chat_media_retention_days;
    if days == 0 {
        return 0;
    }
    let cutoff_ms = now_ms().saturating_sub(days as u64 * 86_400_000);
    let pinned_files: std::collections::HashSet<String> = st
        .clipboard
        .iter()
        .filter(|c| c.pinned && !c.media_url.is_empty())
        .filter_map(|c| c.media_url.rsplit('/').next().map(|s| s.to_string()))
        .collect();
    let media_dir = win::app_data_dir().join("chat_media");
    let mut removed = 0usize;
    if let Ok(rd) = std::fs::read_dir(&media_dir) {
        for entry in rd.flatten() {
            let p = entry.path();
            if p.is_file() {
                let fname = entry.file_name().to_string_lossy().to_string();
                if pinned_files.contains(&fname) {
                    continue;
                }
                let mtime = entry
                    .metadata()
                    .ok()
                    .and_then(|m| m.modified().ok())
                    .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                    .map(|d| d.as_millis() as u64)
                    .unwrap_or(u64::MAX);
                if mtime < cutoff_ms && std::fs::remove_file(&p).is_ok() {
                    removed += 1;
                }
            }
        }
    }
    let before = st.clipboard.len();
    st.clipboard.retain(|c| c.kind == "text" || c.ts >= cutoff_ms || c.pinned);
    if st.clipboard.len() != before {
        st.config.chat_history = st.clipboard.clone();
        st.save_config();
        prune_pending_clips(&st.clipboard);
        let pending_ids = pending_clip_ids_snapshot();
        let items = annotate_clipboard_items(&st.clipboard, &pending_ids);
        st.emit_sse("clipboard_updated", serde_json::json!({ "items": items }));
    }
    removed
}

fn decode_html_entities(s: &str) -> String {
    s.replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&nbsp;", " ")
}

fn extract_html_tag(html: &str, open_prefix: &str, close_tag: &str) -> Option<String> {
    let lower = html.to_ascii_lowercase();
    let start = lower.find(open_prefix)?;
    let gt = lower[start..].find('>')? + start + 1;
    let end = lower[gt..].find(close_tag)? + gt;
    let raw = html[gt..end].trim();
    if raw.is_empty() { None } else { Some(raw.chars().take(160).collect()) }
}

fn extract_meta_content(html: &str, key: &str) -> Option<String> {
    let lower = html.to_ascii_lowercase();
    let needle = key.to_ascii_lowercase();
    let mut pos = 0usize;
    while let Some(idx) = lower[pos..].find("<meta") {
        let abs = pos + idx;
        let end = lower[abs..].find('>')? + abs;
        let tag = &html[abs..=end];
        let tag_l = &lower[abs..=end];
        if tag_l.contains(&format!("property=\"{needle}\""))
            || tag_l.contains(&format!("property='{needle}'"))
            || tag_l.contains(&format!("name=\"{needle}\""))
            || tag_l.contains(&format!("name='{needle}'"))
        {
            if let Some(cidx) = tag_l.find("content=") {
                let rest = &tag[cidx + 8..];
                let mut chars = rest.chars();
                let quote = chars.next()?;
                if quote == '"' || quote == '\'' {
                    let inner: String = chars.take_while(|&c| c != quote).take(220).collect();
                    let trimmed = inner.trim().to_string();
                    if !trimmed.is_empty() {
                        return Some(trimmed);
                    }
                }
            }
        }
        pos = end + 1;
    }
    None
}
