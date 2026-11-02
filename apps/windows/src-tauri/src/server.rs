use axum::{
    body::Body,
    extract::{Query, State},
    http::{header, HeaderMap, StatusCode},
    response::{IntoResponse, Json, Response},
    routing::{get, post},
    Router,
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::fs::{self, File};
use std::io::{Read, Seek, SeekFrom};
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::{Arc, RwLock};
use std::time::{SystemTime, UNIX_EPOCH};
use tower_http::cors::CorsLayer;

use crate::db::{Database, TrustedDevice};
use crate::identity::{validate_public_key, DeviceIdentity};
use crate::pairing::{normalize_pairing_code, PairingTranscript};
use crate::security::Security;
use crate::transfer::{TransferError, TransferManager, WriteChunkResult};

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as i64
}

// -----------------------------------------------------------------------------
// Session & Authorization Manager
// -----------------------------------------------------------------------------

#[derive(Clone)]
pub struct AuthChallenge {
    pub nonce: String,
    pub expires_at: i64,
}

#[derive(Clone)]
pub struct ActiveSession {
    pub device_id: String,
    pub expires_at: i64,
}

#[derive(Clone)]
pub struct ActivePairing {
    pub code: String, // Normalized Crockford code
    pub expires_at: i64,
}

pub struct SessionManager {
    challenges: RwLock<HashMap<String, AuthChallenge>>, // device_id -> AuthChallenge
    sessions: RwLock<HashMap<String, ActiveSession>>,   // session_token -> ActiveSession
    active_pairing: RwLock<Option<ActivePairing>>,
}

impl Default for SessionManager {
    fn default() -> Self {
        Self::new()
    }
}

impl SessionManager {
    pub fn new() -> Self {
        Self {
            challenges: RwLock::new(HashMap::new()),
            sessions: RwLock::new(HashMap::new()),
            active_pairing: RwLock::new(None),
        }
    }

    pub fn set_active_pairing(&self, code: &str, ttl_ms: i64) -> Result<(), String> {
        let norm = normalize_pairing_code(code)?;
        let now = now_ms();
        let mut guard = self.active_pairing.write().map_err(|e| e.to_string())?;
        *guard = Some(ActivePairing {
            code: norm,
            expires_at: now + ttl_ms,
        });
        Ok(())
    }

    pub fn clear_active_pairing(&self) {
        if let Ok(mut guard) = self.active_pairing.write() {
            *guard = None;
        }
    }

    pub fn create_challenge(
        &self,
        device_id: &str,
        db: &Database,
    ) -> Result<(String, i64), (StatusCode, Json<serde_json::Value>)> {
        let device = db.get_trusted_device(device_id).map_err(|_| {
            (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({"ok": false, "code": "BUSY", "message": "Database error"})),
            )
        })?;

        let dev = match device {
            Some(d) => d,
            None => {
                return Err((
                    StatusCode::UNAUTHORIZED,
                    Json(
                        serde_json::json!({"ok": false, "code": "UNTRUSTED", "message": "Device is not paired"}),
                    ),
                ));
            }
        };

        if dev.is_revoked {
            return Err((
                StatusCode::FORBIDDEN,
                Json(
                    serde_json::json!({"ok": false, "code": "REVOKED", "message": "Device access revoked"}),
                ),
            ));
        }

        let nonce = crate::pairing::PairingManager::generate_nonce();
        let now = now_ms();
        let expires_at = now + 60_000; // 60s challenge TTL

