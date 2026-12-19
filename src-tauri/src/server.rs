use crate::e2e;
use crate::security::{
    analyze_text_links, constant_time_eq, is_private_lan_ip, sanitize_filename,
    unique_destination_path,
};
use crate::state::{
    DownloadTracker, GlideState, PeerDevice, PeerStatus, ProgressEvent, TextClip,
    TransferDirection, TransferRecord, Tracker, UploadSession,
};
use axum::{
    body::{Body, Bytes},
    extract::{
        ws::{Message, WebSocket, WebSocketUpgrade},
        ConnectInfo, DefaultBodyLimit, Path, Query, State,
    },
    http::{header, HeaderMap, HeaderValue, StatusCode},
    middleware::{self, Next},
    response::{Html, IntoResponse, Response},
    routing::{get, post},
    Router,
};
use chrono::Utc;
use futures_util::{SinkExt, StreamExt};
use serde::Deserialize;
use sha2::{Digest, Sha256};
use std::net::SocketAddr;
use std::sync::{Arc, OnceLock};
use tokio::io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt};
use tokio::net::TcpListener;

const MOBILE_UI_HTML: &str = include_str!("mobile_ui.html");
const P2P_MOBILE_UI_HTML: &str = include_str!("p2p_mobile.html");
const NACL_JS: &str = include_str!("nacl-fast.min.js");

/// Server download chunk size: 1 MB on Wi-Fi LAN, 256 KB on Mobile tunnel (no 4G/Cloudflare timeouts).
const CHUNK_LAN: u64 = 1024 * 1024;
const CHUNK_MOBILE: u64 = 256 * 1024;
const MAX_PENDING_UPLOADS: usize = 64;

static PAGE: OnceLock<String> = OnceLock::new();
static P2P_PAGE: OnceLock<String> = OnceLock::new();

#[derive(Deserialize)]
struct AuthQuery {
    t: Option<String>,
}

#[derive(Deserialize)]
struct InitReq {
    name: String,
    size: u64,
}

#[derive(Deserialize)]
struct TextReq {
    text: String,
}

#[derive(Deserialize)]
struct PinReq {
    pin: String,
}

/// Extract the real client IP, country code, and whether the connection came through
/// the Cloudflare Universal tunnel (only trusting CF headers when arriving via loopback
/// while Universal Mode is active).
fn extract_client_identity(
    addr: SocketAddr,
    headers: &HeaderMap,
    universal_mode: bool,
) -> (String, String, bool) {
    if universal_mode && addr.ip().is_loopback() {
        let forwarded_ip = headers
            .get("cf-connecting-ip")
            .or_else(|| headers.get("x-forwarded-for"))
            .and_then(|v| v.to_str().ok())
            .and_then(|s| s.split(',').next())
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| "remote-mobile".to_string());

        let country = headers
            .get("cf-ipcountry")
            .and_then(|v| v.to_str().ok())
            .map(|s| s.trim().to_uppercase())
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| "MOBILE".to_string());
        return (forwarded_ip, country, true);
    }
    (addr.ip().to_string(), "LAN".to_string(), false)
}

fn detect_platform(user_agent: &str) -> (String, String) {
    let ua = user_agent.to_lowercase();
    if ua.contains("iphone") {
        ("iPhone".to_string(), "iOS".to_string())
    } else if ua.contains("ipad") {
        ("iPad".to_string(), "iPadOS".to_string())
    } else if ua.contains("android") {
        ("Android Phone".to_string(), "Android".to_string())
    } else if ua.contains("macintosh") || ua.contains("mac os") {
        ("Mac Browser".to_string(), "macOS".to_string())
    } else if ua.contains("windows") {
        ("Windows PC".to_string(), "Windows".to_string())
    } else if ua.contains("linux") {
        ("Linux Device".to_string(), "Linux".to_string())
    } else {
        ("Wi-Fi Device".to_string(), "Web".to_string())
    }
}

fn bin(data: Vec<u8>) -> Response {
    (
        [(header::CONTENT_TYPE, "application/octet-stream")],
        data,
    )
        .into_response()
}

async fn security_headers(req: axum::http::Request<Body>, next: Next) -> Response {
    let mut res = next.run(req).await;
    let h = res.headers_mut();
    h.insert(header::X_CONTENT_TYPE_OPTIONS, HeaderValue::from_static("nosniff"));
    h.insert(header::X_FRAME_OPTIONS, HeaderValue::from_static("DENY"));
    h.insert(header::REFERRER_POLICY, HeaderValue::from_static("no-referrer"));
    h.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store, max-age=0"));
    h.insert(
        header::CONTENT_SECURITY_POLICY,
        HeaderValue::from_static(
            "default-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; \
             img-src 'self' data: blob:; connect-src 'self' ws: wss:; frame-ancestors 'none'; \
             base-uri 'none'; form-action 'none'",
        ),
    );
    res
}

