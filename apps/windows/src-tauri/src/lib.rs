pub mod db;
pub mod discovery;
pub mod drive;
pub mod identity;
pub mod pairing;
pub mod pool_client;
pub mod protocol;
pub mod relay;
pub mod security;
pub mod server;
pub mod sync;
pub mod thumbnail;
pub mod transfer;
pub mod tray;

use serde::{Deserialize, Serialize};
use std::path::PathBuf;
use tauri::{Manager, State};

use crate::db::{Database, SharedFolder, TrustedDevice};
use crate::discovery::{DiscoveredDevice, MdnsDiscovery};
use crate::drive::DriveMapping;
use crate::identity::DeviceIdentity;
use crate::pairing::PairingManager;
use crate::protocol::{FileEntry, FileProtoClient};
use crate::relay::{RelayMesh, RemoteDevice};
use crate::server::EmbeddedServer;
use crate::sync::{SyncEngine, SyncStats};
use crate::tray::TrayManager;

pub struct AppState {
    pub db: Database,
    pub identity: DeviceIdentity,
    pub session_mgr: std::sync::Arc<crate::server::SessionManager>,
    pub transfer_mgr: std::sync::Arc<crate::transfer::TransferManager>,
    pub thumbnail_mgr: std::sync::Arc<crate::thumbnail::ThumbnailManager>,
    pub discovery: Option<MdnsDiscovery>,
    pub worker_url: String,
    pub relay: RelayMesh,
}

#[derive(Debug, Serialize, Deserialize)]
pub struct Settings {
    pub port: u16,
    pub autostart: bool,
    pub bandwidth_limit: u64,
    pub worker_url: String,
}

// -----------------------------------------------------------------------------
// Tauri Commands
// -----------------------------------------------------------------------------

#[tauri::command]
async fn get_device_info(state: State<'_, AppState>) -> Result<DeviceIdentity, String> {
    Ok(state.identity.clone())
}

#[tauri::command]
async fn get_discovered_devices(
    state: State<'_, AppState>,
) -> Result<Vec<DiscoveredDevice>, String> {
    match &state.discovery {
        Some(d) => Ok(d.get_discovered()),
        None => Ok(Vec::new()),
    }
}

#[tauri::command]
async fn get_trusted_devices(state: State<'_, AppState>) -> Result<Vec<TrustedDevice>, String> {
    state.db.get_trusted_devices()
}

#[tauri::command]
async fn list_files(
    state: State<'_, AppState>,
    address: String,
    path: String,
) -> Result<Vec<FileEntry>, String> {
    FileProtoClient::list_files(&address, &path, &state.identity).await
}

#[tauri::command]
async fn download_file(
    state: State<'_, AppState>,
    address: String,
    remote_path: String,
    local_path: String,
) -> Result<(), String> {
    let dest = PathBuf::from(local_path);
    FileProtoClient::download_file(&address, &remote_path, &dest, &state.identity).await
}

#[tauri::command]
async fn upload_file(
    state: State<'_, AppState>,
    address: String,
    local_path: String,
    remote_path: String,
) -> Result<(), String> {
    let src = PathBuf::from(local_path);
    FileProtoClient::upload_file(&address, &src, &remote_path, &state.identity).await
}

#[tauri::command]
async fn get_shared_folders(state: State<'_, AppState>) -> Result<Vec<SharedFolder>, String> {
    state.db.get_shared_folders()
}

#[tauri::command]
async fn add_shared_folder(
    state: State<'_, AppState>,
    path: String,
    label: String,
    acl: String,
) -> Result<SharedFolder, String> {
    let folder = SharedFolder {
        id: uuid::Uuid::new_v4().to_string(),
        path,
        label,
        acl,
        enabled: true,
    };
    state.db.add_shared_folder(folder.clone())?;
    Ok(folder)
}

#[tauri::command]
async fn remove_shared_folder(state: State<'_, AppState>, id: String) -> Result<(), String> {
    state.db.remove_shared_folder(&id)
}

#[tauri::command]
async fn toggle_shared_folder(
    state: State<'_, AppState>,
    id: String,
    enabled: bool,
) -> Result<(), String> {
    state.db.toggle_shared_folder(&id, enabled)
}