        let mut guard = self.challenges.write().map_err(|_| {
            (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({"ok": false, "code": "BUSY", "message": "Lock error"})),
            )
        })?;

        guard.insert(
            device_id.to_string(),
            AuthChallenge {
                nonce: nonce.clone(),
                expires_at,
            },
        );

        Ok((nonce, expires_at))
    }

    pub fn verify_challenge(
        &self,
        device_id: &str,
        timestamp: i64,
        signature: &str,
        server_id: &str,
        db: &Database,
    ) -> Result<(String, i64), (StatusCode, Json<serde_json::Value>)> {
        let now = now_ms();

        // Replay window check: timestamp within +/- 60 seconds
        if (now - timestamp).abs() > 60_000 {
            return Err((
                StatusCode::UNAUTHORIZED,
                Json(
                    serde_json::json!({"ok": false, "code": "REPLAY_DETECTED", "message": "Timestamp out of valid window"}),
                ),
            ));
        }

        // Single-use challenge retrieval
        let challenge = {
            let mut guard = self.challenges.write().map_err(|_| {
                (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    Json(serde_json::json!({"ok": false, "code": "BUSY", "message": "Lock error"})),
                )
            })?;
            guard.remove(device_id)
        };

        let ch = match challenge {
            Some(c) => c,
            None => {
                return Err((
                    StatusCode::UNAUTHORIZED,
                    Json(
                        serde_json::json!({"ok": false, "code": "NO_CHALLENGE", "message": "Challenge missing or expired"}),
                    ),
                ));
            }
        };

        if now > ch.expires_at {
            return Err((
                StatusCode::UNAUTHORIZED,
                Json(
                    serde_json::json!({"ok": false, "code": "CHALLENGE_EXPIRED", "message": "Challenge expired"}),
                ),
            ));
        }

        // Verify device trust & revocation
        let dev = db.get_trusted_device(device_id).map_err(|_| {
            (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({"ok": false, "code": "BUSY", "message": "Database error"})),
            )
        })?.ok_or_else(|| {
            (
                StatusCode::UNAUTHORIZED,
                Json(serde_json::json!({"ok": false, "code": "UNTRUSTED", "message": "Device not found"})),
            )
        })?;

        if dev.is_revoked {
            return Err((
                StatusCode::FORBIDDEN,
                Json(
                    serde_json::json!({"ok": false, "code": "REVOKED", "message": "Device is revoked"}),
                ),
            ));
        }

        // Form canonical challenge bytes
        let canonical = format!(
            "nasend-lan-auth-v1:{}:{}:{}:{}",
            server_id, device_id, ch.nonce, timestamp
        );
        DeviceIdentity::verify_signature(&dev.pubkey, canonical.as_bytes(), signature).map_err(|_| {
            (
                StatusCode::UNAUTHORIZED,
                Json(serde_json::json!({"ok": false, "code": "UNAUTHORIZED", "message": "Signature verification failed"})),
            )
        })?;

        // Issue 1-hour session token
        let token = crate::pairing::PairingManager::generate_nonce();
        let session_expires_at = now + 3_600_000;

        let mut s_guard = self.sessions.write().map_err(|_| {
            (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({"ok": false, "code": "BUSY", "message": "Lock error"})),
            )
        })?;

        s_guard.insert(
            token.clone(),
            ActiveSession {
                device_id: device_id.to_string(),
                expires_at: session_expires_at,
            },
        );

        let _ = db.update_last_seen(device_id, now);

        Ok((token, session_expires_at))
    }

    pub fn validate_session(
        &self,
        token: &str,
        db: &Database,
    ) -> Result<String, (StatusCode, Json<serde_json::Value>)> {
        let now = now_ms();
        let session = {
            let guard = self.sessions.read().map_err(|_| {
                (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    Json(serde_json::json!({"ok": false, "code": "BUSY", "message": "Lock error"})),
                )
            })?;
            guard.get(token).cloned()
        };

        let s = match session {
            Some(s) => s,
            None => {
                return Err((
                    StatusCode::UNAUTHORIZED,
                    Json(
                        serde_json::json!({"ok": false, "code": "UNAUTHORIZED", "message": "Invalid session token"}),
                    ),
                ));
            }
        };

        if now > s.expires_at {
            if let Ok(mut guard) = self.sessions.write() {
                guard.remove(token);
            }
            return Err((
                StatusCode::UNAUTHORIZED,
                Json(
                    serde_json::json!({"ok": false, "code": "SESSION_EXPIRED", "message": "Session expired"}),
                ),
            ));
        }

        // Revocation check on every request
        let dev = db.get_trusted_device(&s.device_id).map_err(|_| {
            (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({"ok": false, "code": "BUSY", "message": "Database error"})),
            )
        })?.ok_or_else(|| {
            (
                StatusCode::UNAUTHORIZED,
                Json(serde_json::json!({"ok": false, "code": "UNTRUSTED", "message": "Device not found"})),
            )
        })?;

        if dev.is_revoked {
            self.revoke_device_sessions(&s.device_id);
            return Err((
                StatusCode::FORBIDDEN,
                Json(
                    serde_json::json!({"ok": false, "code": "REVOKED", "message": "Device access revoked"}),
                ),
            ));
        }

        let _ = db.update_last_seen(&s.device_id, now);

        Ok(s.device_id)
    }

    pub fn revoke_device_sessions(&self, device_id: &str) {
        if let Ok(mut guard) = self.sessions.write() {
            guard.retain(|_, v| v.device_id != device_id);
        }
        if let Ok(mut guard) = self.challenges.write() {
            guard.remove(device_id);
        }
    }
}

// -----------------------------------------------------------------------------
// Server State & Types
// -----------------------------------------------------------------------------

#[derive(Clone)]
pub struct ServerState {
    pub db: Database,
    pub identity: DeviceIdentity,
    pub session_mgr: Arc<SessionManager>,
    pub transfer_mgr: Arc<TransferManager>,
    pub thumbnail_mgr: Arc<crate::thumbnail::ThumbnailManager>,
}

#[derive(Deserialize)]
pub struct ListQuery {
    pub path: Option<String>,
}

#[derive(Deserialize)]
pub struct ReadQuery {
    pub path: String,
    pub offset: Option<u64>,
    pub len: Option<u64>,
}

#[derive(Deserialize)]
pub struct WriteQuery {
    pub path: String,
    pub offset: Option<u64>,
    pub transfer_id: Option<String>,
    pub total_size: Option<u64>,
    pub sha256: Option<String>,
}

#[derive(Serialize)]
pub struct FileEntryJson {
    pub name: String,
    pub entry_type: String, // "file" or "dir"
    pub size: u64,
    pub mtime: i64,
}

#[derive(Serialize)]
pub struct SyncManifestItem {
    pub path: String,
    pub size: u64,
    pub mtime: i64,
    pub sha256: String,
}

#[derive(Deserialize)]
pub struct ChallengeRequest {
    pub device_id: String,
}

#[derive(Deserialize)]
pub struct VerifyRequest {
    pub device_id: String,
    pub timestamp: i64,
    pub signature: String,
}

#[derive(Deserialize, Serialize)]
pub struct LanPairTranscript {
    pub version: u32,
    pub pairing_code: String,
    pub initiator_device_id: String,
    pub joiner_device_id: String,
    pub initiator_pubkey: String,
    pub joiner_pubkey: String,
    pub initiator_role: String,
    pub joiner_role: String,
    pub initiator_nonce: String,
    pub joiner_nonce: String,
    pub created_at: i64,
    pub expires_at: i64,
}

#[derive(Deserialize)]
pub struct LanPairRequest {
    pub transcript: LanPairTranscript,
    pub signature: String,
    pub device_name: Option<String>,
}

// -----------------------------------------------------------------------------
// Authentication Middleware Helper
// -----------------------------------------------------------------------------

