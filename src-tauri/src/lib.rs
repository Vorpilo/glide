mod e2e;
mod security;
mod server;
mod state;
mod tls;
mod tunnel;

use chrono::Utc;
use serde::Serialize;
use sha2::{Digest, Sha256};
use state::{
    GlideState, OutgoingFile, PeerDevice, PeerStatus, ServerInfo, TextClip, TransferDirection,
    TransferRecord,
};
use std::collections::HashSet;
use std::path::Path;
use std::sync::Arc;
use tauri::{
    menu::{Menu, MenuItem},
    tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent},
    Manager, State,
};
use tauri::Emitter;
use tokio::io::AsyncReadExt;

#[derive(Serialize)]
struct DeleteResult {
    transfers: Vec<TransferRecord>,
    deleted_files: usize,
    failed_files: usize,
}

#[tauri::command]
async fn get_server_info(state: State<'_, Arc<GlideState>>) -> Result<ServerInfo, String> {
    Ok(state.get_server_info().await)
}

#[tauri::command]
async fn get_initial_snapshot(
    state: State<'_, Arc<GlideState>>,
) -> Result<serde_json::Value, String> {
    let info = state.get_server_info().await;
    let peers: Vec<PeerDevice> = state.peers.read().await.values().cloned().collect();
    let transfers: Vec<TransferRecord> = state.transfers.read().await.clone();
    let outgoing: Vec<OutgoingFile> = state.outgoing_files.read().await.values().cloned().collect();
    let texts: Vec<TextClip> = state.text_clips.read().await.clone();

    Ok(serde_json::json!({
        "info": info,
        "peers": peers,
        "transfers": transfers,
        "outgoing": outgoing,
        "texts": texts,
    }))
}

#[tauri::command]
async fn set_sharing_enabled(
    state: State<'_, Arc<GlideState>>,
    enabled: bool,
) -> Result<ServerInfo, String> {
    *state.sharing_enabled.write().await = enabled;
    state.broadcast_ws("sharing_toggled");
    Ok(state.get_server_info().await)
}

#[tauri::command]
async fn set_require_approval(
    state: State<'_, Arc<GlideState>>,
    require: bool,
) -> Result<ServerInfo, String> {
    *state.require_approval.write().await = require;
    Ok(state.get_server_info().await)
}

#[tauri::command]
async fn set_require_pin(
    state: State<'_, Arc<GlideState>>,
    require: bool,
) -> Result<ServerInfo, String> {
    *state.require_pin.write().await = require;
    Ok(state.get_server_info().await)
}

#[tauri::command]
async fn set_session_locked(
    state: State<'_, Arc<GlideState>>,
    locked: bool,
) -> Result<ServerInfo, String> {
    *state.session_locked.write().await = locked;
    Ok(state.get_server_info().await)
}

#[tauri::command]
async fn set_single_use_lock(
    state: State<'_, Arc<GlideState>>,
    enabled: bool,
) -> Result<ServerInfo, String> {
    *state.single_use_lock.write().await = enabled;
    Ok(state.get_server_info().await)
}

#[tauri::command]
async fn set_universal_mode(
    state: State<'_, Arc<GlideState>>,
    enabled: bool,
) -> Result<ServerInfo, String> {
    if enabled {
        let local_port = *state.tunnel_local_port.read().await;
        if local_port == 0 {
            return Err("Local server still starting — try again in a second".to_string());
        }
        let handle = tunnel::start_quick_tunnel(local_port).await?;
        let prev = state.tunnel.lock().await.replace(handle);
        if let Some(old) = prev {
            old.stop().await;
        }
        *state.universal_mode.write().await = true;
    } else {
        *state.universal_mode.write().await = false;
        let prev = state.tunnel.lock().await.take();
        if let Some(old) = prev {
            old.stop().await;
        }
    }
    let info = state.get_server_info().await;
    state.emit_desktop("glide:session-updated", info.clone()).await;
    Ok(info)
}