#[tauri::command]
async fn generate_pairing_code() -> Result<String, String> {
    Ok(PairingManager::generate_code())
}

#[tauri::command]
async fn start_initiator_pairing(
    state: State<'_, AppState>,
    code: String,
) -> Result<String, String> {
    let _ = state.session_mgr.set_active_pairing(&code, 300_000);
    let res =
        PairingManager::wait_for_peer_pairing(&state.worker_url, &code, &state.identity, &state.db)
            .await;
    state.session_mgr.clear_active_pairing();
    res
}

#[tauri::command]
async fn join_pairing(state: State<'_, AppState>, code: String) -> Result<String, String> {
    PairingManager::join_and_pair(&state.worker_url, &code, &state.identity, &state.db).await
}

#[tauri::command]
async fn sync_folder(
    state: State<'_, AppState>,
    peer_address: String,
) -> Result<SyncStats, String> {
    SyncEngine::sync_with_peer(&peer_address, &state.db, &state.identity).await
}

#[tauri::command]
async fn revoke_device(state: State<'_, AppState>, device_id: String) -> Result<(), String> {
    state.db.revoke_device(&device_id)?;
    state.session_mgr.revoke_device_sessions(&device_id);
    Ok(())
}

#[tauri::command]
async fn get_settings(state: State<'_, AppState>) -> Result<Settings, String> {
    Ok(Settings {
        port: 8743,
        autostart: true,
        bandwidth_limit: 0,
        worker_url: state.worker_url.clone(),
    })
}

#[tauri::command]
async fn update_settings(_settings: Settings) -> Result<(), String> {
    Ok(())
}

// -----------------------------------------------------------------------------
// Remote Pool (no LAN): presence + relay FileProto
// -----------------------------------------------------------------------------

#[tauri::command]
async fn get_remote_online(state: State<'_, AppState>) -> Result<Vec<RemoteDevice>, String> {
    Ok(state.relay.fetch_online().await)
}

#[tauri::command]
async fn list_files_remote(
    state: State<'_, AppState>,
    device_id: String,
) -> Result<Vec<FileEntry>, String> {
    state.relay.list_remote(&device_id, "/").await
}

#[tauri::command]
async fn download_file_remote(
    state: State<'_, AppState>,
    device_id: String,
    remote_path: String,
    local_path: String,
) -> Result<(), String> {
    let dest = PathBuf::from(local_path);
    state
        .relay
        .download_remote(&device_id, &remote_path, &dest)
        .await
}

#[tauri::command]
async fn get_active_transfers(
    state: State<'_, AppState>,
) -> Result<Vec<crate::transfer::TransferMeta>, String> {
    Ok(state.transfer_mgr.get_active_transfers())
}

#[tauri::command]
async fn cancel_transfer(state: State<'_, AppState>, transfer_id: String) -> Result<(), String> {
    state
        .transfer_mgr
        .cancel_transfer(&transfer_id)
        .map_err(|e| e.to_string())
}

#[tauri::command]
async fn preview_sync(
    state: State<'_, AppState>,
    peer_address: String,
) -> Result<crate::sync::SyncPreview, String> {
    SyncEngine::preview_sync(&peer_address, &state.db, &state.identity).await
}

#[tauri::command]
async fn get_incomplete_transfers(
    state: State<'_, AppState>,
) -> Result<Vec<crate::transfer::IncompleteTransfer>, String> {
    let mut search_dirs = Vec::new();
    if let Ok(folders) = state.db.get_shared_folders() {
        for f in folders {
            if f.enabled {
                search_dirs.push(std::path::PathBuf::from(f.path));
            }
        }
    }
    if let Some(dl) = dirs::download_dir() {
        search_dirs.push(dl);
    }
    Ok(crate::transfer::TransferManager::discover_incomplete_transfers(&search_dirs))
}

#[tauri::command]
async fn discard_incomplete_transfer(
    state: State<'_, AppState>,
    destination: String,
    transfer_id: String,
) -> Result<(), String> {
    state
        .transfer_mgr
        .discard_partial_file(&std::path::PathBuf::from(destination), &transfer_id)
}