fn authenticate_request(
    headers: &HeaderMap,
    state: &ServerState,
) -> Result<String, (StatusCode, Json<serde_json::Value>)> {
    let auth_header = headers
        .get(header::AUTHORIZATION)
        .and_then(|h| h.to_str().ok())
        .or_else(|| headers.get("Nasend-Session").and_then(|h| h.to_str().ok()));

    let token = match auth_header {
        Some(h) if h.starts_with("Bearer ") => &h[7..],
        Some(h) => h,
        None => {
            return Err((
                StatusCode::UNAUTHORIZED,
                Json(serde_json::json!({
                    "ok": false,
                    "code": "UNAUTHORIZED",
                    "message": "Missing authentication credentials"
                })),
            ));
        }
    };

    state.session_mgr.validate_session(token, &state.db)
}

// -----------------------------------------------------------------------------
// Embedded Server Definition
// -----------------------------------------------------------------------------

pub struct EmbeddedServer;

impl EmbeddedServer {
    pub async fn run(
        port: u16,
        db: Database,
        identity: DeviceIdentity,
        session_mgr: Arc<SessionManager>,
        transfer_mgr: Arc<TransferManager>,
        thumbnail_mgr: Arc<crate::thumbnail::ThumbnailManager>,
    ) -> Result<(), String> {
        let state = Arc::new(ServerState {
            db,
            identity,
            session_mgr,
            transfer_mgr,
            thumbnail_mgr,
        });

        // Restrict CORS to narrow trusted desktop origins
        let cors = CorsLayer::new()
            .allow_origin([
                "http://localhost:1420".parse().unwrap(),
                "http://tauri.localhost".parse().unwrap(),
                "tauri://localhost".parse().unwrap(),
            ])
            .allow_methods([
                axum::http::Method::GET,
                axum::http::Method::POST,
                axum::http::Method::OPTIONS,
            ])
            .allow_headers([
                header::AUTHORIZATION,
                header::CONTENT_TYPE,
                header::RANGE,
                header::ACCEPT_RANGES,
                header::IF_NONE_MATCH,
            ]);

        let app = Router::new()
            .route("/api/info", get(handle_info))
            .route("/api/auth/challenge", post(handle_auth_challenge))
            .route("/api/auth/verify", post(handle_auth_verify))
            .route("/api/pair", post(handle_pair))
            .route("/api/list", get(handle_list))
            .route("/api/stat", get(handle_stat))
            .route("/api/read", get(handle_read))
            .route("/api/write", post(handle_write))
            .route("/api/thumb", get(handle_thumb))
            .route("/api/sync_manifest", get(handle_sync_manifest))
            .layer(cors)
            .with_state(state);

        let addr = SocketAddr::from(([0, 0, 0, 0], port));
        let listener = tokio::net::TcpListener::bind(addr)
            .await
            .map_err(|e| format!("Failed to bind port {}: {}", port, e))?;

        crate::log_line(&format!("embedded server listening on :{}", port));

        axum::serve(listener, app)
            .await
            .map_err(|e| format!("Axum server error: {}", e))
    }
}

// -----------------------------------------------------------------------------
// Route Handlers
// -----------------------------------------------------------------------------

async fn handle_info(State(state): State<Arc<ServerState>>) -> impl IntoResponse {
    // Limited to non-sensitive discovery metadata
    Json(serde_json::json!({
        "ok": true,
        "device_id": state.identity.device_id,
        "device_name": state.identity.device_name,
        "version": "0.1.0"
    }))
}

async fn handle_auth_challenge(
    State(state): State<Arc<ServerState>>,
    Json(payload): Json<ChallengeRequest>,
) -> Result<Json<serde_json::Value>, (StatusCode, Json<serde_json::Value>)> {
    if payload.device_id.trim().is_empty() {
        return Err((
            StatusCode::BAD_REQUEST,
            Json(
                serde_json::json!({"ok": false, "code": "BAD_REQUEST", "message": "Missing device_id"}),
            ),
        ));
    }

    let (nonce, expires_at) = state
        .session_mgr
        .create_challenge(&payload.device_id, &state.db)?;

    Ok(Json(serde_json::json!({
        "ok": true,
        "challenge": nonce,
        "server_id": state.identity.device_id,
        "expires_at": expires_at
    })))
}

async fn handle_auth_verify(
    State(state): State<Arc<ServerState>>,
    Json(payload): Json<VerifyRequest>,
) -> Result<Json<serde_json::Value>, (StatusCode, Json<serde_json::Value>)> {
    if payload.device_id.trim().is_empty() || payload.signature.trim().is_empty() {
        return Err((
            StatusCode::BAD_REQUEST,
            Json(
                serde_json::json!({"ok": false, "code": "BAD_REQUEST", "message": "Invalid request fields"}),
            ),
        ));
    }

    let (token, expires_at) = state.session_mgr.verify_challenge(
        &payload.device_id,
        payload.timestamp,
        &payload.signature,
        &state.identity.device_id,
        &state.db,
    )?;

    Ok(Json(serde_json::json!({
        "ok": true,
        "session_token": token,
        "expires_at": expires_at
    })))
}

