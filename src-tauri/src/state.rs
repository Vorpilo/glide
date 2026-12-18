use crate::e2e;
use crate::security::{generate_pin, generate_session_token, RateLimiter};
use crate::tunnel::TunnelHandle;
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use chrono::Utc;
use serde::{Deserialize, Serialize};
use sha2::Sha256;
use std::collections::{HashMap, HashSet};
use std::net::IpAddr;
use std::path::PathBuf;
use std::sync::Mutex;
use std::time::Instant;
use tauri::{AppHandle, Emitter};
use tokio::sync::{broadcast, Mutex as AsyncMutex, RwLock};

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub enum PeerStatus {
    Pending,
    Approved,
    Denied,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PeerDevice {
    pub id: String,
    pub ip: String,
    pub country: String,
    pub via_tunnel: bool,
    pub name: String,
    pub platform: String,
    pub pin_verified: bool,
    pub online: bool,
    pub status: PeerStatus,
    pub connected_at: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub enum TransferDirection {
    Incoming,
    Outgoing,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TransferRecord {
    pub id: String,
    pub filename: String,
    pub size: u64,
    pub direction: TransferDirection,
    pub peer_name: String,
    pub sha256: String,
    pub saved_path: Option<String>,
    pub timestamp: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct OutgoingFile {
    pub id: String,
    pub filename: String,
    pub size: u64,
    pub path: String,
    pub sha256: String,
    pub added_at: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TextClip {
    pub id: String,
    pub text: String,
    pub sender: String,
    pub timestamp: String,
    #[serde(default)]
    pub link_risk: String,
    #[serde(default)]
    pub link_reason: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ServerInfo {
    pub local_ip: String,
    pub port: u16,
    pub url: String,
    pub local_url: String,
    pub universal_url: Option<String>,
    pub universal_mode: bool,
    pub token: String,
    pub pin: String,
    pub safety_code: String,
    pub tls: bool,
    pub tls_fingerprint: String,
    pub sharing_enabled: bool,
    pub require_approval: bool,
    pub require_pin: bool,
    pub session_locked: bool,
    pub single_use_lock: bool,
    pub device_name: String,
    pub download_dir: String,
}

/// Live progress event streamed to the desktop UI.
#[derive(Debug, Clone, Serialize)]
pub struct ProgressEvent {
    pub id: String,
    pub filename: String,
    pub direction: TransferDirection,
    pub transferred: u64,
    pub total: u64,
    pub speed_bps: f64,
    pub done: bool,
    pub failed: bool,
    pub peer_name: String,
}

/// Smoothed transfer-speed tracker.
pub struct Tracker {
    start: Instant,
    last_t: Instant,
    last_bytes: u64,
    speed: f64,
}

impl Tracker {
    pub fn new() -> Self {
        let now = Instant::now();
        Self {
            start: now,
            last_t: now,
            last_bytes: 0,
            speed: 0.0,
        }
    }

    pub fn update(&mut self, bytes: u64) -> f64 {
        let now = Instant::now();
        let dt = now.duration_since(self.last_t).as_secs_f64();
        if dt >= 0.25 {
            let inst = bytes.saturating_sub(self.last_bytes) as f64 / dt;
            self.speed = if self.speed == 0.0 {
                inst
            } else {
                0.6 * self.speed + 0.4 * inst
            };
            self.last_t = now;
            self.last_bytes = bytes;
        } else if self.speed == 0.0 {
            let el = now.duration_since(self.start).as_secs_f64();
            if el > 0.01 {
                self.speed = bytes as f64 / el;
            }
        }
        self.speed
    }
}

pub struct UploadSession {
    pub transfer_id: String,
    pub file: tokio::fs::File,
    pub part_path: PathBuf,
    pub safe_name: String,
    pub size: u64,
    pub received: u64,
    pub next_index: u32,
    pub hasher: Sha256,
    pub peer_ip: IpAddr,
    pub peer_name: String,
    pub tracker: Tracker,
}

pub struct DownloadTracker {
    pub transfer_id: String,
    pub sent: u64,
    pub tracker: Tracker,
}

pub struct GlideState {
    pub local_ip: RwLock<String>,
    pub port: RwLock<u16>,
    pub tunnel_local_port: RwLock<u16>,
    pub session_token: RwLock<String>,
    pub pairing_pin: RwLock<String>,
    pub e2e_key: RwLock<[u8; 32]>,
    pub sharing_enabled: RwLock<bool>,
    pub require_approval: RwLock<bool>,
    pub require_pin: RwLock<bool>,
    pub session_locked: RwLock<bool>,
    pub single_use_lock: RwLock<bool>,
    pub universal_mode: RwLock<bool>,
    pub tunnel: AsyncMutex<Option<TunnelHandle>>,
    pub banned_ips: RwLock<HashSet<String>>,
    pub download_dir: RwLock<PathBuf>,
    pub device_name: RwLock<String>,
    pub temp_dir: PathBuf,
    pub data_dir: PathBuf,
    pub tls_pem: Option<(Vec<u8>, Vec<u8>)>,
    pub tls_fingerprint: String,
    pub peers: RwLock<HashMap<String, PeerDevice>>,
    pub transfers: RwLock<Vec<TransferRecord>>,
    pub outgoing_files: RwLock<HashMap<String, OutgoingFile>>,
    pub text_clips: RwLock<Vec<TextClip>>,
    pub rate_limiter: Mutex<RateLimiter>,
    pub uploads: AsyncMutex<HashMap<String, UploadSession>>,
    pub downloads: AsyncMutex<HashMap<String, DownloadTracker>>,
    pub ws_tx: broadcast::Sender<String>,
    pub app_handle: RwLock<Option<AppHandle>>,
}

#[derive(Debug, Default, Serialize, Deserialize)]
struct SavedSettings {
    download_dir: Option<String>,
    device_name: Option<String>,
}

/// Automatically sort received files into clean subfolders (Photos / Videos / Audio / Documents / Other).
pub fn resolve_save_dir(base: &std::path::Path, filename: &str) -> PathBuf {
    let ext = std::path::Path::new(filename)
        .extension()
        .and_then(|e| e.to_str())
        .unwrap_or("")
        .to_lowercase();
    let sub = match ext.as_str() {
        "jpg" | "jpeg" | "png" | "gif" | "webp" | "heic" | "bmp" | "svg" | "avif" => "Photos",
        "mp4" | "mkv" | "mov" | "avi" | "webm" | "wmv" | "m4v" => "Videos",
        "mp3" | "wav" | "flac" | "aac" | "ogg" | "m4a" | "opus" => "Audio",
        "pdf" | "doc" | "docx" | "xls" | "xlsx" | "ppt" | "pptx" | "txt" | "md" | "csv" => "Documents",
        _ => "Other",
    };
    let dir = base.join(sub);
    let _ = std::fs::create_dir_all(&dir);
    dir
}

fn load_settings(data_dir: &std::path::Path) -> SavedSettings {
    std::fs::read(data_dir.join("settings.json"))
        .ok()
        .and_then(|b| serde_json::from_slice::<SavedSettings>(&b).ok())
        .unwrap_or_default()
}

/// Loads the saved transfer history (most recent first). Missing/corrupt file => empty.
fn load_history(data_dir: &std::path::Path) -> Vec<TransferRecord> {
    std::fs::read(data_dir.join("history.json"))
        .ok()
        .and_then(|b| serde_json::from_slice::<Vec<TransferRecord>>(&b).ok())
        .unwrap_or_default()
}

impl GlideState {
    pub fn new() -> Self {
        let data_dir = dirs::data_local_dir()
            .unwrap_or_else(|| PathBuf::from("."))
            .join("Glide");
        Self::with_dir(data_dir)
    }

    pub fn with_dir(data_dir: PathBuf) -> Self {
        let _ = std::fs::create_dir_all(&data_dir);
        let base_downloads = dirs::download_dir().unwrap_or_else(|| PathBuf::from("."));
        let default_download_dir = base_downloads.join("Glide");
        let saved_settings = load_settings(&data_dir);
        let download_dir = saved_settings
            .download_dir
            .clone()
            .map(PathBuf::from)
            .filter(|p| std::fs::create_dir_all(p).is_ok())
            .unwrap_or(default_download_dir);
        let _ = std::fs::create_dir_all(&download_dir);
        let device_name = saved_settings
            .device_name
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| "Windows PC".to_string());

        // Keep in-progress .glide-part temp files hidden in AppData, never in Downloads\Glide
        let temp_dir = data_dir.join("tmp");
        let _ = std::fs::create_dir_all(&temp_dir);
        if let Ok(entries) = std::fs::read_dir(&temp_dir) {
            for e in entries.flatten() {
                let _ = std::fs::remove_file(e.path());
            }
        }

        let local_ip = local_ip_address::local_ip()
            .map(|ip| ip.to_string())
            .unwrap_or_else(|_| "127.0.0.1".to_string());

        let (ws_tx, _) = broadcast::channel(64);
        let history = load_history(&data_dir);
        let (tls_pem, tls_fingerprint) =
            match crate::tls::load_or_create(&data_dir.join("tls"), &local_ip) {
                Ok((c, k, fp)) => (Some((c, k)), fp),
                Err(e) => {
                    eprintln!("Glide: HTTPS certificate unavailable, falling back to HTTP: {e}");
                    (None, String::new())
                }
            };

        Self {
            local_ip: RwLock::new(local_ip),
            port: RwLock::new(47821),
            tunnel_local_port: RwLock::new(0),
            session_token: RwLock::new(generate_session_token()),
            pairing_pin: RwLock::new(generate_pin()),
            e2e_key: RwLock::new(e2e::generate_key()),
            sharing_enabled: RwLock::new(true),
            require_approval: RwLock::new(true),
            require_pin: RwLock::new(true),
            session_locked: RwLock::new(false),
            single_use_lock: RwLock::new(true),
            universal_mode: RwLock::new(false),
            tunnel: AsyncMutex::new(None),
            banned_ips: RwLock::new(HashSet::new()),
            download_dir: RwLock::new(download_dir),
            device_name: RwLock::new(device_name),
            temp_dir,
            data_dir,
            tls_pem,
            tls_fingerprint,
            peers: RwLock::new(HashMap::new()),
            transfers: RwLock::new(history),
            outgoing_files: RwLock::new(HashMap::new()),
            text_clips: RwLock::new(Vec::new()),
            rate_limiter: Mutex::new(RateLimiter::new()),
            uploads: AsyncMutex::new(HashMap::new()),
            downloads: AsyncMutex::new(HashMap::new()),
            ws_tx,
            app_handle: RwLock::new(None),
        }
    }

    pub async fn get_server_info(&self) -> ServerInfo {
        let local_ip = self.local_ip.read().await.clone();
        let port = *self.port.read().await;
        let token = self.session_token.read().await.clone();
        let pin = self.pairing_pin.read().await.clone();
        let key = *self.e2e_key.read().await;
        let sharing_enabled = *self.sharing_enabled.read().await;
        let require_approval = *self.require_approval.read().await;
        let require_pin = *self.require_pin.read().await;
        let session_locked = *self.session_locked.read().await;
        let single_use_lock = *self.single_use_lock.read().await;
        let universal_mode = *self.universal_mode.read().await;
        let key_b64 = URL_SAFE_NO_PAD.encode(key);

        // The key lives in the URL *fragment* (#k=...): it is never sent over the network.
        let local_url = format!(
            "{}://{}:{}/?t={}#k={}",
            if self.tls_pem.is_some() { "https" } else { "http" },
            local_ip,
            port,
            token,
            key_b64
        );

        let universal_url = {
            let guard = self.tunnel.lock().await;
            guard
                .as_ref()
                .map(|h| format!("{}/?t={}#k={}", h.public_url, token, key_b64))
        };

        let url = if universal_mode {
            universal_url.clone().unwrap_or_else(|| local_url.clone())
        } else {
            local_url.clone()
        };

        ServerInfo {
            local_ip,
            port,
            url,
            local_url,
            universal_url,
            universal_mode,
            token,
            pin,
            safety_code: e2e::safety_code(&key),
            tls: self.tls_pem.is_some(),
            tls_fingerprint: self.tls_fingerprint.clone(),
            sharing_enabled,
            require_approval,
            require_pin,
            session_locked,
            single_use_lock,
            device_name: self.device_name.read().await.clone(),
            download_dir: self.download_dir.read().await.to_string_lossy().to_string(),
        }
    }

    pub async fn persist_settings(&self) {
        let s = SavedSettings {
            download_dir: Some(self.download_dir.read().await.to_string_lossy().to_string()),
            device_name: Some(self.device_name.read().await.clone()),
        };
        if let Ok(json) = serde_json::to_vec_pretty(&s) {
            let _ = tokio::fs::write(self.data_dir.join("settings.json"), json).await;
        }
    }

    /// Saves the history to disk (atomic write) so it survives app restarts.
    pub async fn persist_transfers(&self) {
        let list: Vec<TransferRecord> = self.transfers.read().await.iter().take(2000).cloned().collect();
        if let Ok(json) = serde_json::to_vec_pretty(&list) {
            let tmp = self.data_dir.join("history.json.tmp");
            if tokio::fs::write(&tmp, &json).await.is_ok() {
                let _ = tokio::fs::rename(&tmp, self.data_dir.join("history.json")).await;
            }
        }
    }

    pub async fn emit_desktop<T: Serialize + Clone>(&self, event: &str, payload: T) {
        if let Some(handle) = self.app_handle.read().await.as_ref() {
            let _ = handle.emit(event, payload);
        }
    }

    pub fn broadcast_ws(&self, event_type: &str) {
        let msg = serde_json::json!({
            "type": event_type,
            "ts": Utc::now().to_rfc3339()
        })
        .to_string();
        let _ = self.ws_tx.send(msg);
    }

    pub async fn rotate_session(&self) -> ServerInfo {
        *self.session_token.write().await = generate_session_token();
        *self.pairing_pin.write().await = generate_pin();
        *self.e2e_key.write().await = e2e::generate_key();
        // Revoke all previously connected peers & unlock fresh session
        self.peers.write().await.clear();
        self.banned_ips.write().await.clear();
        *self.session_locked.write().await = false;
        // Abort in-flight uploads and wipe their partial files
        {
            let mut up = self.uploads.lock().await;
            for (_, s) in up.drain() {
                let UploadSession { file, part_path, .. } = s;
                drop(file);
                let _ = tokio::fs::remove_file(&part_path).await;
            }
        }
        self.downloads.lock().await.clear();
        self.broadcast_ws("session_rotated");
        let info = self.get_server_info().await;
        self.emit_desktop("glide:session-updated", info.clone()).await;
        info
    }
}