#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
pub struct ConnectionDiagnostics {
    pub device_id: String,
    pub presence_online: bool,
    pub lan_reachable: bool,
    pub lan_address: Option<String>,
    pub signaling_connected: bool,
    pub datachannel_state: String,
    pub selected_transport: String,
    pub last_error: Option<String>,
    pub latency_ms: Option<u64>,
}

#[tauri::command]
async fn diagnose_connection(
    state: State<'_, AppState>,
    device_id: String,
) -> Result<ConnectionDiagnostics, String> {
    let start = std::time::Instant::now();
    let mut last_error = None;

    // 1. Check local trust
    let trusted = match state.db.get_trusted_device(&device_id) {
        Ok(Some(d)) => d,
        Ok(None) => return Err(format!("Device '{}' is not trusted", device_id)),
        Err(e) => return Err(e),
    };
    if trusted.is_revoked {
        return Ok(ConnectionDiagnostics {
            device_id,
            presence_online: false,
            lan_reachable: false,
            lan_address: None,
            signaling_connected: false,
            datachannel_state: "revoked".to_string(),
            selected_transport: "none".to_string(),
            last_error: Some("Device has been revoked locally".to_string()),
            latency_ms: None,
        });
    }

    // 2. Check LAN reachability (discovered via mDNS)
    let discovered = state
        .discovery
        .as_ref()
        .map(|d| d.get_discovered())
        .unwrap_or_default();
    let lan_peer = discovered
        .iter()
        .find(|d| d.device_id == device_id || d.pubkey == trusted.pubkey);
    let mut lan_reachable = false;
    let mut lan_address = None;

    if let Some(peer) = lan_peer {
        let client = reqwest::Client::builder()
            .timeout(std::time::Duration::from_millis(1500))
            .build()
            .map_err(|e| e.to_string())?;
        let test_url = format!("http://{}/api/device", peer.address);
        match client.get(&test_url).send().await {
            Ok(resp) if resp.status().is_success() => {
                lan_reachable = true;
                lan_address = Some(peer.address.clone());
            }
            Ok(resp) => {
                last_error = Some(format!("LAN endpoint returned status {}", resp.status()));
            }
            Err(e) => {
                last_error = Some(format!("LAN connection failed: {}", e));
            }
        }
    }

    // 3. Check Cloudflare Presence & Signaling
    let online_remote = state.relay.fetch_online().await;
    let presence_online = online_remote.iter().any(|d| d.device_id == device_id);
    let signaling_connected = state.relay.is_authenticated().await;

    // 4. Select transport & state
    let selected_transport = if lan_reachable {
        "LAN Direct (HTTP :8743)".to_string()
    } else if presence_online && signaling_connected {
        "WAN P2P (WebRTC DataChannel)".to_string()
    } else {
        "Unreachable".to_string()
    };

    let datachannel_state = if lan_reachable {
        "bypassed_lan".to_string()
    } else if presence_online {
        "available".to_string()
    } else {
        "offline".to_string()
    };

    let elapsed = start.elapsed().as_millis() as u64;

    Ok(ConnectionDiagnostics {
        device_id,
        presence_online,
        lan_reachable,
        lan_address,
        signaling_connected,
        datachannel_state,
        selected_transport,
        last_error,
        latency_ms: Some(elapsed),
    })
}

// -----------------------------------------------------------------------------
// Explorer network drives (WebDAV)
// -----------------------------------------------------------------------------

#[tauri::command]
async fn prepare_webdav() -> Result<String, String> {
    crate::drive::prepare_webdav()
}

#[tauri::command]
async fn get_local_ip() -> Result<Option<String>, String> {
    Ok(crate::drive::local_ip())
}

#[tauri::command]
async fn get_drive_mappings() -> Result<Vec<DriveMapping>, String> {
    Ok(crate::drive::load_mappings())
}

#[tauri::command]
async fn map_device_drive(
    state: State<'_, AppState>,
    address: String,
    device_id: String,
    device_name: String,
) -> Result<DriveMapping, String> {
    crate::drive::map_device(&address, &device_id, &device_name, &state.identity).await
}