async fn handle_pair(
    State(state): State<Arc<ServerState>>,
    Json(payload): Json<LanPairRequest>,
) -> Result<Json<serde_json::Value>, (StatusCode, Json<serde_json::Value>)> {
    let now = now_ms();

    // Verify server has an active local pairing session
    let active_code = {
        let guard = state.session_mgr.active_pairing.read().map_err(|_| {
            (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({"ok": false, "code": "BUSY", "message": "Lock error"})),
            )
        })?;
        match guard.as_ref() {
            Some(a) if now <= a.expires_at => a.code.clone(),
            _ => {
                return Err((
                    StatusCode::FORBIDDEN,
                    Json(serde_json::json!({
                        "ok": false,
                        "code": "PAIRING_INACTIVE",
                        "message": "No active pairing session on this server"
                    })),
                ));
            }
        }
    };

    let transcript = &payload.transcript;
    let norm_code = normalize_pairing_code(&transcript.pairing_code).map_err(|_| {
        (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"ok": false, "code": "INVALID_CODE", "message": "Malformed pairing code"})),
        )
    })?;

    if norm_code != active_code {
        return Err((
            StatusCode::FORBIDDEN,
            Json(
                serde_json::json!({"ok": false, "code": "CODE_MISMATCH", "message": "Pairing code mismatch"}),
            ),
        ));
    }

    if now > transcript.expires_at {
        return Err((
            StatusCode::FORBIDDEN,
            Json(
                serde_json::json!({"ok": false, "code": "EXPIRED", "message": "Transcript expired"}),
            ),
        ));
    }

    // Determine peer role & pubkey
    let (peer_id, peer_pubkey) = if transcript.joiner_device_id == state.identity.device_id {
        (
            &transcript.initiator_device_id,
            &transcript.initiator_pubkey,
        )
    } else {
        (&transcript.joiner_device_id, &transcript.joiner_pubkey)
    };

    validate_public_key(peer_pubkey).map_err(|_| {
        (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"ok": false, "code": "INVALID_KEY", "message": "Invalid public key"})),
        )
    })?;

    // Verify transcript signature
    let proto_transcript = PairingTranscript {
        version: transcript.version,
        pairing_code: norm_code,
        initiator_device_id: transcript.initiator_device_id.clone(),
        joiner_device_id: transcript.joiner_device_id.clone(),
        initiator_pubkey: transcript.initiator_pubkey.clone(),
        joiner_pubkey: transcript.joiner_pubkey.clone(),
        initiator_role: transcript.initiator_role.clone(),
        joiner_role: transcript.joiner_role.clone(),
        initiator_nonce: transcript.initiator_nonce.clone(),
        joiner_nonce: transcript.joiner_nonce.clone(),
        created_at: transcript.created_at,
        expires_at: transcript.expires_at,
    };

    let canonical = proto_transcript.canonical_bytes();
    DeviceIdentity::verify_signature(peer_pubkey, &canonical, &payload.signature).map_err(|_| {
        (
            StatusCode::UNAUTHORIZED,
            Json(serde_json::json!({"ok": false, "code": "UNAUTHORIZED", "message": "Transcript signature verification failed"})),
        )
    })?;

    // Sign transcript with server key
    let server_sig = state.identity.sign(&canonical).map_err(|_| {
        (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({"ok": false, "code": "BUSY", "message": "Signing failed"})),
        )
    })?;

    let peer_name = payload
        .device_name
        .unwrap_or_else(|| "LAN Peer".to_string());
    let trusted = TrustedDevice {
        device_id: peer_id.to_string(),
        device_name: peer_name,
        pubkey: peer_pubkey.to_string(),
        pinned_at: now,
        last_seen: Some(now),
        is_revoked: false,
    };

    state.db.add_trusted_device(trusted).map_err(|_| {
        (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({"ok": false, "code": "BUSY", "message": "Database insert failed"})),
        )
    })?;

    // Burn pairing session (single-use!)
    state.session_mgr.clear_active_pairing();

    Ok(Json(serde_json::json!({
        "ok": true,
        "device_id": state.identity.device_id,
        "device_name": state.identity.device_name,
        "pubkey": state.identity.pubkey,
        "signature": server_sig
    })))
}

async fn handle_list(
    State(state): State<Arc<ServerState>>,
    headers: HeaderMap,
    Query(query): Query<ListQuery>,
) -> Result<Json<serde_json::Value>, (StatusCode, Json<serde_json::Value>)> {
    let _caller_id = authenticate_request(&headers, &state)?;

    let req_path = query.path.unwrap_or_else(|| "/".to_string());
    let cleaned = req_path.trim_matches(|c| c == '/' || c == '\\');

    let folders = state.db.get_shared_folders().unwrap_or_default();
    let enabled_folders: Vec<_> = folders.into_iter().filter(|f| f.enabled).collect();

    if cleaned.is_empty() || req_path == "/" {
        let mut entries = Vec::new();
        for f in enabled_folders {
            let mtime = fs::metadata(&f.path)
                .ok()
                .and_then(|m| m.modified().ok())
                .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                .map(|d| d.as_millis() as i64)
                .unwrap_or(0);
            entries.push(FileEntryJson {
                name: f.label,
                entry_type: "dir".to_string(),
                size: 0,
                mtime,
            });
        }
        return Ok(Json(serde_json::json!({
            "ok": true,
            "entries": entries
        })));
    }

    let target = resolve_safe_path(&state.db, &req_path, false)?;

    if !target.exists() || !target.is_dir() {
        return Err((
            StatusCode::NOT_FOUND,
            Json(
                serde_json::json!({"ok": false, "code": "NOT_FOUND", "message": "Directory not found"}),
            ),
        ));
    }

    let mut entries = Vec::new();
    if let Ok(read_dir) = fs::read_dir(&target) {
        for entry in read_dir.flatten() {
            let meta = match entry.metadata() {
                Ok(m) => m,
                Err(_) => continue,
            };
            let is_dir = meta.is_dir();
            let size = if is_dir { 0 } else { meta.len() };
            let mtime = meta
                .modified()
                .ok()
                .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                .map(|d| d.as_millis() as i64)
                .unwrap_or(0);

            entries.push(FileEntryJson {
                name: entry.file_name().to_string_lossy().to_string(),
                entry_type: if is_dir {
                    "dir".to_string()
                } else {
                    "file".to_string()
                },
                size,
                mtime,
            });
        }
    }

    entries.sort_by(|a, b| {
        let a_is_file = a.entry_type == "file";
        let b_is_file = b.entry_type == "file";
        a_is_file.cmp(&b_is_file).then(a.name.cmp(&b.name))
    });

    Ok(Json(serde_json::json!({
        "ok": true,
        "entries": entries
    })))
}

