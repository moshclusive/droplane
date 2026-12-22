use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use tokio::sync::broadcast;
use walkdir::WalkDir;

use crate::win;

static ID_SEQ: AtomicU64 = AtomicU64::new(1);

pub fn next_id(prefix: &str) -> String {
    let ts = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0);
    let seq = ID_SEQ.fetch_add(1, Ordering::Relaxed);
    format!("{prefix}-{ts:x}-{seq:x}")
}

pub fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct SavedDevice {
    pub id: String,
    pub name: String,
    pub device_type: String, // "mobile" | "laptop" | "pc"
    pub paired: bool,
    pub last_seen: u64,
    pub last_ip: String,
    pub phone_port: u16,
    pub paused: bool,
    pub camera_sync: bool,
}

impl Default for SavedDevice {
    fn default() -> Self {
        Self {
            id: String::new(),
            name: "My Phone".to_string(),
            device_type: "mobile".to_string(),
            paired: true,
            last_seen: 0,
            last_ip: String::new(),
            phone_port: 0,
            paused: false,
            camera_sync: false,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct PendingDevice {
    pub id: String,
    pub name: String,
    pub device_type: String,
    pub ip: String,
    pub phone_port: u16,
    pub requested_at: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct PhoneLocation {
    pub device_id: String,
    pub device_name: String,
    pub lat: f64,
    pub lon: f64,
    pub accuracy: f64,
    pub gps_enabled: bool,
    pub ts: u64,
}

fn default_zero_u32() -> u32 {
    0
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct FolderRule {
    pub ext: String,
    pub folder: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct SmsMessage {
    pub id: String,
    pub address: String,
    pub contact_name: String,
    pub body: String,
    pub ts: u64,
    pub msg_type: u8, // 1 = received, 2 = sent
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct PeerDevice {
    pub id: String,
    pub name: String,
    pub url: String,
    pub access_key: String,
    pub last_used: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct AppConfig {
    pub pc_id: String,
    pub device_name: String,
    pub port: u16,
    pub save_dir: String,
    pub recent_folders: Vec<String>,
    pub auto_accept: bool,
    pub skip_duplicates: bool,
    pub sound_enabled: bool,
    pub minimize_to_tray: bool,
    pub show_tray_icon: bool,
    pub receive_paused: bool,
    pub auto_sort_files: bool,
    pub auto_unzip: bool,
    pub auto_open_links: bool,
    pub allow_remote_power: bool,
    pub per_device_sendto: bool,
    pub sendto_mode: String, // "device_only" | "droplane_only" | "both" | "off"
    pub use_droplane_subfolder: bool,
    pub auto_camera_sync: bool,
    pub otp_auto_chat: bool,
    pub chat_media_retention_days: u32,
    pub folder_rules: Vec<FolderRule>,
    pub mirror_sync_enabled: bool,
    pub mirror_sync_dir: String,
    pub remote_url: String,
    pub remote_key: String,
    pub peer_devices: Vec<PeerDevice>,
    pub synced_photos: Vec<String>,
    #[serde(default = "default_zero_u32")]
    pub config_version: u32,
    pub theme: String, // "light" | "dark"
    pub pin: String,
    pub saved_devices: Vec<SavedDevice>,
    pub chat_history: Vec<ClipboardItem>,
}

impl Default for AppConfig {
    fn default() -> Self {
        let dl = dirs::download_dir()
            .unwrap_or_else(|| {
                std::env::current_exe()
                    .ok()
                    .and_then(|p| p.parent().map(|d| d.to_path_buf()))
                    .unwrap_or_else(|| PathBuf::from("."))
            })
            .join("DropLane");
        let dl_str = dl.to_string_lossy().to_string();
        Self {
            pc_id: next_id("pc"),
            device_name: win::pc_hostname(),
            port: 4747,
            save_dir: dl_str.clone(),
            recent_folders: vec![dl_str],
            auto_accept: true,
            skip_duplicates: true,
            sound_enabled: false,
            minimize_to_tray: true,
            show_tray_icon: false,
            receive_paused: false,
            auto_sort_files: true,
            auto_unzip: true,
            auto_open_links: false,
            allow_remote_power: true,
            per_device_sendto: true,
            sendto_mode: "device_only".to_string(),
            use_droplane_subfolder: true,
            auto_camera_sync: false,
            otp_auto_chat: true,
            chat_media_retention_days: 7,
            folder_rules: vec![
                FolderRule { ext: "pdf".to_string(), folder: "Documents".to_string() },
                FolderRule { ext: "apk".to_string(), folder: "Apps".to_string() },
                FolderRule { ext: "mp4".to_string(), folder: "Videos".to_string() },
            ],
            mirror_sync_enabled: false,
            mirror_sync_dir: String::new(),
            remote_url: String::new(),
            remote_key: String::new(),
            peer_devices: Vec::new(),
            synced_photos: Vec::new(),
            config_version: 47,
            theme: "light".to_string(),
            pin: String::new(),
            saved_devices: Vec::new(),
            chat_history: Vec::new(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SendItem {
    pub id: String,
    pub path: String,
    pub name: String,
    pub size: u64,
    pub is_dir: bool,
    pub file_count: usize,
    pub ext: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct OnlineDevice {
    pub id: String,
    pub name: String,
    pub device_type: String,
    pub ip: String,
    pub phone_port: u16,
    pub connected_at: u64,
    pub active_streams: usize,
}

#[derive(Debug, Clone, Serialize)]
pub struct DeviceView {
    pub id: String,
    pub name: String,
    pub device_type: String,
    pub paired: bool,
    pub online: bool,
    pub ip: String,
    pub phone_port: u16,
    pub paused: bool,
    pub camera_sync: bool,
    pub last_seen: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct TransferRecord {
    pub id: String,
    pub direction: String, // "receive" | "send"
    pub name: String,
    pub size: u64,
    pub received_bytes: u64,
    pub speed_bps: u64,
    pub status: String, // "active" | "done" | "error"
    pub peer_name: String,
    pub saved_path: Option<String>,
    pub ts: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct OfferItem {
    pub id: String,
    pub name: String,
    pub size: u64,
    pub is_dir: bool,
    pub file_count: usize,
    pub ext: String,
    #[serde(skip_serializing)]
    pub disk_path: PathBuf,
}

#[derive(Debug, Clone, Serialize)]
pub struct SendOffer {
    pub id: String,
    pub target_device_id: Option<String>, // None = all connected devices
    pub target_name: String,
    pub sender_name: String,
    pub total_size: u64,
    pub items: Vec<OfferItem>,
    pub created_at: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct ClipboardItem {
    pub id: String,
    pub text: String,
    pub sender_name: String,
    pub sender_type: String,
    pub ts: u64,
    pub kind: String,       // "text" | "image" | "audio" | "video" | "file"
    pub media_url: String,
    pub media_name: String,
    pub pinned: bool,
    pub read: bool,
    pub read_ts: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct PhoneNotification {
    pub id: String,
    pub app: String,
    pub title: String,
    pub text: String,
    pub ts: u64,
    pub otp: Option<String>,
    pub kind: String,
}

#[derive(Debug, Clone)]
pub struct ShareLink {
    pub token: String,
    pub disk_path: PathBuf,
    pub name: String,
    pub size: u64,
    pub remaining_downloads: Option<usize>,
    pub expires_at: u64,
}

#[derive(Debug, Clone, Serialize, Default)]
pub struct SessionStats {
    pub files_transferred: u64,
    pub bytes_transferred: u64,
    pub peak_speed_bps: u64,
}

#[allow(dead_code)]
pub struct UploadSession {
    pub upload_id: String,
    pub transfer_id: String,
    pub filename: String,
    pub relative_path: String,
    pub size: u64,
    pub chunk_size: u64,
    pub total_chunks: usize,
    pub received_chunks: HashSet<usize>,
    pub bytes_written: u64,
    pub part_path: PathBuf,
    pub dest_dir: PathBuf,
    pub sender_name: String,
    pub started_at: std::time::Instant,
}

pub struct AppState {
    pub config: AppConfig,
    pub config_path: PathBuf,
    pub selection: Vec<SendItem>,
    pub online_devices: HashMap<String, OnlineDevice>,
    pub transfers: Vec<TransferRecord>,
    pub offers: Vec<SendOffer>,
    pub uploads: HashMap<String, UploadSession>,
    pub clipboard: Vec<ClipboardItem>,
    pub phone_notifications: Vec<PhoneNotification>,
    pub sms_messages: Vec<SmsMessage>,
    pub shutdown_at_ms: Option<u64>,
    pub phone_battery_level: Option<u8>,
    pub phone_battery_charging: bool,
    pub phone_battery_alerted_low: bool,
    pub phone_battery_alerted_full: bool,
    pub synced_photos: Vec<String>,
    pub pending_devices: HashMap<String, PendingDevice>,
    pub rejected_device_ids: HashSet<String>,
    pub last_phone_location: Option<PhoneLocation>,
    pub share_links: HashMap<String, ShareLink>,
    pub pull_cancels: HashMap<String, Arc<std::sync::atomic::AtomicBool>>,
    pub stats: SessionStats,
    pub auth_tokens: HashSet<String>,
    pub sse_tx: broadcast::Sender<String>,
    pub active_tab_hint: Option<String>,
}

pub type SharedState = Arc<Mutex<AppState>>;

fn resolve_portable_config_path() -> PathBuf {
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            let local_cfg = dir.join("droplane.json");
            if local_cfg.is_file() {
                return local_cfg;
            }
            // Probe writability so portable USB/Desktop folders keep config right beside DropLane.exe
            let probe = dir.join(".droplane_write_test");
            if std::fs::write(&probe, b"").is_ok() {
                let _ = std::fs::remove_file(&probe);
                return local_cfg;
            }
        }
    }
    win::app_data_dir().join("droplane.json")
}

pub fn load_config() -> (AppConfig, PathBuf) {
    let path = resolve_portable_config_path();
    if let Ok(raw) = std::fs::read_to_string(&path) {
        if let Ok(mut cfg) = serde_json::from_str::<AppConfig>(&raw) {
            if cfg.pc_id.is_empty() {
                cfg.pc_id = next_id("pc");
            }
            if cfg.device_name.is_empty() {
                cfg.device_name = win::pc_hostname();
            }
            if cfg.port == 0 {
                cfg.port = 4747;
            }
            if cfg.save_dir.is_empty() {
                cfg.save_dir = AppConfig::default().save_dir;
            }
            if cfg.config_version < 45 {
                cfg.auto_sort_files = true;
                cfg.auto_unzip = true;
                cfg.allow_remote_power = true;
                cfg.show_tray_icon = false;
                cfg.minimize_to_tray = true;
                cfg.sound_enabled = false;
                if cfg.sendto_mode.is_empty() {
                    cfg.sendto_mode = "device_only".to_string();
                }
                cfg.config_version = 45;
                let _ = save_config_to(&cfg, &path);
                crate::win::set_autostart_enabled(false);
            }
            if cfg.config_version < 47 {
                if cfg.config_version < 46 {
                    cfg.chat_media_retention_days = 7;
                }
                cfg.pin.clear();
                cfg.config_version = 47;
                let _ = save_config_to(&cfg, &path);
            }
            cfg.pin.clear();
            cfg.sound_enabled = false;
            return (cfg, path);
        }
    }
    let cfg = AppConfig::default();
    let _ = save_config_to(&cfg, &path);
    crate::win::set_autostart_enabled(false);
    (cfg, path)
}

pub fn save_config_to(cfg: &AppConfig, path: &Path) -> std::io::Result<()> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)?;
    }
    let json = serde_json::to_string_pretty(cfg).unwrap_or_else(|_| "{}".to_string());
    let tmp = path.with_extension("json.tmp");
    std::fs::write(&tmp, json)?;
    let _ = std::fs::rename(&tmp, path);
    Ok(())
}

impl AppState {
    pub fn new(config: AppConfig, config_path: PathBuf) -> Self {
        let (sse_tx, _) = broadcast::channel(128);
        let initial_chat = config.chat_history.clone();
        let initial_photos = config.synced_photos.clone();
        Self {
            config,
            config_path,
            selection: Vec::new(),
            online_devices: HashMap::new(),
            transfers: Vec::new(),
            offers: Vec::new(),
            uploads: HashMap::new(),
            clipboard: initial_chat,
            phone_notifications: Vec::new(),
            sms_messages: Vec::new(),
            shutdown_at_ms: None,
            phone_battery_level: None,
            phone_battery_charging: false,
            phone_battery_alerted_low: false,
            phone_battery_alerted_full: false,
            synced_photos: initial_photos,
            pending_devices: HashMap::new(),
            rejected_device_ids: HashSet::new(),
            last_phone_location: None,
            share_links: HashMap::new(),
            pull_cancels: HashMap::new(),
            stats: SessionStats::default(),
            auth_tokens: HashSet::new(),
            sse_tx,
            active_tab_hint: None,
        }
    }

    pub fn remember_folder(&mut self, dir: &str) {
        let trimmed = dir.trim().to_string();
        if trimmed.is_empty() {
            return;
        }
        self.config
            .recent_folders
            .retain(|p| !p.eq_ignore_ascii_case(&trimmed));
        self.config.recent_folders.insert(0, trimmed);
        if self.config.recent_folders.len() > 6 {
            self.config.recent_folders.truncate(6);
        }
    }

    pub fn record_stat(&mut self, bytes: u64, speed_bps: u64) {
        self.stats.files_transferred += 1;
        self.stats.bytes_transferred += bytes;
        if speed_bps > self.stats.peak_speed_bps {
            self.stats.peak_speed_bps = speed_bps;
        }
    }

    pub fn save_config(&self) {
        let _ = save_config_to(&self.config, &self.config_path);
    }

    pub fn emit_sse(&self, event: &str, data: serde_json::Value) {
        let payload = serde_json::json!({ "event": event, "data": data }).to_string();
        let _ = self.sse_tx.send(payload);
    }

    pub fn device_views(&self) -> Vec<DeviceView> {
        let mut map: HashMap<String, DeviceView> = HashMap::new();
        for d in &self.config.saved_devices {
            map.insert(
                d.id.clone(),
                DeviceView {
                    id: d.id.clone(),
                    name: d.name.clone(),
                    device_type: d.device_type.clone(),
                    paired: d.paired,
                    online: false,
                    ip: d.last_ip.clone(),
                    phone_port: d.phone_port,
                    paused: d.paused,
                    camera_sync: d.camera_sync,
                    last_seen: d.last_seen,
                },
            );
        }
        for o in self.online_devices.values() {
            let entry = map.entry(o.id.clone()).or_insert_with(|| DeviceView {
                id: o.id.clone(),
                name: o.name.clone(),
                device_type: o.device_type.clone(),
                paired: true,
                online: true,
                ip: o.ip.clone(),
                phone_port: o.phone_port,
                paused: false,
                camera_sync: false,
                last_seen: o.connected_at,
            });
            entry.name = o.name.clone();
            entry.device_type = o.device_type.clone();
            entry.online = true;
            entry.ip = o.ip.clone();
            if o.phone_port > 0 {
                entry.phone_port = o.phone_port;
            }
            entry.last_seen = now_ms();
        }
        let mut list: Vec<DeviceView> = map.into_values().collect();
        list.sort_by(|a, b| {
            b.online
                .cmp(&a.online)
                .then(b.paired.cmp(&a.paired))
                .then(b.last_seen.cmp(&a.last_seen))
        });
        list
    }

    pub fn is_device_approved(&self, id: &str) -> bool {
        self.config.saved_devices.iter().any(|d| d.id == id && d.paired)
    }

    pub fn request_device_approval(&mut self, id: &str, name: &str, dtype: &str, ip: &str, phone_port: u16) -> bool {
        if id.trim().is_empty() {
            return false;
        }
        let clean_name: String = if name.trim().is_empty() {
            "My Phone".to_string()
        } else {
            name.trim().chars().take(36).collect()
        };
        let clean_type = match dtype {
            "pc" | "laptop" | "mobile" => dtype.to_string(),
            _ => "mobile".to_string(),
        };
        let ts = now_ms();
        let is_new = !self.pending_devices.contains_key(id);
        self.pending_devices.insert(
            id.to_string(),
            PendingDevice {
                id: id.to_string(),
                name: clean_name,
                device_type: clean_type,
                ip: ip.to_string(),
                phone_port,
                requested_at: ts,
            },
        );
        is_new
    }

    pub fn approve_pending_device(&mut self, id: &str) -> bool {
        let Some(p) = self.pending_devices.remove(id) else {
            return false;
        };
        self.rejected_device_ids.remove(id);
        let ts = now_ms();
        if let Some(saved) = self.config.saved_devices.iter_mut().find(|d| d.id == id) {
            saved.paired = true;
            saved.last_seen = ts;
            saved.last_ip = p.ip;
            if p.phone_port > 0 {
                saved.phone_port = p.phone_port;
            }
        } else {
            self.config.saved_devices.push(SavedDevice {
                id: p.id,
                name: p.name,
                device_type: p.device_type,
                paired: true,
                last_seen: ts,
                last_ip: p.ip,
                phone_port: p.phone_port,
                paused: false,
                camera_sync: false,
            });
        }
        self.save_config();
        true
    }

    pub fn upsert_connected_device(&mut self, id: &str, name: &str, dtype: &str, ip: &str, phone_port: u16) {
        let clean_name = if name.trim().is_empty() {
            "My Phone".to_string()
        } else {
            name.trim().chars().take(36).collect()
        };
        let clean_type = match dtype {
            "pc" | "laptop" | "mobile" => dtype.to_string(),
            _ => "mobile".to_string(),
        };
        let ts = now_ms();
        let entry = self
            .online_devices
            .entry(id.to_string())
            .or_insert_with(|| OnlineDevice {
                id: id.to_string(),
                name: clean_name.clone(),
                device_type: clean_type.clone(),
                ip: ip.to_string(),
                phone_port,
                connected_at: ts,
                active_streams: 0,
            });
        entry.name = clean_name.clone();
        entry.device_type = clean_type.clone();
        entry.ip = ip.to_string();
        if phone_port > 0 {
            entry.phone_port = phone_port;
        }
        entry.active_streams += 1;

        if let Some(saved) = self.config.saved_devices.iter_mut().find(|d| d.id == id) {
            // Preserve custom user-edited saved name if saved device already has a name
            if saved.name.trim().is_empty() {
                saved.name = clean_name;
            } else {
                entry.name = saved.name.clone();
            }
            saved.device_type = clean_type;
            saved.last_seen = ts;
            saved.last_ip = ip.to_string();
            if phone_port > 0 {
                saved.phone_port = phone_port;
            }
        } else {
            self.config.saved_devices.push(SavedDevice {
                id: id.to_string(),
                name: clean_name,
                device_type: clean_type,
                paired: true,
                last_seen: ts,
                last_ip: ip.to_string(),
                phone_port,
                paused: false,
                camera_sync: false,
            });
        }
        self.save_config();
    }

    pub fn queue_offer_for_device(&mut self, target_device_id: Option<&str>) -> Option<SendOffer> {
        if self.selection.is_empty() {
            return None;
        }
        let target_name = if let Some(tid) = target_device_id {
            self.device_views()
                .into_iter()
                .find(|d| d.id == tid)
                .map(|d| d.name)
                .unwrap_or_else(|| "Device".to_string())
        } else {
            "Connected Phone".to_string()
        };

        let items: Vec<OfferItem> = self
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
            target_device_id: target_device_id.map(|s| s.to_string()),
            target_name: target_name.clone(),
            sender_name: self.config.device_name.clone(),
            total_size,
            items,
            created_at: now_ms(),
        };

        let label = if offer.items.len() == 1 {
            offer.items[0].name.clone()
        } else {
            format!("{} items", offer.items.len())
        };
        self.push_transfer(TransferRecord {
            id: offer.id.clone(),
            direction: "send".to_string(),
            name: label,
            size: total_size,
            received_bytes: total_size,
            speed_bps: 0,
            status: "done".to_string(),
            peer_name: target_name,
            saved_path: None,
            ts: now_ms(),
        });

        self.offers.insert(0, offer.clone());
        if self.offers.len() > 20 {
            self.offers.truncate(20);
        }
        let transfers = self.transfers.clone();
        self.emit_sse("offer_created", serde_json::json!({ "offer": offer }));
        self.emit_sse("transfers_updated", serde_json::json!({ "transfers": transfers }));
        Some(offer)
    }

    pub fn is_receive_blocked(&self, dev_id: Option<&str>, ip: &str, sender_name: Option<&str>) -> Option<&'static str> {
        if self.config.receive_paused {
            return Some("Permission not granted");
        }
        if ip != "127.0.0.1" && ip != "::1" {
            for d in &self.config.saved_devices {
                if !d.paused {
                    continue;
                }
                if let Some(id) = dev_id {
                    if !id.is_empty() && d.id == id {
                        return Some("Permission not granted");
                    }
                }
                if !d.last_ip.is_empty() && d.last_ip == ip {
                    return Some("Permission not granted");
                }
                if let Some(sn) = sender_name {
                    if !sn.is_empty() && d.name.eq_ignore_ascii_case(sn) {
                        return Some("Permission not granted");
                    }
                }
            }
        }
        None
    }

    pub fn disconnect_device_stream(&mut self, id: &str) {
        let mut remove = false;
        if let Some(d) = self.online_devices.get_mut(id) {
            if d.active_streams > 1 {
                d.active_streams -= 1;
            } else {
                remove = true;
            }
        }
        if remove {
            self.online_devices.remove(id);
        }
    }

    pub fn add_paths_to_selection(&mut self, paths: &[String]) -> usize {
        let mut added = 0usize;
        for raw in paths {
            let p = PathBuf::from(raw);
            if !p.exists() {
                continue;
            }
            let norm = p.to_string_lossy().to_string();
            if self
                .selection
                .iter()
                .any(|s| s.path.eq_ignore_ascii_case(&norm))
            {
                continue;
            }
            if let Some(item) = inspect_send_item(&p) {
                self.selection.push(item);
                added += 1;
            }
        }
        added
    }

    pub fn push_transfer(&mut self, rec: TransferRecord) {
        self.transfers.insert(0, rec);
        if self.transfers.len() > 60 {
            self.transfers.truncate(60);
        }
    }

    pub fn update_transfer_progress(&mut self, id: &str, bytes: u64, speed_bps: u64, status: &str, saved_path: Option<String>) {
        if let Some(t) = self.transfers.iter_mut().find(|x| x.id == id) {
            t.received_bytes = bytes;
            t.speed_bps = speed_bps;
            t.status = status.to_string();
            if let Some(sp) = saved_path {
                t.saved_path = Some(sp);
            }
        }
    }
}

pub fn inspect_send_item(path: &Path) -> Option<SendItem> {
    let meta = std::fs::metadata(path).ok()?;
    let name = path
        .file_name()
        .map(|n| n.to_string_lossy().to_string())
        .unwrap_or_else(|| path.to_string_lossy().to_string());

    if meta.is_dir() {
        let mut total_size = 0u64;
        let mut file_count = 0usize;
        for entry in WalkDir::new(path).into_iter().flatten() {
            if entry.file_type().is_file() {
                file_count += 1;
                if let Ok(m) = entry.metadata() {
                    total_size += m.len();
                }
            }
        }
        Some(SendItem {
            id: next_id("sel"),
            path: path.to_string_lossy().to_string(),
            name,
            size: total_size,
            is_dir: true,
            file_count,
            ext: "folder".to_string(),
        })
    } else {
        let ext = path
            .extension()
            .and_then(|e| e.to_str())
            .unwrap_or("")
            .to_lowercase();
        Some(SendItem {
            id: next_id("sel"),
            path: path.to_string_lossy().to_string(),
            name,
            size: meta.len(),
            is_dir: false,
            file_count: 1,
            ext,
        })
    }
}