async fn verify_token_and_network(
    state: &Arc<GlideState>,
    addr: SocketAddr,
    headers: &HeaderMap,
    token: Option<&str>,
) -> Result<(String, String, bool), (StatusCode, &'static str)> {
    if !*state.sharing_enabled.read().await {
        return Err((StatusCode::SERVICE_UNAVAILABLE, "Sharing is paused on PC"));
    }
    let universal_mode = *state.universal_mode.read().await;
    if !universal_mode && !is_private_lan_ip(addr.ip()) {
        return Err((StatusCode::FORBIDDEN, "Local network access only"));
    }

    let (client_ip, country, via_tunnel) = extract_client_identity(addr, headers, universal_mode);

    if state.banned_ips.read().await.contains(&client_ip) {
        return Err((StatusCode::FORBIDDEN, "This device has been blocked by the host"));
    }

    let rate_ip: std::net::IpAddr = client_ip.parse().unwrap_or(addr.ip());
    {
        let mut limiter = state.rate_limiter.lock().unwrap_or_else(|e| e.into_inner());
        if limiter.is_blocked(rate_ip) {
            return Err((StatusCode::TOO_MANY_REQUESTS, "Too many failed attempts"));
        }
    }
    let expected = state.session_token.read().await.clone();
    let provided = token.unwrap_or("");
    if !constant_time_eq(provided, &expected) {
        let mut limiter = state.rate_limiter.lock().unwrap_or_else(|e| e.into_inner());
        limiter.record_failure(rate_ip);
        return Err((StatusCode::UNAUTHORIZED, "Invalid or expired Glide token"));
    }
    state
        .rate_limiter
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clear_ip(rate_ip);
    Ok((client_ip, country, via_tunnel))
}

async fn ensure_peer_registered(
    state: &Arc<GlideState>,
    client_ip: String,
    country: String,
    via_tunnel: bool,
    headers: &HeaderMap,
) -> Result<PeerDevice, Response> {
    let ua = headers
        .get(header::USER_AGENT)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    let (name, platform) = detect_platform(ua);

    let require_approval = *state.require_approval.read().await;
    let require_pin = *state.require_pin.read().await;
    let session_locked = *state.session_locked.read().await;
    let mut is_new = false;

    let peer = {
        let mut peers = state.peers.write().await;
        if let Some(existing) = peers.get(&client_ip) {
            existing.clone()
        } else {
            if session_locked || peers.values().any(|peer| peer.status == PeerStatus::Approved) {
                return Err((
                    StatusCode::FORBIDDEN,
                    "This session is locked or already has an approved phone",
                )
                    .into_response());
            }
            is_new = true;
            let device = PeerDevice {
                id: client_ip.clone(),
                ip: client_ip.clone(),
                country,
                via_tunnel,
                name,
                platform,
                pin_verified: !require_pin,
                online: true,
                status: if require_approval {
                    PeerStatus::Pending
                } else {
                    PeerStatus::Approved
                },
                connected_at: Utc::now().to_rfc3339(),
            };
            peers.insert(client_ip.clone(), device.clone());
            device
        }
    };

    if is_new {
        let all: Vec<PeerDevice> = state.peers.read().await.values().cloned().collect();
        state.emit_desktop("glide:peers-updated", all).await;
    }
    Ok(peer)
}

async fn authorize(
    state: &Arc<GlideState>,
    addr: SocketAddr,
    headers: &HeaderMap,
    token: Option<&str>,
    need_approved: bool,
) -> Result<PeerDevice, Response> {
    let (client_ip, country, via_tunnel) = verify_token_and_network(state, addr, headers, token)
        .await
        .map_err(|(c, m)| (c, m).into_response())?;
    let peer = ensure_peer_registered(state, client_ip, country, via_tunnel, headers).await?;
    if need_approved {
        if !peer.pin_verified {
            return Err((StatusCode::FORBIDDEN, "6-digit pairing PIN required").into_response());
        }
        if peer.status != PeerStatus::Approved {
            return Err((StatusCode::FORBIDDEN, "Device not approved on PC yet").into_response());
        }
    }
    Ok(peer)
}

async fn session_key(state: &Arc<GlideState>) -> [u8; 32] {
    *state.e2e_key.read().await
}

// ---------------------------------------------------------------- handlers

async fn p2p_index_handler() -> Response {
    let page = P2P_PAGE.get_or_init(|| P2P_MOBILE_UI_HTML.replace("/*__NACL__*/", NACL_JS));
    Html(page.clone()).into_response()
}

async fn index_handler(
    State(state): State<Arc<GlideState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    Query(query): Query<AuthQuery>,
) -> Response {
    if let Err(r) = authorize(&state, addr, &headers, query.t.as_deref(), false).await {
        return r;
    }
    let page = PAGE.get_or_init(|| MOBILE_UI_HTML.replace("/*__NACL__*/", NACL_JS));
    Html(page.clone()).into_response()
}