async fn handle_stat(
    State(state): State<Arc<ServerState>>,
    headers: HeaderMap,
    Query(query): Query<ListQuery>,
) -> Result<Json<serde_json::Value>, (StatusCode, Json<serde_json::Value>)> {
    let _caller_id = authenticate_request(&headers, &state)?;

    let req_path = query.path.unwrap_or_else(|| "/".to_string());
    let target = resolve_safe_path(&state.db, &req_path, false)?;

    if !target.exists() {
        return Err((
            StatusCode::NOT_FOUND,
            Json(
                serde_json::json!({"ok": false, "code": "NOT_FOUND", "message": "Resource not found"}),
            ),
        ));
    }

    let meta = fs::metadata(&target).map_err(|_| {
        (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({"ok": false, "code": "BUSY", "message": "Filesystem error"})),
        )
    })?;

    let is_dir = meta.is_dir();
    let name = target
        .file_name()
        .map(|n| n.to_string_lossy().to_string())
        .unwrap_or_default();

    Ok(Json(serde_json::json!({
        "ok": true,
        "meta": {
            "name": name,
            "entry_type": if is_dir { "dir" } else { "file" },
            "size": if is_dir { 0 } else { meta.len() },
            "mtime": meta.modified().ok().and_then(|t| t.duration_since(UNIX_EPOCH).ok()).map(|d| d.as_millis() as i64).unwrap_or(0)
        }
    })))
}

async fn handle_read(
    State(state): State<Arc<ServerState>>,
    headers: HeaderMap,
    Query(query): Query<ReadQuery>,
) -> Result<Response, (StatusCode, Json<serde_json::Value>)> {
    let _caller_id = authenticate_request(&headers, &state)?;

    let target = resolve_safe_path(&state.db, &query.path, false)?;

    if !target.is_file() {
        return Err((
            StatusCode::NOT_FOUND,
            Json(
                serde_json::json!({"ok": false, "code": "NOT_FOUND", "message": "File not found"}),
            ),
        ));
    }

    let mut file = File::open(&target).map_err(|_| {
        (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({"ok": false, "code": "BUSY", "message": "Cannot open file"})),
        )
    })?;

    let total_size = file.metadata().map(|m| m.len()).unwrap_or(0);
    let mut offset = query.offset.unwrap_or(0);
    let mut len = query.len.unwrap_or(total_size.saturating_sub(offset));
    let mut is_range = false;

    // Support standard HTTP Range header: bytes=start-end or bytes=start-
    if let Some(range_val) = headers.get(header::RANGE).and_then(|v| v.to_str().ok()) {
        if let Some(stripped) = range_val.strip_prefix("bytes=") {
            is_range = true;
            let parts: Vec<&str> = stripped.split('-').collect();
            if let Ok(start) = parts[0].parse::<u64>() {
                offset = start;
                if parts.len() > 1 && !parts[1].is_empty() {
                    if let Ok(end) = parts[1].parse::<u64>() {
                        if end < start {
                            return Err((
                                StatusCode::RANGE_NOT_SATISFIABLE,
                                Json(
                                    serde_json::json!({"ok": false, "code": "RANGE_NOT_SATISFIABLE", "message": "Range end before start"}),
                                ),
                            ));
                        }
                        len = end.saturating_sub(start) + 1;
                    }
                } else {
                    len = total_size.saturating_sub(offset);
                }
            }
        }
    }

    // Range validation:
    // If total_size == 0: offset > 0 is 416
    // If total_size > 0: offset >= total_size is 416
    if (total_size == 0 && offset > 0) || (total_size > 0 && offset >= total_size) {
        let mut resp = Response::new(Body::empty());
        *resp.status_mut() = StatusCode::RANGE_NOT_SATISFIABLE;
        resp.headers_mut().insert(
            header::CONTENT_RANGE,
            format!("bytes */{}", total_size).parse().unwrap(),
        );
        return Ok(resp);
    }

    if total_size > 0 {
        file.seek(SeekFrom::Start(offset)).map_err(|_| {
            (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({"ok": false, "code": "BUSY", "message": "Seek error"})),
            )
        })?;
    }

    let actual_len = std::cmp::min(len, total_size.saturating_sub(offset));
    let body = if actual_len == 0 {
        Body::empty()
    } else {
        const CHUNK_SIZE: usize = 65536;
        let stream =
            futures_util::stream::unfold((file, actual_len), move |(mut f, mut rem)| async move {
                if rem == 0 {
                    return None;
                }
                let to_read = std::cmp::min(rem, CHUNK_SIZE as u64) as usize;
                let mut chunk = vec![0u8; to_read];
                match f.read_exact(&mut chunk) {
                    Ok(()) => {
                        rem = rem.saturating_sub(to_read as u64);
                        Some((
                            Ok::<_, std::io::Error>(axum::body::Bytes::from(chunk)),
                            (f, rem),
                        ))
                    }
                    Err(e) => Some((Err(e), (f, 0))),
                }
            });
        Body::from_stream(stream)
    };

    let mut response = Response::new(body);
    let status = if is_range || offset > 0 || actual_len < total_size {
        StatusCode::PARTIAL_CONTENT
    } else {
        StatusCode::OK
    };
    *response.status_mut() = status;

    let headers_mut = response.headers_mut();
    headers_mut.insert(header::ACCEPT_RANGES, "bytes".parse().unwrap());
    headers_mut.insert(
        header::CONTENT_LENGTH,
        actual_len.to_string().parse().unwrap(),
    );
    if total_size > 0 {
        let end = offset.saturating_add(actual_len).saturating_sub(1);
        let content_range = format!("bytes {}-{}/{}", offset, end, total_size);
        headers_mut.insert(header::CONTENT_RANGE, content_range.parse().unwrap());
    } else {
        headers_mut.insert(header::CONTENT_RANGE, "bytes 0-0/0".parse().unwrap());
    }

    headers_mut.insert(
        header::CONTENT_TYPE,
        "application/octet-stream".parse().unwrap(),
    );

    Ok(response)
}