#[tauri::command]
async fn rotate_session(state: State<'_, Arc<GlideState>>) -> Result<ServerInfo, String> {
    Ok(state.rotate_session().await)
}

#[tauri::command]
async fn set_peer_status(
    state: State<'_, Arc<GlideState>>,
    peer_id: String,
    approve: bool,
) -> Result<Vec<PeerDevice>, String> {
    let mut denied_ip: Option<String> = None;
    {
        let mut peers = state.peers.write().await;
        if approve && peers.values().any(|peer| peer.id != peer_id && peer.status == PeerStatus::Approved) {
            return Err("Glide already has an approved phone".to_string());
        }
        if let Some(peer) = peers.get_mut(&peer_id) {
            peer.status = if approve {
                PeerStatus::Approved
            } else {
                denied_ip = Some(peer.ip.clone());
                PeerStatus::Denied
            };
        }
    }
    if let Some(ip) = denied_ip {
        state.banned_ips.write().await.insert(ip);
    } else if approve && *state.single_use_lock.read().await {
        *state.session_locked.write().await = true;
        let info = state.get_server_info().await;
        state.emit_desktop("glide:session-updated", info).await;
    }
    state.broadcast_ws("peer_status_changed");
    let all: Vec<PeerDevice> = state.peers.read().await.values().cloned().collect();
    state.emit_desktop("glide:peers-updated", all.clone()).await;
    Ok(all)
}

fn zip_folder_sync(folder: &Path, dest_zip: &Path) -> Result<u64, String> {
    let file = std::fs::File::create(dest_zip).map_err(|e| e.to_string())?;
    let mut zip = zip::ZipWriter::new(file);
    let options = zip::write::SimpleFileOptions::default()
        .compression_method(zip::CompressionMethod::Deflated);

    for entry in walkdir::WalkDir::new(folder).into_iter().filter_map(|e| e.ok()) {
        let path = entry.path();
        let rel = path
            .strip_prefix(folder)
            .map_err(|e| e.to_string())?
            .to_string_lossy()
            .replace('\\', "/");
        if rel.is_empty() {
            continue;
        }
        if path.is_dir() {
            let _ = zip.add_directory(format!("{}/", rel), options);
        } else if path.is_file() && zip.start_file(&rel, options).is_ok() {
            if let Ok(mut f) = std::fs::File::open(path) {
                let _ = std::io::copy(&mut f, &mut zip);
            }
        }
    }
    zip.finish().map_err(|e| e.to_string())?;
    let meta = std::fs::metadata(dest_zip).map_err(|e| e.to_string())?;
    Ok(meta.len())
}

async fn queue_paths_internal(state: &Arc<GlideState>, paths: Vec<String>) -> Vec<OutgoingFile> {
    for raw_path in paths {
        let path = Path::new(&raw_path);
        let (final_path, filename, size) = if path.is_dir() {
            let folder_name = path
                .file_name()
                .and_then(|s| s.to_str())
                .unwrap_or("folder");
            let safe_zip = format!("{}.zip", security::sanitize_filename(folder_name));
            let _ = tokio::fs::create_dir_all(&state.temp_dir).await;
            let dest_zip = state
                .temp_dir
                .join(format!("{}_{}", uuid::Uuid::new_v4(), safe_zip));
            let src = path.to_path_buf();
            let dst = dest_zip.clone();
            let Ok(Ok(sz)) = tokio::task::spawn_blocking(move || zip_folder_sync(&src, &dst)).await
            else {
                continue;
            };
            (dest_zip.to_string_lossy().to_string(), safe_zip, sz)
        } else if path.is_file() {
            let Ok(meta) = tokio::fs::metadata(path).await else {
                continue;
            };
            let fname = path
                .file_name()
                .and_then(|s| s.to_str())
                .unwrap_or("file")
                .to_string();
            (raw_path, fname, meta.len())
        } else {
            continue;
        };

        let sha256 = if size <= 32 * 1024 * 1024 {
            if let Ok(mut f) = tokio::fs::File::open(&final_path).await {
                let mut hasher = Sha256::new();
                let mut buf = vec![0u8; 1 << 20];
                loop {
                    match f.read(&mut buf).await {
                        Ok(0) => break,
                        Ok(n) => hasher.update(&buf[..n]),
                        Err(_) => break,
                    }
                }
                hex::encode(hasher.finalize())
            } else {
                "e2e-stream".to_string()
            }
        } else {
            "e2e-stream".to_string()
        };

        let entry = OutgoingFile {
            id: uuid::Uuid::new_v4().to_string(),
            filename,
            size,
            path: final_path,
            sha256,
            added_at: Utc::now().to_rfc3339(),
        };
        state
            .outgoing_files
            .write()
            .await
            .insert(entry.id.clone(), entry);
    }

    state.broadcast_ws("outgoing_updated");
    let all: Vec<OutgoingFile> = state.outgoing_files.read().await.values().cloned().collect();
    state.emit_desktop("glide:outgoing-updated", all.clone()).await;
    all
}