async fn status_handler(
    State(state): State<Arc<GlideState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    Query(query): Query<AuthQuery>,
) -> Response {
    let peer = match authorize(&state, addr, &headers, query.t.as_deref(), false).await {
        Ok(p) => p,
        Err(r) => return r,
    };
    let status = if peer.status == PeerStatus::Denied {
        "denied"
    } else if !peer.pin_verified {
        "pin_required"
    } else if peer.status == PeerStatus::Approved {
        "approved"
    } else {
        "pending"
    };

    let body = if status == "approved" {
        let files: Vec<serde_json::Value> = state
            .outgoing_files
            .read()
            .await
            .values()
            .map(|f| {
                serde_json::json!({
                    "id": f.id, "filename": f.filename, "size": f.size,
                    "sha256": f.sha256, "added_at": f.added_at
                })
            })
            .collect();
        let clips = state.text_clips.read().await.clone();
        serde_json::json!({
            "status": status, "peer_name": peer.name,
            "outgoing_files": files, "text_clips": clips
        })
    } else {
        serde_json::json!({
            "status": status, "peer_name": peer.name,
            "outgoing_files": [], "text_clips": []
        })
    };

    let key = session_key(&state).await;
    bin(e2e::seal(&key, body.to_string().as_bytes()))
}

#[allow(clippy::too_many_arguments)]
async fn emit_progress(
    state: &Arc<GlideState>,
    id: &str,
    filename: &str,
    direction: TransferDirection,
    transferred: u64,
    total: u64,
    speed: f64,
    done: bool,
    failed: bool,
    peer_name: &str,
) {
    state
        .emit_desktop(
            "glide:progress",
            ProgressEvent {
                id: id.to_string(),
                filename: filename.to_string(),
                direction,
                transferred,
                total,
                speed_bps: speed,
                done,
                failed,
                peer_name: peer_name.to_string(),
            },
        )
        .await;
}

async fn abort_upload(
    state: &Arc<GlideState>,
    id: &str,
    peer_ip: std::net::IpAddr,
) -> Result<(), Response> {
    let removed = {
        let mut uploads = state.uploads.lock().await;
        if let Some(s) = uploads.get(id) {
            if s.peer_ip != peer_ip {
                return Err((StatusCode::FORBIDDEN, "Not your upload").into_response());
            }
        }
        uploads.remove(id)
    };
    if let Some(s) = removed {
        let UploadSession {
            file,
            part_path,
            transfer_id,
            safe_name,
            size,
            received,
            peer_name,
            ..
        } = s;
        drop(file);
        let _ = tokio::fs::remove_file(&part_path).await;
        emit_progress(
            state,
            &transfer_id,
            &safe_name,
            TransferDirection::Incoming,
            received,
            size,
            0.0,
            true,
            true,
            &peer_name,
        )
        .await;
    }
    Ok(())
}

async fn upload_init(
    State(state): State<Arc<GlideState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    Query(query): Query<AuthQuery>,
    body: Bytes,
) -> Response {
    let peer = match authorize(&state, addr, &headers, query.t.as_deref(), true).await {
        Ok(p) => p,
        Err(r) => return r,
    };
    let key = session_key(&state).await;
    let Some(pt) = e2e::open(&key, &body) else {
        return (StatusCode::BAD_REQUEST, "Decryption failed — rescan the QR code").into_response();
    };
    let Ok(req) = serde_json::from_slice::<InitReq>(&pt) else {
        return (StatusCode::BAD_REQUEST, "Bad request").into_response();
    };

    let safe_name = sanitize_filename(&req.name);
    let id = uuid::Uuid::new_v4().to_string();
    let _ = tokio::fs::create_dir_all(&state.temp_dir).await;
    let part_path = state.temp_dir.join(format!("{}.glide-part", id));

    let file = match tokio::fs::File::create(&part_path).await {
        Ok(f) => f,
        Err(_) => {
            return (StatusCode::INTERNAL_SERVER_ERROR, "Cannot create destination file")
                .into_response()
        }
    };

    {
        let mut uploads = state.uploads.lock().await;
        if uploads.len() >= MAX_PENDING_UPLOADS {
            drop(uploads);
            let _ = tokio::fs::remove_file(&part_path).await;
            return (StatusCode::TOO_MANY_REQUESTS, "Too many active uploads").into_response();
        }
        uploads.insert(
            id.clone(),
            UploadSession {
                transfer_id: id.clone(),
                file,
                part_path,
                safe_name: safe_name.clone(),
                size: req.size,
                received: 0,
                next_index: 0,
                hasher: Sha256::new(),
                peer_ip: addr.ip(),
                peer_name: peer.name.clone(),
                tracker: Tracker::new(),
            },
        );
    }

    emit_progress(
        &state, &id, &safe_name, TransferDirection::Incoming, 0, req.size, 0.0, false, false,
        &peer.name,
    )
    .await;

    bin(e2e::seal(&key, serde_json::json!({ "id": id }).to_string().as_bytes()))
}