async fn handle_write(
    State(state): State<Arc<ServerState>>,
    headers: HeaderMap,
    Query(query): Query<WriteQuery>,
    body: axum::body::Bytes,
) -> Result<Json<serde_json::Value>, (StatusCode, Json<serde_json::Value>)> {
    let caller_id = authenticate_request(&headers, &state)?;

    let target = resolve_safe_path(&state.db, &query.path, true)?;

    let transfer_id = query
        .transfer_id
        .unwrap_or_else(|| format!("tx-{}", uuid::Uuid::new_v4()));

    let offset = query.offset.unwrap_or(0);
    let total_size = query
        .total_size
        .unwrap_or_else(|| offset + body.len() as u64);

    // Initialize or resume transfer
    if let Err(err) = state.transfer_mgr.init_or_resume(
        &transfer_id,
        &target,
        &caller_id,
        total_size,
        query.sha256.clone(),
    ) {
        return match err {
            TransferError::DestinationLocked => Err((
                StatusCode::CONFLICT,
                Json(
                    serde_json::json!({"ok": false, "code": "CONFLICT", "message": "Destination locked by concurrent transfer"}),
                ),
            )),
            TransferError::DeviceMismatch => Err((
                StatusCode::FORBIDDEN,
                Json(
                    serde_json::json!({"ok": false, "code": "FORBIDDEN", "message": "Transfer owned by another device"}),
                ),
            )),
            _ => Err((
                StatusCode::BAD_REQUEST,
                Json(
                    serde_json::json!({"ok": false, "code": "BAD_REQUEST", "message": err.to_string()}),
                ),
            )),
        };
    }

    // Zero-byte file handling
    if total_size == 0 {
        return match state
            .transfer_mgr
            .complete_zero_byte(&transfer_id, &caller_id)
        {
            Ok(_) => Ok(Json(serde_json::json!({
                "type": "write_ack",
                "ok": true,
                "transfer_id": transfer_id,
                "status": "completed",
                "current_size": 0,
                "bytes_written": 0
            }))),
            Err(TransferError::ChecksumMismatch {
                expected,
                calculated,
            }) => Err((
                StatusCode::UNPROCESSABLE_ENTITY,
                Json(serde_json::json!({
                    "ok": false,
                    "code": "CHECKSUM_MISMATCH",
                    "message": format!("SHA-256 mismatch: expected {}, got {}", expected, calculated)
                })),
            )),
            Err(e) => Err((
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({"ok": false, "code": "BUSY", "message": e.to_string()})),
            )),
        };
    }

    // Write chunk
    match state
        .transfer_mgr
        .write_chunk(&transfer_id, offset, &body, &caller_id)
    {
        Ok(WriteChunkResult::InProgress {
            current_size,
            bytes_written,
        }) => Ok(Json(serde_json::json!({
            "type": "write_ack",
            "ok": true,
            "transfer_id": transfer_id,
            "status": "in_progress",
            "current_size": current_size,
            "bytes_written": bytes_written
        }))),
        Ok(WriteChunkResult::Completed {
            current_size,
            bytes_written,
        }) => Ok(Json(serde_json::json!({
            "type": "write_ack",
            "ok": true,
            "transfer_id": transfer_id,
            "status": "completed",
            "current_size": current_size,
            "bytes_written": bytes_written
        }))),
        Ok(WriteChunkResult::Duplicate { current_size }) => Ok(Json(serde_json::json!({
            "type": "write_ack",
            "ok": true,
            "transfer_id": transfer_id,
            "status": "duplicate",
            "current_size": current_size,
            "bytes_written": body.len()
        }))),
        Err(TransferError::OffsetGap { expected, got }) => Err((
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({
                "ok": false,
                "code": "OFFSET_GAP",
                "message": format!("Gap detected: expected offset {}, got {}", expected, got)
            })),
        )),
        Err(TransferError::InvalidOverlap {
            current,
            offset,
            len,
        }) => Err((
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({
                "ok": false,
                "code": "INVALID_OVERLAP",
                "message": format!("Invalid overlap at offset {}, length {}, current {}", offset, len, current)
            })),
        )),
        Err(TransferError::ChecksumMismatch {
            expected,
            calculated,
        }) => Err((
            StatusCode::UNPROCESSABLE_ENTITY,
            Json(serde_json::json!({
                "ok": false,
                "code": "CHECKSUM_MISMATCH",
                "message": format!("Final SHA-256 mismatch: expected {}, calculated {}", expected, calculated)
            })),
        )),
        Err(TransferError::DeviceMismatch) => Err((
            StatusCode::FORBIDDEN,
            Json(
                serde_json::json!({"ok": false, "code": "FORBIDDEN", "message": "Device mismatch"}),
            ),
        )),
        Err(e) => Err((
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({"ok": false, "code": "BUSY", "message": e.to_string()})),
        )),
    }
}