#[tauri::command]
async fn map_device_drive_manual(
    address: String,
    device_id: String,
    device_name: String,
    password: String,
) -> Result<DriveMapping, String> {
    crate::drive::map_device_with_password(
        &address,
        &device_id,
        &device_name,
        &device_id,
        &password,
        &device_name,
    )
    .await
}

// Phone-hosted Pool: browse the host's virtual namespace through one
// authenticated connection. File bytes travel host <-> node directly.
#[tauri::command]
async fn get_pool_nodes(
    state: State<'_, AppState>,
    host_address: String,
) -> Result<Vec<crate::pool_client::PoolNode>, String> {
    crate::pool_client::get_nodes(&host_address, &state.identity).await
}

#[tauri::command]
async fn list_pool_files(
    state: State<'_, AppState>,
    host_address: String,
    path: String,
) -> Result<Vec<crate::pool_client::PoolEntry>, String> {
    crate::pool_client::list(&host_address, &path, &state.identity).await
}

#[tauri::command]
async fn download_pool_file(
    state: State<'_, AppState>,
    host_address: String,
    path: String,
    destination: String,
) -> Result<(), String> {
    crate::pool_client::download(
        &host_address,
        &path,
        &std::path::PathBuf::from(destination),
        &state.identity,
    )
    .await
}

#[tauri::command]
async fn remove_device_drive(state: State<'_, AppState>, device_id: String) -> Result<(), String> {
    let _ = &state;
    crate::drive::remove_mapping(&device_id)
}

// -----------------------------------------------------------------------------
// App Initialization — never panic: log + degrade so the window always opens
// -----------------------------------------------------------------------------

fn log_path() -> std::path::PathBuf {
    dirs::data_dir()
        .unwrap_or_else(|| std::path::PathBuf::from("."))
        .join("nas-share")
        .join("nas.log")
}

pub(crate) fn log_line(msg: &str) {
    try_log_line(msg);
}

fn try_log_line(msg: &str) {
    use std::io::Write;
    let path = log_path();
    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    if let Ok(mut f) = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(&path)
    {
        let _ = writeln!(f, "[{}] {}", chrono_stamp(), msg);
    }
    eprintln!("[nas-share] {}", msg);
}

fn chrono_stamp() -> String {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs().to_string())
        .unwrap_or_else(|_| "-".to_string())
}

fn ephemeral_identity() -> DeviceIdentity {
    DeviceIdentity {
        device_id: format!("ephemeral-{}", uuid::Uuid::new_v4()),
        device_name: std::env::var("COMPUTERNAME").unwrap_or_else(|_| "Windows-NAS".to_string()),
        pubkey: String::new(),
        requires_repair: false,
    }
}