#[tauri::command]
async fn share_local_files(
    state: State<'_, Arc<GlideState>>,
    paths: Vec<String>,
) -> Result<Vec<OutgoingFile>, String> {
    Ok(queue_paths_internal(&state, paths).await)
}

#[tauri::command]
async fn remove_shared_file(
    state: State<'_, Arc<GlideState>>,
    file_id: String,
) -> Result<Vec<OutgoingFile>, String> {
    let removed = state.outgoing_files.write().await.remove(&file_id);
    if let Some(entry) = removed {
        let p = Path::new(&entry.path);
        let is_temp_zip = p.starts_with(&state.temp_dir)
            && p.extension()
                .and_then(|e| e.to_str())
                .map(|e| e.eq_ignore_ascii_case("zip"))
                .unwrap_or(false);
        if is_temp_zip {
            let _ = tokio::fs::remove_file(p).await;
        }
    }
    state.broadcast_ws("outgoing_updated");
    let all: Vec<OutgoingFile> = state.outgoing_files.read().await.values().cloned().collect();
    Ok(all)
}

/// Remove history entries. When `delete_files` is true, files RECEIVED from phones are
/// also permanently deleted from the Glide folder. Safety rules:
///  * only files that canonically live inside `Downloads\Glide` are ever deleted;
///  * files the PC *sent* (your originals elsewhere on disk) are never touched.
#[tauri::command]
async fn delete_transfers(
    state: State<'_, Arc<GlideState>>,
    ids: Vec<String>,
    delete_files: bool,
) -> Result<DeleteResult, String> {
    let wanted: HashSet<String> = ids.into_iter().collect();
    let dl_dir = state.download_dir.read().await.clone();
    let base = std::fs::canonicalize(&dl_dir).map_err(|e| e.to_string())?;
    let mut deleted = 0usize;
    let mut failed = 0usize;

    let mut transfers = state.transfers.write().await;
    transfers.retain(|t| {
        if !wanted.contains(&t.id) {
            return true;
        }
        if delete_files && t.direction == TransferDirection::Incoming {
            if let Some(p) = &t.saved_path {
                if let Ok(canon) = std::fs::canonicalize(p) {
                    if canon.starts_with(&base) && canon.is_file() {
                        match std::fs::remove_file(&canon) {
                            Ok(_) => deleted += 1,
                            Err(_) => {
                                failed += 1;
                                return true; // keep the entry so the user can retry
                            }
                        }
                    }
                }
            }
        }
        false
    });

    let snapshot = transfers.clone();
    drop(transfers);
    state.persist_transfers().await;

    Ok(DeleteResult {
        transfers: snapshot,
        deleted_files: deleted,
        failed_files: failed,
    })
}