async fn handle_thumb(
    State(state): State<Arc<ServerState>>,
    headers: HeaderMap,
    Query(query): Query<ListQuery>,
) -> Result<Response, (StatusCode, Json<serde_json::Value>)> {
    let _caller_id = authenticate_request(&headers, &state)?;

    let req_path = query.path.unwrap_or_default();
    let target = resolve_safe_path(&state.db, &req_path, false)?;

    if !target.is_file() {
        return Err((
            StatusCode::NOT_FOUND,
            Json(
                serde_json::json!({"ok": false, "code": "NOT_FOUND", "message": "File not found"}),
            ),
        ));
    }

    match state.thumbnail_mgr.get_or_generate_thumbnail(&target) {
        Ok(bytes) => {
            let mut response = Response::new(Body::from(bytes));
            response
                .headers_mut()
                .insert(header::CONTENT_TYPE, "image/jpeg".parse().unwrap());
            response.headers_mut().insert(
                header::CACHE_CONTROL,
                "private, max-age=86400".parse().unwrap(),
            );
            Ok(response)
        }
        Err(err) => Err((
            StatusCode::UNPROCESSABLE_ENTITY,
            Json(serde_json::json!({
                "ok": false,
                "code": "THUMBNAIL_FAILED",
                "message": err
            })),
        )),
    }
}

async fn handle_sync_manifest(
    State(state): State<Arc<ServerState>>,
    headers: HeaderMap,
    Query(query): Query<ListQuery>,
) -> Result<Json<serde_json::Value>, (StatusCode, Json<serde_json::Value>)> {
    let _caller_id = authenticate_request(&headers, &state)?;

    let req_path = query.path.unwrap_or_else(|| "/".to_string());
    let cleaned = req_path.trim_matches(|c| c == '/' || c == '\\');

    let folders = state.db.get_shared_folders().unwrap_or_default();
    let enabled_folders: Vec<_> = folders.into_iter().filter(|f| f.enabled).collect();

    let mut target_dirs: Vec<(String, PathBuf)> = Vec::new();

    if cleaned.is_empty() || req_path == "/" {
        for f in enabled_folders {
            let p = PathBuf::from(&f.path);
            if p.is_dir() {
                target_dirs.push((f.label, p));
            }
        }
    } else {
        let target = resolve_safe_path(&state.db, &req_path, false)?;
        if target.is_dir() {
            target_dirs.push((cleaned.to_string(), target));
        }
    }

    let mut entries = Vec::new();

    const IGNORED_DIRS: &[&str] = &[
        ".git",
        "node_modules",
        "build",
        "target",
        ".gradle",
        ".idea",
        ".vscode",
        "dist",
        "__pycache__",
        ".cache",
        ".thumbnails",
        ".Trash",
        "$RECYCLE.BIN",
        ".vercel",
    ];

    const IGNORED_FILES: &[&str] = &[".DS_Store", "Thumbs.db", "desktop.ini"];

    fn is_ignored_dir(name: &str) -> bool {
        IGNORED_DIRS.iter().any(|d| d.eq_ignore_ascii_case(name))
    }

    fn is_ignored_file(name: &str) -> bool {
        if IGNORED_FILES.iter().any(|f| f.eq_ignore_ascii_case(name)) {
            return true;
        }
        name.ends_with(".tmp") || name.ends_with(".part")
    }

    fn scan_dir(prefix: &str, dir: &Path, entries: &mut Vec<SyncManifestItem>) {
        if let Ok(read_dir) = fs::read_dir(dir) {
            for entry in read_dir.flatten() {
                let path = entry.path();
                let file_name = entry.file_name().to_string_lossy().to_string();

                if path.is_dir() {
                    if is_ignored_dir(&file_name) {
                        continue;
                    }
                    let rel_path = if prefix.is_empty() {
                        file_name
                    } else {
                        format!("{}/{}", prefix, file_name)
                    };
                    scan_dir(&rel_path, &path, entries);
                } else if path.is_file() {
                    if is_ignored_file(&file_name) {
                        continue;
                    }
                    let rel_path = if prefix.is_empty() {
                        file_name
                    } else {
                        format!("{}/{}", prefix, file_name)
                    };
                    if let Ok(meta) = path.metadata() {
                        let size = meta.len();
                        let mtime = meta
                            .modified()
                            .ok()
                            .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                            .map(|d| d.as_millis() as i64)
                            .unwrap_or(0);

                        if let Ok(hash) = calculate_sha256(&path) {
                            entries.push(SyncManifestItem {
                                path: rel_path,
                                size,
                                mtime,
                                sha256: hash,
                            });
                        }
                    }
                }
            }
        }
    }

    for (pfx, dir) in target_dirs {
        scan_dir(&pfx, &dir, &mut entries);
    }

    Ok(Json(serde_json::json!({
        "ok": true,
        "entries": entries
    })))
}

fn calculate_sha256(path: &Path) -> Result<String, std::io::Error> {
    let mut file = File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buffer = [0u8; 65536];
    loop {
        let n = file.read(&mut buffer)?;
        if n == 0 {
            break;
        }
        hasher.update(&buffer[..n]);
    }
    Ok(format!("{:x}", hasher.finalize()))
}

// -----------------------------------------------------------------------------
// Path Resolution Helper (Opaque Error Messages)
// -----------------------------------------------------------------------------