pub fn run() {
    let prev_hook = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        try_log_line(&format!("PANIC: {}", info));
        prev_hook(info);
    }));

    let _ = tracing_subscriber::fmt()
        .with_env_filter("nas_share_desktop_lib=info,info")
        .try_init();
    log_line("trace: 1 - starting Nasend");

    let db = match Database::init() {
        Ok(d) => {
            log_line("trace: 2 - Database::init Ok");
            d
        }
        Err(e) => {
            log_line(&format!(
                "Database::init failed ({}), using in-memory fallback",
                e
            ));
            match Database::ephemeral() {
                Ok(d) => d,
                Err(e2) => {
                    log_line(&format!("Ephemeral DB also failed ({}), aborting", e2));
                    return;
                }
            }
        }
    };

    let identity = match DeviceIdentity::get_or_create() {
        Ok(id) => {
            log_line(&format!("trace: 3 - DeviceIdentity Ok: {}", id.device_id));
            id
        }
        Err(e) => {
            log_line(&format!(
                "Identity load failed ({}), using ephemeral identity",
                e
            ));
            ephemeral_identity()
        }
    };

    let discovery: Option<MdnsDiscovery> = match MdnsDiscovery::new() {
        Ok(d) => {
            log_line("trace: 4 - MdnsDiscovery Ok");
            Some(d)
        }
        Err(e) => {
            log_line(&format!(
                "mDNS daemon failed ({}), continuing without LAN discovery",
                e
            ));
            None
        }
    };

    let port: u16 = 8743;
    if let Some(d) = discovery.as_ref() {
        if let Err(e) = d.register_service(port, &identity.device_id, &identity.device_name) {
            log_line(&format!("mDNS register failed ({}), continuing", e));
        } else {
            log_line("trace: 5 - mDNS service registered");
        }
    }

    let session_mgr = std::sync::Arc::new(crate::server::SessionManager::new());
    let transfer_mgr = std::sync::Arc::new(crate::transfer::TransferManager::new());
    let thumbnail_mgr = std::sync::Arc::new(crate::thumbnail::ThumbnailManager::default());
    let app_state = AppState {
        db,
        identity,
        session_mgr,
        transfer_mgr,
        thumbnail_mgr,
        discovery,
        worker_url: "wss://nas-signaling.ssgginfotech.workers.dev".to_string(),
        relay: RelayMesh::new(),
    };

    log_line("trace: 6 - building Tauri app");
    let result = tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_notification::init())
        .manage(app_state)
        .on_window_event(|window, event| {
            if let tauri::WindowEvent::CloseRequested { api, .. } = event {
                let _ = window.hide();
                api.prevent_close();
            }
        })
        .setup(move |app| {
            log_line("trace: 7 - inside Tauri setup hook");
            if let Err(e) = TrayManager::setup(app.handle()) {
                log_line(&format!("Tray setup warning: {}", e));
            }

            let handle = app.handle().clone();
            let server_state = handle.state::<AppState>();
            let server_db = server_state.db.clone();
            let server_identity = server_state.identity.clone();
            let server_session_mgr = server_state.session_mgr.clone();
            let server_transfer_mgr = server_state.transfer_mgr.clone();
            let server_thumbnail_mgr = server_state.thumbnail_mgr.clone();

            // Spawn HTTP file server independently
            tauri::async_runtime::spawn(async move {
                log_line(&format!("embedded server starting on :{}", port));
                if let Err(e) = EmbeddedServer::run(
                    port,
                    server_db,
                    server_identity,
                    server_session_mgr,
                    server_transfer_mgr,
                    server_thumbnail_mgr,
                )
                .await
                {
                    log_line(&format!(
                        "embedded server failed ({}). UI still usable; check port {} in use.",
                        e, port
                    ));
                }
            });

            // Spawn remote relay and mDNS browsing independently
            let bg_handle = app.handle().clone();
            tauri::async_runtime::spawn(async move {
                let state = bg_handle.state::<AppState>();
                state
                    .relay
                    .start(
                        state.worker_url.clone(),
                        state.identity.clone(),
                        state.db.clone(),
                    )
                    .await;
                if let Some(d) = state.discovery.as_ref() {
                    if let Err(e) = d.start_browsing() {
                        log_line(&format!("mDNS browse failed ({}), continuing", e));
                    }
                }
            });
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            get_device_info,
            get_discovered_devices,
            get_trusted_devices,
            list_files,
            download_file,
            upload_file,
            get_shared_folders,
            add_shared_folder,
            remove_shared_folder,
            toggle_shared_folder,
            prepare_webdav,
            get_local_ip,
            get_drive_mappings,
            map_device_drive,
            map_device_drive_manual,
            remove_device_drive,
            generate_pairing_code,
            start_initiator_pairing,
            join_pairing,
            revoke_device,
            get_settings,
            update_settings,
            get_pool_nodes,
            list_pool_files,
            download_pool_file,
            get_remote_online,
            list_files_remote,
            download_file_remote,
            get_active_transfers,
            cancel_transfer,
            sync_folder,
            preview_sync,
            get_incomplete_transfers,
            discard_incomplete_transfer,
            diagnose_connection,
        ])
        .build(tauri::generate_context!());

    match result {
        Ok(app) => {
            log_line("trace: 7.5 - Builder::build Ok, running event loop");
            app.run(|_app_handle, event| {
                log_line(&format!("RunEvent: {:?}", event));
            });
            log_line("trace: 8 - app.run exited cleanly");
        }
        Err(e) => {
            log_line(&format!("trace: ERROR - Builder::build failed: {}", e));
        }
    }
}