async fn upload_abort(
    State(state): State<Arc<GlideState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    Query(query): Query<AuthQuery>,
    Path(id): Path<String>,
) -> Response {
    if let Err(r) = authorize(&state, addr, &headers, query.t.as_deref(), true).await {
        return r;
    }
    if let Err(r) = abort_upload(&state, &id, addr.ip()).await {
        return r;
    }
    StatusCode::OK.into_response()
}

async fn upload_chunk(
    State(state): State<Arc<GlideState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    Query(query): Query<AuthQuery>,
    Path(id): Path<String>,
    body: Bytes,
) -> Response {
    if let Err(r) = authorize(&state, addr, &headers, query.t.as_deref(), true).await {
        return r;
    }
    {
        let uploads = state.uploads.lock().await;
        let Some(s) = uploads.get(&id) else {
            return (StatusCode::NOT_FOUND, "Unknown upload").into_response();
        };
        if s.peer_ip != addr.ip() {
            return (StatusCode::FORBIDDEN, "Not your upload").into_response();
        }
    }
    let key = session_key(&state).await;
    let Some(pt) = e2e::open(&key, &body) else {
        let _ = abort_upload(&state, &id, addr.ip()).await;
        return (StatusCode::BAD_REQUEST, "Decryption failed").into_response();
    };
    if pt.len() < 5 {
        let _ = abort_upload(&state, &id, addr.ip()).await;
        return (StatusCode::BAD_REQUEST, "Malformed chunk").into_response();
    }
    let index = u32::from_be_bytes([pt[0], pt[1], pt[2], pt[3]]);
    let is_last = pt[4] == 1;
    let data = &pt[5..];

    enum Outcome {
        Continue,
        Finished,
        Fail(StatusCode, &'static str),
    }

    let (outcome, snapshot) = {
        let mut uploads = state.uploads.lock().await;
        let Some(s) = uploads.get_mut(&id) else {
            return (StatusCode::NOT_FOUND, "Unknown upload").into_response();
        };
        if s.peer_ip != addr.ip() {
            return (StatusCode::FORBIDDEN, "Not your upload").into_response();
        }

        let outcome = if index + 1 == s.next_index && !is_last {
            // Idempotent retry: mobile data dropped the HTTP 200 ACK for this exact chunk
            Outcome::Continue
        } else if index != s.next_index {
            Outcome::Fail(StatusCode::CONFLICT, "Chunk out of order")
        } else if s.received + data.len() as u64 > s.size {
            Outcome::Fail(StatusCode::BAD_REQUEST, "More data than declared")
        } else if s.file.write_all(data).await.is_err() {
            Outcome::Fail(StatusCode::INTERNAL_SERVER_ERROR, "Write failed")
        } else {
            s.hasher.update(data);
            s.received += data.len() as u64;
            s.next_index += 1;
            if is_last {
                if s.received != s.size {
                    Outcome::Fail(StatusCode::BAD_REQUEST, "Size mismatch — file truncated")
                } else {
                    Outcome::Finished
                }
            } else {
                Outcome::Continue
            }
        };
        let speed = s.tracker.update(s.received);
        (
            outcome,
            (
                s.transfer_id.clone(),
                s.safe_name.clone(),
                s.received,
                s.size,
                speed,
                s.peer_name.clone(),
            ),
        )
    };
    let (tid, fname, received, total, speed, peer_name) = snapshot;

    match outcome {
        Outcome::Fail(code, msg) => {
            let _ = abort_upload(&state, &id, addr.ip()).await;
            (code, msg).into_response()
        }
        Outcome::Continue => {
            emit_progress(
                &state, &tid, &fname, TransferDirection::Incoming, received, total, speed, false,
                false, &peer_name,
            )
            .await;
            StatusCode::OK.into_response()
        }
        Outcome::Finished => {
            let removed = state.uploads.lock().await.remove(&id);
            let Some(sess) = removed else {
                return (StatusCode::NOT_FOUND, "Unknown upload").into_response();
            };
            let UploadSession {
                mut file,
                part_path,
                safe_name,
                hasher,
                peer_name,
                size,
                ..
            } = sess;
            let _ = file.flush().await;
            drop(file);

            let dl_dir = state.download_dir.read().await.clone();
            let target_dir = crate::state::resolve_save_dir(&dl_dir, &safe_name);
            let dest = unique_destination_path(&target_dir, &safe_name);
            if tokio::fs::rename(&part_path, &dest).await.is_err() {
                // Fallback for cross-drive move (e.g., C:\AppData -> D:\Downloads)
                if tokio::fs::copy(&part_path, &dest).await.is_err() {
                    let _ = tokio::fs::remove_file(&part_path).await;
                    return (StatusCode::INTERNAL_SERVER_ERROR, "Could not save file").into_response();
                }
                let _ = tokio::fs::remove_file(&part_path).await;
            }
            let final_name = dest
                .file_name()
                .and_then(|s| s.to_str())
                .unwrap_or(&safe_name)
                .to_string();

            let record = TransferRecord {
                id: tid.clone(),
                filename: final_name.clone(),
                size,
                direction: TransferDirection::Incoming,
                peer_name: peer_name.clone(),
                sha256: hex::encode(hasher.finalize()),
                saved_path: Some(dest.to_string_lossy().to_string()),
                timestamp: Utc::now().to_rfc3339(),
            };
            state.transfers.write().await.insert(0, record.clone());
            state.persist_transfers().await;
            emit_progress(
                &state, &tid, &final_name, TransferDirection::Incoming, size, size, speed, true,
                false, &peer_name,
            )
            .await;
            state.emit_desktop("glide:transfer-complete", record).await;
            StatusCode::OK.into_response()
        }
    }
}

async fn find_outgoing(state: &Arc<GlideState>, id: &str) -> Option<crate::state::OutgoingFile> {
    state.outgoing_files.read().await.get(id).cloned()
}

async fn download_meta(
    State(state): State<Arc<GlideState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    Query(query): Query<AuthQuery>,
    Path(id): Path<String>,
) -> Response {
    let peer = match authorize(&state, addr, &headers, query.t.as_deref(), true).await {
        Ok(p) => p,
        Err(r) => return r,
    };
    let Some(entry) = find_outgoing(&state, &id).await else {
        return (StatusCode::NOT_FOUND, "File no longer shared").into_response();
    };
    let Ok(meta) = tokio::fs::metadata(&entry.path).await else {
        return (StatusCode::NOT_FOUND, "File unavailable on PC").into_response();
    };
    let size = meta.len();
    let chunk_size = if peer.via_tunnel { CHUNK_MOBILE } else { CHUNK_LAN };
    let chunks = std::cmp::max(1, size.div_ceil(chunk_size));

    let tid = uuid::Uuid::new_v4().to_string();
    state.downloads.lock().await.insert(
        format!("{}:{}", addr.ip(), id),
        DownloadTracker {
            transfer_id: tid.clone(),
            sent: 0,
            tracker: Tracker::new(),
        },
    );
    emit_progress(
        &state, &tid, &entry.filename, TransferDirection::Outgoing, 0, size, 0.0, false, false,
        &peer.name,
    )
    .await;

    let key = session_key(&state).await;
    let body = serde_json::json!({
        "filename": sanitize_filename(&entry.filename),
        "size": size,
        "chunks": chunks,
        "chunk_size": chunk_size,
    });
    bin(e2e::seal(&key, body.to_string().as_bytes()))
}

async fn download_chunk(
    State(state): State<Arc<GlideState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    Query(query): Query<AuthQuery>,
    Path((id, index)): Path<(String, u32)>,
) -> Response {
    let peer = match authorize(&state, addr, &headers, query.t.as_deref(), true).await {
        Ok(p) => p,
        Err(r) => return r,
    };
    let Some(entry) = find_outgoing(&state, &id).await else {
        return (StatusCode::NOT_FOUND, "File no longer shared").into_response();
    };
    let Ok(mut file) = tokio::fs::File::open(&entry.path).await else {
        return (StatusCode::NOT_FOUND, "File unavailable on PC").into_response();
    };
    let Ok(meta) = file.metadata().await else {
        return (StatusCode::INTERNAL_SERVER_ERROR, "Cannot read file").into_response();
    };
    let size = meta.len();
    let chunk_size = if peer.via_tunnel { CHUNK_MOBILE } else { CHUNK_LAN };
    let chunks = std::cmp::max(1, size.div_ceil(chunk_size));
    if (index as u64) >= chunks {
        return (StatusCode::BAD_REQUEST, "Chunk out of range").into_response();
    }

    let offset = index as u64 * chunk_size;
    if file.seek(std::io::SeekFrom::Start(offset)).await.is_err() {
        return (StatusCode::INTERNAL_SERVER_ERROR, "Seek failed").into_response();
    }
    let want = std::cmp::min(chunk_size, size.saturating_sub(offset)) as usize;
    let mut data = vec![0u8; want];
    if file.read_exact(&mut data).await.is_err() {
        return (StatusCode::INTERNAL_SERVER_ERROR, "Read failed").into_response();
    }

    let is_last = (index as u64) + 1 == chunks;
    let mut pt = Vec::with_capacity(5 + data.len());
    pt.extend_from_slice(&index.to_be_bytes());
    pt.push(if is_last { 1 } else { 0 });
    pt.extend_from_slice(&data);

    let key = session_key(&state).await;
    let sealed = e2e::seal(&key, &pt);

    // Progress + completion bookkeeping
    let dk = format!("{}:{}", addr.ip(), id);
    let (tid, sent, speed) = {
        let mut dls = state.downloads.lock().await;
        let entry_dl = dls.entry(dk.clone()).or_insert_with(|| DownloadTracker {
            transfer_id: uuid::Uuid::new_v4().to_string(),
            sent: 0,
            tracker: Tracker::new(),
        });
        entry_dl.sent = std::cmp::max(entry_dl.sent, offset + data.len() as u64);
        let sp = entry_dl.tracker.update(entry_dl.sent);
        (entry_dl.transfer_id.clone(), entry_dl.sent, sp)
    };

    emit_progress(
        &state, &tid, &entry.filename, TransferDirection::Outgoing, sent, size, speed, is_last,
        false, &peer.name,
    )
    .await;

    if is_last {
        state.downloads.lock().await.remove(&dk);
        let record = TransferRecord {
            id: tid,
            filename: entry.filename.clone(),
            size,
            direction: TransferDirection::Outgoing,
            peer_name: peer.name.clone(),
            sha256: entry.sha256.clone(),
            saved_path: Some(entry.path.clone()),
            timestamp: Utc::now().to_rfc3339(),
        };
        state.transfers.write().await.insert(0, record.clone());
        state.persist_transfers().await;
        state.emit_desktop("glide:transfer-complete", record).await;
    }

    bin(sealed)
}

async fn text_handler(
    State(state): State<Arc<GlideState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    Query(query): Query<AuthQuery>,
    body: Bytes,
) -> Response {
    let peer = match authorize(&state, addr, &headers, query.t.as_deref(), true).await {
        Ok(p) => p,
        Err(r) => return r,
    };
    let key = session_key(&state).await;
    let Some(pt) = e2e::open(&key, &body) else {
        return (StatusCode::BAD_REQUEST, "Decryption failed").into_response();
    };
    let Ok(req) = serde_json::from_slice::<TextReq>(&pt) else {
        return (StatusCode::BAD_REQUEST, "Bad request").into_response();
    };
    let trimmed = req.text.trim();
    if trimmed.is_empty() || trimmed.len() > 20_000 {
        return (StatusCode::BAD_REQUEST, "Text empty or exceeds 20KB limit").into_response();
    }

    let (link_risk, link_reason) = analyze_text_links(trimmed);
    let clip = TextClip {
        id: uuid::Uuid::new_v4().to_string(),
        text: trimmed.to_string(),
        sender: peer.name,
        timestamp: Utc::now().to_rfc3339(),
        link_risk,
        link_reason,
    };
    state.text_clips.write().await.insert(0, clip.clone());
    state.emit_desktop("glide:text-received", clip).await;
    state.broadcast_ws("text_updated");
    StatusCode::OK.into_response()
}

async fn verify_pin_handler(
    State(state): State<Arc<GlideState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    Query(query): Query<AuthQuery>,
    body: Bytes,
) -> Response {
    let peer = match authorize(&state, addr, &headers, query.t.as_deref(), false).await {
        Ok(p) => p,
        Err(r) => return r,
    };
    let key = session_key(&state).await;
    let Some(pt) = e2e::open(&key, &body) else {
        return (StatusCode::BAD_REQUEST, "Decryption failed").into_response();
    };
    let Ok(req) = serde_json::from_slice::<PinReq>(&pt) else {
        return (StatusCode::BAD_REQUEST, "Bad request").into_response();
    };
    let expected = state.pairing_pin.read().await.clone();
    if !constant_time_eq(req.pin.trim(), &expected) {
        let rate_ip: std::net::IpAddr = peer.ip.parse().unwrap_or(addr.ip());
        state
            .rate_limiter
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .record_failure(rate_ip);
        return (StatusCode::UNAUTHORIZED, "Incorrect 6-digit PIN").into_response();
    }
    {
        let mut peers = state.peers.write().await;
        if let Some(p) = peers.get_mut(&peer.id) {
            p.pin_verified = true;
        }
    }
    let all: Vec<PeerDevice> = state.peers.read().await.values().cloned().collect();
    state.emit_desktop("glide:peers-updated", all).await;
    StatusCode::OK.into_response()
}

async fn ws_handler(
    ws: WebSocketUpgrade,
    State(state): State<Arc<GlideState>>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    Query(query): Query<AuthQuery>,
) -> Response {
    let (client_ip, _country, _via_tunnel) =
        match verify_token_and_network(&state, addr, &headers, query.t.as_deref()).await {
            Ok(v) => v,
            Err((code, msg)) => return (code, msg).into_response(),
        };
    ws.on_upgrade(move |socket| handle_ws(socket, state, client_ip))
}

async fn handle_ws(socket: WebSocket, state: Arc<GlideState>, peer_id: String) {
    // Mark peer online when WebSocket connects
    {
        let mut peers = state.peers.write().await;
        if let Some(p) = peers.get_mut(&peer_id) {
            p.online = true;
        }
    }
    let all: Vec<PeerDevice> = state.peers.read().await.values().cloned().collect();
    state.emit_desktop("glide:peers-updated", all).await;

    let (mut sender, mut receiver) = socket.split();
    let mut rx = state.ws_tx.subscribe();

    let send_state = state.clone();
    let send_peer = peer_id.clone();
    let send_task = tokio::spawn(async move {
        while let Ok(msg) = rx.recv().await {
            let text_updated = serde_json::from_str::<serde_json::Value>(&msg)
                .is_ok_and(|event| event["type"] == "text_updated");
            if text_updated {
                let approved = send_state.peers.read().await.get(&send_peer)
                    .filter(|peer| peer.status == PeerStatus::Approved && peer.pin_verified)
                    .map(|peer| peer.name.clone());
                if let Some(peer_name) = approved {
                    let clips = send_state.text_clips.read().await.clone();
                    let payload = serde_json::json!({ "text_clips": clips, "peer_name": peer_name });
                    let key = session_key(&send_state).await;
                    let frame = e2e::seal(&key, payload.to_string().as_bytes());
                    if sender.send(Message::Binary(frame.into())).await.is_err() {
                        break;
                    }
                    continue;
                }
            }
            if sender.send(Message::Text(msg.into())).await.is_err() {
                break;
            }
        }
    });

    while let Some(Ok(_)) = receiver.next().await {}
    send_task.abort();

    // Mark offline immediately, then wait 45s grace period so opening the Android
    // file picker / gallery (which briefly backgrounds the browser tab) never kills
    // the session. If the phone hasn't reconnected after 45s, rotate the session key.
    let mut was_approved_name: Option<String> = None;
    {
        let mut peers = state.peers.write().await;
        if let Some(p) = peers.get_mut(&peer_id) {
            p.online = false;
            if p.status == PeerStatus::Approved {
                was_approved_name = Some(p.name.clone());
            }
        }
    }
    let all: Vec<PeerDevice> = state.peers.read().await.values().cloned().collect();
    state.emit_desktop("glide:peers-updated", all).await;

    if let Some(name) = was_approved_name {
        let state_clone = state.clone();
        let pid = peer_id.clone();
        tokio::spawn(async move {
            tokio::time::sleep(std::time::Duration::from_secs(45)).await;
            let still_offline = {
                let peers = state_clone.peers.read().await;
                peers
                    .get(&pid)
                    .map(|p| !p.online && p.status == PeerStatus::Approved)
                    .unwrap_or(false)
            };
            if still_offline {
                state_clone.emit_desktop("glide:peer-disconnected", name).await;
                state_clone.rotate_session().await;
            }
        });
    }
}

fn install_tls_provider() {
    if rustls::crypto::CryptoProvider::get_default().is_none() {
        // Keep the Windows build's existing ring provider until the backend migration.
        #[allow(deprecated)]
        let _ = rustls::crypto::ring::default_provider().install_default();
    }
}

pub async fn start_local_server(state: Arc<GlideState>) {
    let app = Router::new()
        .route("/", get(index_handler))
        .route("/p2p", get(p2p_index_handler))
        .route("/api/status", get(status_handler))
        .route("/api/verify-pin", post(verify_pin_handler))
        .route("/api/upload/init", post(upload_init))
        .route("/api/upload/chunk/{id}", post(upload_chunk))
        .route("/api/upload/abort/{id}", post(upload_abort))
        .route("/api/download/{id}/meta", get(download_meta))
        .route("/api/download/{id}/chunk/{index}", get(download_chunk))
        .route("/api/text", post(text_handler))
        .route("/ws", get(ws_handler))
        // Every body is an encrypted chunk (2 MB plaintext + header) — cap at 4 MB.
        .layer(DefaultBodyLimit::max(4 * 1024 * 1024))
        .layer(middleware::from_fn(security_headers))
        .with_state(state.clone());

    let preferred_port = *state.port.read().await;
    let listener = match std::net::TcpListener::bind(("0.0.0.0", preferred_port)) {
        Ok(l) => l,
        Err(_) => std::net::TcpListener::bind(("0.0.0.0", 0))
            .expect("Failed to bind local Glide server"),
    };
    let _ = listener.set_nonblocking(true);

    if let Ok(local_addr) = listener.local_addr() {
        *state.port.write().await = local_addr.port();
    }

    // Loopback-only HTTP listener exclusively for the SSH Mobile tunnel (never exposed on LAN/WAN)
    if let Ok(loopback_listener) = TcpListener::bind(("127.0.0.1", 0)).await {
        if let Ok(lb_addr) = loopback_listener.local_addr() {
            *state.tunnel_local_port.write().await = lb_addr.port();
        }
        let tunnel_svc = app.clone().into_make_service_with_connect_info::<SocketAddr>();
        tokio::spawn(async move {
            let _ = axum::serve(loopback_listener, tunnel_svc).await;
        });
    }

    let make_svc = app.into_make_service_with_connect_info::<SocketAddr>();

    // HTTPS (self-signed) when a certificate is available, plain HTTP otherwise.
    if let Some((cert, key)) = state.tls_pem.clone() {
        install_tls_provider();
        match axum_server::tls_rustls::RustlsConfig::from_pem(cert, key).await {
            Ok(cfg) => {
                match axum_server::from_tcp_rustls(listener, cfg) {
                    Ok(server) => {
                        if let Err(e) = server.serve(make_svc).await {
                            eprintln!("Glide: HTTPS server stopped: {e}");
                        }
                    }
                    Err(e) => eprintln!("Glide: HTTPS listener setup failed: {e}"),
                }
                return;
            }
            Err(e) => {
                eprintln!("Glide: TLS setup failed: {e}");
                return;
            }
        }
    }
    if let Ok(l) = TcpListener::from_std(listener) {
        let _ = axum::serve(l, make_svc).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::state::OutgoingFile;
    use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};

    #[tokio::test]
    async fn https_accepts_a_prebound_loopback_listener() {
        let listener = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
        listener.set_nonblocking(true).unwrap();
        install_tls_provider();
        let provider = rustls::crypto::CryptoProvider::get_default()
            .expect("the server must register its TLS provider");
        let config = rustls::ServerConfig::builder_with_provider(Arc::clone(provider))
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_no_client_auth()
            .with_cert_resolver(std::sync::Arc::new(
                rustls::server::ResolvesServerCertUsingSni::new(),
            ));
        let tls = axum_server::tls_rustls::RustlsConfig::from_config(config.into());
        assert!(axum_server::from_tcp_rustls(listener, tls).is_ok());
    }

    /// Boots the real server and drives it with a tweetnacl client (same crypto as the phone).
    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn full_e2e_protocol_with_real_nacl_client() {
        let tmp = std::env::temp_dir().join(format!("glide-test-{}", uuid::Uuid::new_v4()));
        let recv = tmp.join("recv");
        std::fs::create_dir_all(&recv).unwrap();

        let mut st = GlideState::with_dir(tmp.join("data"));
        assert!(st.tls_pem.is_some(), "self-signed certificate must be generated");
        *st.download_dir.get_mut() = recv.clone();
        *st.port.get_mut() = 0;
        *st.require_approval.get_mut() = false;
        *st.require_pin.get_mut() = false;

        // a 1.2 MB file that the "PC" shares with the phone
        let send_path = tmp.join("send.bin");
        let send_data: Vec<u8> = (0..1_200_000usize).map(|i| ((i * 31) % 256) as u8).collect();
        std::fs::write(&send_path, &send_data).unwrap();
        let send_sha = hex::encode(Sha256::digest(&send_data));
        st.outgoing_files.get_mut().insert(
            "f1".to_string(),
            OutgoingFile {
                id: "f1".into(),
                filename: "send.bin".into(),
                size: send_data.len() as u64,
                path: send_path.to_string_lossy().to_string(),
                sha256: send_sha.clone(),
                added_at: String::new(),
            },
        );

        let state = Arc::new(st);
        tokio::spawn(start_local_server(state.clone()));
        let mut port = 0u16;
        for _ in 0..100 {
            port = *state.port.read().await;
            if port != 0 {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(50)).await;
        }
        assert_ne!(port, 0, "server did not start");

        let token = state.session_token.read().await.clone();
        let key_b64 = URL_SAFE_NO_PAD.encode(*state.e2e_key.read().await);
        let script = concat!(env!("CARGO_MANIFEST_DIR"), "/tests/e2e_client.mjs");

        let out = tokio::task::spawn_blocking(move || {
            std::process::Command::new("node")
                .env("GLIDE_SCHEME", "https")
                .env("NODE_TLS_REJECT_UNAUTHORIZED", "0")
                .arg(script)
                .arg(port.to_string())
                .arg(token)
                .arg(key_b64)
                .arg(send_sha)
                .arg(send_data.len().to_string())
                .output()
                .expect("node must be installed")
        })
        .await
        .unwrap();
        println!("{}", String::from_utf8_lossy(&out.stdout));
        eprintln!("{}", String::from_utf8_lossy(&out.stderr));
        assert!(out.status.success(), "protocol client reported a failure");

        // Server-side verification of what landed on disk (auto-sorted into Other/)
        let other_dir = recv.join("Other");
        let files: Vec<_> = std::fs::read_dir(&other_dir)
            .unwrap()
            .map(|e| e.unwrap().path())
            .collect();
        assert!(
            !files.iter().any(|p| p.extension().map(|e| e == "glide-part").unwrap_or(false)),
            "no partial files may remain: {:?}",
            files
        );
        assert_eq!(files.len(), 1, "only the one valid upload must be saved: {:?}", files);
        assert_eq!(files[0].file_name().unwrap(), "upload.bin", "path traversal must be stripped");
        let got = std::fs::read(&files[0]).unwrap();
        let want: Vec<u8> = (0..1_300_000usize).map(|i| ((i * 7 + 3) % 256) as u8).collect();
        assert_eq!(got, want, "uploaded file must be byte-identical");

        let transfers = state.transfers.read().await;
        assert!(transfers.iter().any(|t| t.direction == TransferDirection::Incoming));
        assert!(transfers.iter().any(|t| t.direction == TransferDirection::Outgoing));
        drop(transfers);

        // History must be persisted to disk and reload after a restart
        let reloaded = GlideState::with_dir(tmp.join("data"));
        let saved = reloaded.transfers.read().await;
        assert_eq!(saved.len(), 2, "history.json must hold both transfers");
        drop(saved);

        let _ = std::fs::remove_dir_all(&tmp);
    }
}