fn resolve_safe_path(
    db: &Database,
    requested: &str,
    require_write: bool,
) -> Result<PathBuf, (StatusCode, Json<serde_json::Value>)> {
    let folders = db.get_shared_folders().map_err(|_| {
        (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({"ok": false, "code": "BUSY", "message": "Database query failed"})),
        )
    })?;

    let enabled_folders: Vec<_> = folders.into_iter().filter(|f| f.enabled).collect();
    if enabled_folders.is_empty() {
        return Err((
            StatusCode::FORBIDDEN,
            Json(
                serde_json::json!({"ok": false, "code": "DENIED", "message": "No active shared folders"}),
            ),
        ));
    }

    let cleaned = requested.trim_matches(|c| c == '/' || c == '\\');
    if cleaned.is_empty() {
        return Err((
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"ok": false, "code": "DENIED", "message": "Empty path"})),
        ));
    }

    let (top_segment, sub_path) = match cleaned.find(['/', '\\']) {
        Some(idx) => (&cleaned[..idx], &cleaned[idx + 1..]),
        None => (cleaned, ""),
    };

    // 1. Try matching top_segment with folder.label
    for folder in &enabled_folders {
        if folder.label.eq_ignore_ascii_case(top_segment) {
            if require_write && folder.acl != "READWRITE" {
                return Err((
                    StatusCode::FORBIDDEN,
                    Json(
                        serde_json::json!({"ok": false, "code": "DENIED", "message": "Folder is read-only"}),
                    ),
                ));
            }
            let base = Path::new(&folder.path);
            let target = if sub_path.is_empty() {
                base.to_path_buf()
            } else {
                Security::sanitize_path(base, sub_path).map_err(|_| {
                    (
                        StatusCode::FORBIDDEN,
                        Json(serde_json::json!({"ok": false, "code": "DENIED", "message": "Access denied"})),
                    )
                })?
            };
            return Ok(target);
        }
    }

    // 2. Direct relative match against each folder
    for folder in &enabled_folders {
        if require_write && folder.acl != "READWRITE" {
            continue;
        }
        let base = Path::new(&folder.path);
        if let Ok(safe) = Security::sanitize_path(base, cleaned) {
            return Ok(safe);
        }
    }

    // 3. Fallback for write: single file without folder prefix writes to first READWRITE folder
    if require_write && !cleaned.contains(['/', '\\']) {
        if let Some(folder) = enabled_folders.iter().find(|f| f.acl == "READWRITE") {
            let base = Path::new(&folder.path);
            if let Ok(safe) = Security::sanitize_path(base, cleaned) {
                return Ok(safe);
            }
        }
    }

    Err((
        StatusCode::FORBIDDEN,
        Json(serde_json::json!({"ok": false, "code": "DENIED", "message": "Access denied"})),
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::db::TrustedDevice;
    use ed25519_dalek::{Signer, SigningKey};
    use rand::rngs::OsRng;

    #[test]
    fn test_session_lifecycle_and_replay_protection() {
        let db = Database::ephemeral().unwrap();
        let session_mgr = SessionManager::new();

        // Generate Ed25519 keypair for peer
        let mut csprng = OsRng;
        let peer_signing_key = SigningKey::generate(&mut csprng);
        let peer_pubkey = hex::encode(peer_signing_key.verifying_key().to_bytes());
        let peer_id = "test-device-uuid-1";

        db.add_trusted_device(TrustedDevice {
            device_id: peer_id.to_string(),
            device_name: "Test Peer".to_string(),
            pubkey: peer_pubkey.clone(),
            pinned_at: 1000,
            last_seen: Some(1000),
            is_revoked: false,
        })
        .unwrap();

        let server_id = "server-device-id";

        // 1. Create challenge
        let (nonce, _) = session_mgr.create_challenge(peer_id, &db).unwrap();
        assert_eq!(nonce.len(), 64);

        // 2. Replay window check: timestamp 2 minutes in past -> rejected
        let stale_timestamp = now_ms() - 120_000;
        let canonical_stale = format!(
            "nasend-lan-auth-v1:{}:{}:{}:{}",
            server_id, peer_id, nonce, stale_timestamp
        );
        let stale_sig = hex::encode(peer_signing_key.sign(canonical_stale.as_bytes()).to_bytes());
        assert!(session_mgr
            .verify_challenge(peer_id, stale_timestamp, &stale_sig, server_id, &db)
            .is_err());

        // Re-generate fresh challenge
        let (fresh_nonce, _) = session_mgr.create_challenge(peer_id, &db).unwrap();
        let now = now_ms();
        let canonical = format!(
            "nasend-lan-auth-v1:{}:{}:{}:{}",
            server_id, peer_id, fresh_nonce, now
        );
        let valid_sig = hex::encode(peer_signing_key.sign(canonical.as_bytes()).to_bytes());

        // 3. Valid challenge verification -> issues token
        let (token, expires_at) = session_mgr
            .verify_challenge(peer_id, now, &valid_sig, server_id, &db)
            .unwrap();
        assert!(!token.is_empty());
        assert!(expires_at > now);

        // 4. Replay attempt with same challenge fails (single-use)
        assert!(session_mgr
            .verify_challenge(peer_id, now, &valid_sig, server_id, &db)
            .is_err());

        // 5. Validate active session
        let validated_id = session_mgr.validate_session(&token, &db).unwrap();
        assert_eq!(validated_id, peer_id);

        // 6. Revocation: revoking device immediately invalidates session
        db.revoke_device(peer_id).unwrap();
        session_mgr.revoke_device_sessions(peer_id);
        assert!(session_mgr.validate_session(&token, &db).is_err());
    }
}