/// Clears the history list only. Files already saved on disk are left untouched.
#[tauri::command]
async fn clear_history(state: State<'_, Arc<GlideState>>) -> Result<Vec<TransferRecord>, String> {
    let mut transfers = state.transfers.write().await;
    transfers.clear();
    let snapshot = transfers.clone();
    drop(transfers);
    state.persist_transfers().await;
    Ok(snapshot)
}

#[tauri::command]
async fn send_text_clip(
    state: State<'_, Arc<GlideState>>,
    text: String,
) -> Result<TextClip, String> {
    let sender = state.device_name.read().await.clone();
    let clip = make_text_clip(&text, sender)?;
    state.text_clips.write().await.insert(0, clip.clone());
    state.broadcast_ws("text_updated");
    Ok(clip)
}

#[tauri::command]
async fn receive_p2p_text_clip(
    state: State<'_, Arc<GlideState>>,
    text: String,
    sender: String,
) -> Result<(), String> {
    let clip = make_text_clip(&text, sender)?;
    state.emit_desktop("glide:text-received", clip).await;
    Ok(())
}

fn make_text_clip(text: &str, sender: String) -> Result<TextClip, String> {
    let trimmed = text.trim();
    if trimmed.is_empty() || trimmed.len() > 20_000 {
        return Err("Text must contain between 1 byte and 20 KB".to_string());
    }
    let (link_risk, link_reason) = security::analyze_text_links(trimmed);
    Ok(TextClip {
        id: uuid::Uuid::new_v4().to_string(),
        text: trimmed.to_string(),
        sender,
        timestamp: Utc::now().to_rfc3339(),
        link_risk,
        link_reason,
    })
}

#[tauri::command]
async fn cancel_transfer(
    state: State<'_, Arc<GlideState>>,
    transfer_id: String,
) -> Result<(), String> {
    let removed = state.uploads.lock().await.remove(&transfer_id);
    if let Some(s) = removed {
        let state::UploadSession { file, part_path, safe_name, size, received, peer_name, .. } = s;
        drop(file);
        let _ = tokio::fs::remove_file(&part_path).await;
        state
            .emit_desktop(
                "glide:progress",
                state::ProgressEvent {
                    id: transfer_id,
                    filename: safe_name,
                    direction: TransferDirection::Incoming,
                    transferred: received,
                    total: size,
                    speed_bps: 0.0,
                    done: true,
                    failed: true,
                    peer_name,
                },
            )
            .await;
    }
    Ok(())
}

#[tauri::command]
async fn p2p_begin_file(
    state: State<'_, Arc<GlideState>>,
    id: String,
    filename: String,
    size: u64,
    peer_name: String,
) -> Result<(), String> {
    if id.is_empty()
        || id.len() > 64
        || !id
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-')
    {
        return Err("Invalid transfer ID".to_string());
    }
    let safe_name = security::sanitize_filename(&filename);
    let _ = tokio::fs::create_dir_all(&state.temp_dir).await;
    let part_path = state.temp_dir.join(format!("p2p_{}.glide-part", id));
    let file = tokio::fs::File::create(&part_path)
        .await
        .map_err(|e| e.to_string())?;
    state.uploads.lock().await.insert(
        id.clone(),
        state::UploadSession {
            transfer_id: id,
            file,
            part_path,
            safe_name,
            size,
            received: 0,
            next_index: 0,
            hasher: Sha256::new(),
            peer_ip: "127.0.0.1".parse().unwrap(),
            peer_name,
            tracker: state::Tracker::new(),
        },
    );
    Ok(())
}

#[tauri::command]
async fn p2p_write_chunk(
    state: State<'_, Arc<GlideState>>,
    id: String,
    data_b64: String,
) -> Result<(), String> {
    use base64::{engine::general_purpose::STANDARD, Engine};
    use tokio::io::AsyncWriteExt;
    let data = STANDARD.decode(&data_b64).map_err(|e| e.to_string())?;
    let snap = {
        let mut uploads = state.uploads.lock().await;
        let Some(s) = uploads.get_mut(&id) else {
            return Err("Unknown P2P transfer".to_string());
        };
        if s.received.saturating_add(data.len() as u64) > s.size {
            return Err("Chunk exceeds declared file size".to_string());
        }
        s.file.write_all(&data).await.map_err(|e| e.to_string())?;
        s.hasher.update(&data);
        s.received += data.len() as u64;
        let sp = s.tracker.update(s.received);
        (s.safe_name.clone(), s.received, s.size, sp, s.peer_name.clone())
    };
    state
        .emit_desktop(
            "glide:progress",
            state::ProgressEvent {
                id,
                filename: snap.0,
                direction: TransferDirection::Incoming,
                transferred: snap.1,
                total: snap.2,
                speed_bps: snap.3,
                done: false,
                failed: false,
                peer_name: snap.4,
            },
        )
        .await;
    Ok(())
}

#[tauri::command]
async fn p2p_finish_file(state: State<'_, Arc<GlideState>>, id: String) -> Result<(), String> {
    use tokio::io::AsyncWriteExt;
    let Some(sess) = state.uploads.lock().await.remove(&id) else {
        return Err("Unknown P2P transfer".to_string());
    };
    let state::UploadSession {
        mut file,
        part_path,
        safe_name,
        hasher,
        peer_name,
        size,
        received,
        ..
    } = sess;
    let _ = file.flush().await;
    drop(file);
    if received != size {
        let _ = tokio::fs::remove_file(&part_path).await;
        return Err(format!(
            "Incomplete P2P transfer: received {} of {} bytes",
            received, size
        ));
    }

    let dl_dir = state.download_dir.read().await.clone();
    let target_dir = state::resolve_save_dir(&dl_dir, &safe_name);
    let dest = security::unique_destination_path(&target_dir, &safe_name);
    if tokio::fs::rename(&part_path, &dest).await.is_err() {
        tokio::fs::copy(&part_path, &dest)
            .await
            .map_err(|e| e.to_string())?;
        let _ = tokio::fs::remove_file(&part_path).await;
    }
    let final_name = dest
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or(&safe_name)
        .to_string();
    let record = TransferRecord {
        id: id.clone(),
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
    state
        .emit_desktop(
            "glide:progress",
            state::ProgressEvent {
                id,
                filename: final_name,
                direction: TransferDirection::Incoming,
                transferred: size,
                total: size,
                speed_bps: 0.0,
                done: true,
                failed: false,
                peer_name,
            },
        )
        .await;
    state.emit_desktop("glide:transfer-complete", record).await;
    Ok(())
}

#[tauri::command]
async fn p2p_read_chunk(
    state: State<'_, Arc<GlideState>>,
    file_id: String,
    offset: u64,
    len: usize,
    peer_name: String,
) -> Result<String, String> {
    use base64::{engine::general_purpose::STANDARD, Engine};
    use tokio::io::AsyncSeekExt;
    let entry = state
        .outgoing_files
        .read()
        .await
        .get(&file_id)
        .cloned()
        .ok_or_else(|| "File no longer shared".to_string())?;
    let mut f = tokio::fs::File::open(&entry.path)
        .await
        .map_err(|e| e.to_string())?;
    f.seek(std::io::SeekFrom::Start(offset))
        .await
        .map_err(|e| e.to_string())?;
    let capped_len = len.min(1024 * 1024);
    let mut buf = vec![0u8; capped_len];
    let n = f.read(&mut buf).await.map_err(|e| e.to_string())?;
    buf.truncate(n);

    let sent = offset + n as u64;
    let done = sent >= entry.size;
    let speed = {
        let mut dls = state.downloads.lock().await;
        let tr = dls.entry(file_id.clone()).or_insert_with(|| state::DownloadTracker {
            transfer_id: uuid::Uuid::new_v4().to_string(),
            sent: 0,
            tracker: state::Tracker::new(),
        });
        tr.sent = sent;
        tr.tracker.update(sent)
    };

    state
        .emit_desktop(
            "glide:progress",
            state::ProgressEvent {
                id: file_id.clone(),
                filename: entry.filename.clone(),
                direction: TransferDirection::Outgoing,
                transferred: sent,
                total: entry.size,
                speed_bps: speed,
                done,
                failed: false,
                peer_name: peer_name.clone(),
            },
        )
        .await;

    if done {
        state.downloads.lock().await.remove(&file_id);
        let record = TransferRecord {
            id: uuid::Uuid::new_v4().to_string(),
            filename: entry.filename,
            size: entry.size,
            direction: TransferDirection::Outgoing,
            peer_name,
            sha256: entry.sha256,
            saved_path: Some(entry.path),
            timestamp: Utc::now().to_rfc3339(),
        };
        state.transfers.write().await.insert(0, record.clone());
        state.persist_transfers().await;
        state.emit_desktop("glide:transfer-complete", record).await;
    }

    Ok(STANDARD.encode(&buf))
}

#[tauri::command]
async fn set_download_dir(
    state: State<'_, Arc<GlideState>>,
    path: String,
) -> Result<ServerInfo, String> {
    let pb = std::path::PathBuf::from(&path);
    std::fs::create_dir_all(&pb).map_err(|e| format!("Cannot use folder: {}", e))?;
    *state.download_dir.write().await = pb;
    state.persist_settings().await;
    let info = state.get_server_info().await;
    state.emit_desktop("glide:session-updated", info.clone()).await;
    Ok(info)
}

fn apply_os_context_menu(active: bool) {
    #[cfg(target_os = "windows")]
    {
        use std::os::windows::process::CommandExt;
        let Ok(exe) = std::env::current_exe() else {
            return;
        };
        let exe_str = exe.to_string_lossy().to_string();
        let keys = [
            r"HKCU\Software\Classes\*\shell\SendWithGlide",
            r"HKCU\Software\Classes\Directory\shell\SendWithGlide",
        ];
        if active {
            for k in keys {
                let _ = std::process::Command::new("reg")
                    .args(["add", k, "/ve", "/d", "Send with Glide", "/f"])
                    .creation_flags(0x0800_0000)
                    .output();
                let _ = std::process::Command::new("reg")
                    .args(["add", k, "/v", "Icon", "/d", &exe_str, "/f"])
                    .creation_flags(0x0800_0000)
                    .output();
                let cmd_key = format!(r"{}\command", k);
                let cmd_val = format!("\"{}\" \"%1\"", exe_str);
                let _ = std::process::Command::new("reg")
                    .args(["add", &cmd_key, "/ve", "/d", &cmd_val, "/f"])
                    .creation_flags(0x0800_0000)
                    .output();
            }
            if let Some(roaming) = dirs::config_dir() {
                let lnk = roaming.join(r"Microsoft\Windows\SendTo\Glide.lnk");
                let ps = format!(
                    "$s=(New-Object -COM WScript.Shell).CreateShortcut('{}');$s.TargetPath='{}';$s.IconLocation='{},0';$s.Save()",
                    lnk.to_string_lossy().replace('\'', "''"),
                    exe_str.replace('\'', "''"),
                    exe_str.replace('\'', "''")
                );
                let _ = std::process::Command::new("powershell")
                    .args(["-NoProfile", "-WindowStyle", "Hidden", "-Command", &ps])
                    .creation_flags(0x0800_0000)
                    .output();
            }
        } else {
            for k in keys {
                let _ = std::process::Command::new("reg")
                    .args(["delete", k, "/f"])
                    .creation_flags(0x0800_0000)
                    .output();
            }
            if let Some(roaming) = dirs::config_dir() {
                let _ = std::fs::remove_file(roaming.join(r"Microsoft\Windows\SendTo\Glide.lnk"));
            }
        }
    }
}

/// Automatically activates or removes `Send to > Glide` based on whether a phone is connected.
#[tauri::command]
async fn sync_context_menu_live(has_connected_phone: bool) -> Result<(), String> {
    let _ = tokio::task::spawn_blocking(move || apply_os_context_menu(has_connected_phone)).await;
    Ok(())
}

#[tauri::command]
async fn set_device_name(
    state: State<'_, Arc<GlideState>>,
    name: String,
) -> Result<ServerInfo, String> {
    let trimmed = name.trim();
    if trimmed.is_empty() || trimmed.len() > 40 {
        return Err("Device name must be 1–40 characters".to_string());
    }
    *state.device_name.write().await = trimmed.to_string();
    state.persist_settings().await;
    Ok(state.get_server_info().await)
}

#[tauri::command]
async fn open_downloads_folder(state: State<'_, Arc<GlideState>>) -> Result<(), String> {
    let dir = state.download_dir.read().await.to_string_lossy().to_string();
    #[cfg(target_os = "windows")]
    {
        std::process::Command::new("explorer")
            .arg(&dir)
            .spawn()
            .map_err(|e| e.to_string())?;
    }
    Ok(())
}

async fn is_allowed_user_path(state: &GlideState, path: &Path) -> bool {
    let Ok(canon) = tokio::fs::canonicalize(path).await else {
        return false;
    };
    let dl_dir = state.download_dir.read().await.clone();
    if let Ok(dl_canon) = tokio::fs::canonicalize(&dl_dir).await {
        if canon.starts_with(&dl_canon) {
            return true;
        }
    }
    let transfers = state.transfers.read().await;
    for t in transfers.iter() {
        if let Some(ref sp) = t.saved_path {
            if let Ok(sp_canon) = tokio::fs::canonicalize(sp).await {
                if sp_canon == canon {
                    return true;
                }
            }
        }
    }
    false
}

#[tauri::command]
async fn open_file(
    app: tauri::AppHandle,
    state: State<'_, Arc<GlideState>>,
    path: String,
) -> Result<(), String> {
    let p = Path::new(&path);
    if !p.exists() {
        return Err("File no longer exists on disk".to_string());
    }
    if !is_allowed_user_path(&state, p).await {
        return Err("Refusing to open path outside Glide downloads".to_string());
    }
    use tauri_plugin_opener::OpenerExt;
    app.opener()
        .open_path(&path, None::<&str>)
        .map_err(|e| e.to_string())?;
    Ok(())
}

#[tauri::command]
async fn reveal_in_folder(
    state: State<'_, Arc<GlideState>>,
    path: String,
) -> Result<(), String> {
    let p = Path::new(&path);
    if !p.exists() {
        return Err("File no longer exists on disk".to_string());
    }
    if !is_allowed_user_path(&state, p).await {
        return Err("Refusing to reveal path outside Glide downloads".to_string());
    }
    #[cfg(target_os = "windows")]
    {
        std::process::Command::new("explorer")
            .arg(format!("/select,{}", path))
            .spawn()
            .map_err(|e| e.to_string())?;
    }
    Ok(())
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let glide_state = Arc::new(GlideState::new());
    let server_state = glide_state.clone();

    tauri::Builder::default()
        // Must be first: a second launch just brings the existing (tray) window back.
        .plugin(tauri_plugin_single_instance::init(|app, args, _cwd| {
            if let Some(win) = app.get_webview_window("main") {
                let _ = win.show();
                let _ = win.unminimize();
                let _ = win.set_focus();
            }
            let file_args: Vec<String> = args
                .into_iter()
                .skip(1)
                .filter(|a| Path::new(a).exists())
                .collect();
            if !file_args.is_empty() {
                let st = app.state::<Arc<GlideState>>().inner().clone();
                tauri::async_runtime::spawn(async move {
                    queue_paths_internal(&st, file_args).await;
                });
            }
        }))
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_opener::init())
        .plugin(tauri_plugin_process::init())
        .plugin(tauri_plugin_notification::init())
        .plugin(tauri_plugin_updater::Builder::new().build())
        // Closing the window only hides it to the system tray. Use tray > Quit Glide to exit.
        .on_window_event(|window, event| {
            if let tauri::WindowEvent::CloseRequested { api, .. } = event {
                api.prevent_close();
                let _ = window.hide();
                let _ = window.emit("glide:tray-hint", ());
            }
        })
        .manage(glide_state.clone())
        .setup(move |app| {
            let handle = app.handle().clone();
            let state_for_handle = glide_state.clone();
            tauri::async_runtime::spawn(async move {
                *state_for_handle.app_handle.write().await = Some(handle);
                // Queue any file/folder passed via Windows Right-Click "Send with Glide"
                let startup_paths: Vec<String> = std::env::args()
                    .skip(1)
                    .filter(|a| Path::new(a).exists())
                    .collect();
                if !startup_paths.is_empty() {
                    queue_paths_internal(&state_for_handle, startup_paths).await;
                }
            });

            tauri::async_runtime::spawn(async move {
                server::start_local_server(server_state).await;
            });

            let show_i = MenuItem::with_id(app, "show", "Open Glide", true, None::<&str>)?;
            let quit_i = MenuItem::with_id(app, "quit", "Quit Glide", true, None::<&str>)?;
            let menu = Menu::with_items(app, &[&show_i, &quit_i])?;

            let mut tray_builder = TrayIconBuilder::new()
                .menu(&menu)
                .tooltip("Glide — running in the tray")
                .show_menu_on_left_click(false)
                .on_menu_event(|app, event| match event.id.as_ref() {
                    "show" => {
                        if let Some(win) = app.get_webview_window("main") {
                            let _ = win.show();
                            let _ = win.set_focus();
                        }
                    }
                    "quit" => {
                        let st = app.state::<Arc<GlideState>>().inner().clone();
                        let app_handle = app.clone();
                        tauri::async_runtime::spawn(async move {
                            let _ = tokio::task::spawn_blocking(|| apply_os_context_menu(false)).await;
                            st.broadcast_ws("host_shutdown");
                            let _ = app_handle.emit("glide:host-shutdown", ());
                            if let Some(tunnel) = st.tunnel.lock().await.take() {
                                tunnel.stop().await;
                            }
                            tokio::time::sleep(std::time::Duration::from_millis(260)).await;
                            app_handle.exit(0);
                        });
                    }
                    _ => {}
                })
                .on_tray_icon_event(|tray, event| {
                    if let TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: MouseButtonState::Up,
                        ..
                    } = event
                    {
                        if let Some(win) = tray.app_handle().get_webview_window("main") {
                            let _ = win.show();
                            let _ = win.set_focus();
                        }
                    }
                });

            if let Some(icon) = app.default_window_icon() {
                tray_builder = tray_builder.icon(icon.clone());
            }
            let _ = tray_builder.build(app);

            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            get_server_info,
            get_initial_snapshot,
            set_sharing_enabled,
            set_require_approval,
            set_require_pin,
            set_session_locked,
            set_single_use_lock,
            set_universal_mode,
            rotate_session,
            set_peer_status,
            share_local_files,
            remove_shared_file,
            delete_transfers,
            clear_history,
            send_text_clip,
            receive_p2p_text_clip,
            cancel_transfer,
            p2p_begin_file,
            p2p_write_chunk,
            p2p_finish_file,
            p2p_read_chunk,
            set_download_dir,
            sync_context_menu_live,
            set_device_name,
            open_downloads_folder,
            open_file,
            reveal_in_folder,
        ])
        .run(tauri::generate_context!())
        .expect("error while running Glide");
}
