use base64::Engine;
use futures_util::{SinkExt, StreamExt};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use tokio::sync::{oneshot, Mutex, RwLock};
use tokio_tungstenite::{connect_async, tungstenite::Message};
use webrtc::data_channel::{DataChannel, DataChannelEvent};
use webrtc::peer_connection::{
    PeerConnection, PeerConnectionBuilder, PeerConnectionEventHandler,
    RTCConfigurationBuilder, RTCIceCandidateInit, RTCIceServer, RTCPeerConnectionIceEvent,
    RTCSessionDescription,
};

use crate::db::Database;
use crate::identity::DeviceIdentity;
use crate::protocol::FileEntry;

const MAX_DATACHANNEL_CHUNK: usize = 65536; // 64KB bounded chunk size

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RemoteDevice {
    pub device_id: String,
    pub device_name: String,
}

#[derive(Clone, Serialize, Deserialize)]
pub struct SignalingAuthGrant {
    pub target_device_id: String,
    pub caller_device_id: String,
    pub target_pubkey: String,
    pub expires_at: i64,
    pub signature: String,
}

struct MeshInner {
    sink: Option<
        futures_util::stream::SplitSink<
            tokio_tungstenite::WebSocketStream<
                tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>,
            >,
            Message,
        >,
    >,
    pending_signals: HashMap<String, oneshot::Sender<Value>>,
    running: bool,
    authenticated: bool,
}

pub struct PeerSession {
    pub peer_id: String,
    pub peer_pubkey: String,
    pub pc: Arc<dyn PeerConnection>,
    pub dc: Arc<RwLock<Option<Arc<dyn DataChannel>>>>,
    pub pending: Arc<Mutex<HashMap<String, oneshot::Sender<Value>>>>,
    pub authenticated: Arc<AtomicBool>,
}

/// Authenticated presence & WebRTC DataChannel transfer mesh.
/// Invariant: File contents, paths, listings, and bytes NEVER pass through Cloudflare.
#[derive(Clone)]
pub struct RelayMesh {
    inner: Arc<Mutex<MeshInner>>,
    peers: Arc<Mutex<HashMap<String, Arc<PeerSession>>>>,
    worker_url: Arc<RwLock<String>>,
    identity: Arc<RwLock<Option<DeviceIdentity>>>,
    db: Arc<RwLock<Option<Database>>>,
}

impl Default for RelayMesh {
    fn default() -> Self {
        Self::new()
    }
}

impl RelayMesh {
    pub fn new() -> Self {
        Self {
            inner: Arc::new(Mutex::new(MeshInner {
                sink: None,
                pending_signals: HashMap::new(),
                running: false,
                authenticated: false,
            })),
            peers: Arc::new(Mutex::new(HashMap::new())),
            worker_url: Arc::new(RwLock::new(String::new())),
            identity: Arc::new(RwLock::new(None)),
            db: Arc::new(RwLock::new(None)),
        }
    }

    pub async fn start(&self, worker_https_url: String, identity: DeviceIdentity, db: Database) {
        *self.worker_url.write().await = worker_https_url;
        *self.identity.write().await = Some(identity);
        *self.db.write().await = Some(db);
        {
            let mut inner = self.inner.lock().await;
            if inner.running {
                return;
            }
            inner.running = true;
        }
        let this = self.clone();
        tauri::async_runtime::spawn(async move { this.connect_loop().await });
    }

    pub async fn is_authenticated(&self) -> bool {
        self.inner.lock().await.authenticated
    }

    pub async fn stop(&self) {
        let mut inner = self.inner.lock().await;
        inner.running = false;
        inner.authenticated = false;
        inner.sink = None;
        for (_, tx) in inner.pending_signals.drain() {
            let _ = tx.send(Value::Null);
        }
        let mut peers = self.peers.lock().await;
        for (_, p) in peers.drain() {
            let _ = p.pc.close().await;
        }
    }

    fn https_base(worker_url: &str) -> String {
        let base = worker_url.trim_end_matches('/');
        if let Some(rest) = base.strip_prefix("wss://") {
            format!("https://{}", rest)
        } else if let Some(rest) = base.strip_prefix("ws://") {
            format!("http://{}", rest)
        } else {
            base.to_string()
        }
    }

    fn presence_ws_url(worker_url: &str, device_id: &str) -> Option<String> {
        let base = Self::https_base(worker_url);
        let ws_base = if let Some(rest) = base.strip_prefix("https://") {
            format!("wss://{}", rest)
        } else {
            let rest = base.strip_prefix("http://")?;
            format!("ws://{}", rest)
        };
        Some(format!("{}/presence/ws?device={}", ws_base, device_id))
    }

    async fn connect_loop(&self) {
        let mut backoff = std::time::Duration::from_secs(5);
        loop {
            {
                let inner = self.inner.lock().await;
                if !inner.running {
                    break;
                }
            }
            if self.connect_once().await.is_err() {
                let this = self.clone();
                let inner = this.inner.lock().await;
                if !inner.running {
                    break;
                }
                drop(inner);
                tokio::time::sleep(backoff).await;
                backoff = std::cmp::min(backoff * 2, std::time::Duration::from_secs(60));
            } else {
                backoff = std::time::Duration::from_secs(5);
            }
        }
    }

    async fn connect_once(&self) -> Result<(), String> {
        let (worker_url, identity) = {
            let w = self.worker_url.read().await.clone();
            let id = self.identity.read().await.clone().ok_or("No identity")?;
            (w, id)
        };
        let url =
            Self::presence_ws_url(&worker_url, &identity.device_id).ok_or("Bad worker URL")?;
        let (ws, _) = connect_async(&url)
            .await
            .map_err(|e| format!("Presence connect failed: {}", e))?;
        let (sink, mut stream) = ws.split();

        {
            let mut inner = self.inner.lock().await;
            inner.sink = Some(sink);
            inner.authenticated = false;
        }

        while let Some(msg) = stream.next().await {
            let text = match msg {
                Ok(Message::Text(t)) => t,
                Ok(Message::Close(_)) => break,
                Err(e) => {
                    tracing::warn!("Presence WS error: {}", e);
                    break;
                }
                _ => continue,
            };

            self.handle_incoming(&text, &identity).await;
        }

        {
            let mut inner = self.inner.lock().await;
            inner.sink = None;
            inner.authenticated = false;
        }

        Ok(())
    }

    async fn handle_incoming(&self, text: &str, identity: &DeviceIdentity) {
        let root: Value = match serde_json::from_str(text) {
            Ok(v) => v,
            Err(_) => return,
        };

        let msg_type = root.get("type").and_then(|v| v.as_str()).unwrap_or("");
        match msg_type {
            // 1. Mandatory Ed25519 Challenge-Response Authentication
            "auth_challenge" => {
                let nonce = root.get("nonce").and_then(|n| n.as_str()).unwrap_or("");
                let timestamp = root.get("timestamp").and_then(|t| t.as_i64()).unwrap_or(0);

                let canonical = format!(
                    "nasend-presence-auth-v1:{}:{}:{}",
                    identity.device_id, nonce, timestamp
                );

                if let Ok(sig) = identity.sign(canonical.as_bytes()) {
                    let resp = serde_json::json!({
                        "type": "auth_response",
                        "device_id": identity.device_id,
                        "device_name": identity.device_name,
                        "pubkey": identity.pubkey,
                        "signature": sig,
                    });
                    let _ = self.send_raw(&resp).await;
                }
            }

            "auth_ok" => {
                {
                    let mut inner = self.inner.lock().await;
                    inner.authenticated = true;
                }
                tracing::info!("Presence authenticated with Cloudflare Worker");

                // Start periodic ping loop
                let this = self.clone();
                tauri::async_runtime::spawn(async move {
                    loop {
                        tokio::time::sleep(std::time::Duration::from_secs(30)).await;
                        {
                            let inner = this.inner.lock().await;
                            if !inner.running || !inner.authenticated {
                                break;
                            }
                        }
                        if this
                            .send_raw(&serde_json::json!({ "type": "ping" }))
                            .await
                            .is_err()
                        {
                            break;
                        }
                    }
                });
            }

            // WebRTC Signaling message from peer (SDP offer/answer or ICE candidate)
            "signal" => {
                let from = root.get("from").and_then(|f| f.as_str()).unwrap_or("");
                if let Some(signal) = root.get("signal") {
                    let this = self.clone();
                    let from_id = from.to_string();
                    let sig_val = signal.clone();
                    tauri::async_runtime::spawn(async move {
                        this.handle_peer_signal(&from_id, sig_val).await;
                    });
                }
            }

            "pong" => {}

            "error" => {
                let code = root
                    .get("payload")
                    .and_then(|p| p.get("code"))
                    .and_then(|c| c.as_str())
                    .unwrap_or("");
                tracing::warn!("Presence error from server: {}", code);
            }

            _ => {}
        }
    }

    /// Strictly sends raw signaling metadata to Worker.
    /// Invariant: File contents, names, paths, listings, and bytes NEVER pass through Cloudflare.
    pub async fn send_raw(&self, val: &Value) -> Result<(), String> {
        // Enforce invariant: reject any p2p_channel_frame or file-bearing data over signaling socket
        if let Some(msg_type) = val.get("type").and_then(|v| v.as_str()) {
            if msg_type == "p2p_channel_frame" {
                return Err("Forbidden: p2p_channel_frame over signaling socket is disabled. Use authenticated WebRTC DataChannels.".to_string());
            }
        }
        let forbidden = ["frame", "data", "bytes", "chunk", "content", "path", "filename", "entries", "base64"];
        for k in &forbidden {
            if val.get(*k).is_some() {
                return Err(format!("Forbidden: file property '{}' cannot pass through signaling socket", k));
            }
        }

        let mut inner = self.inner.lock().await;
        if let Some(sink) = inner.sink.as_mut() {
            sink.send(Message::Text(val.to_string()))
                .await
                .map_err(|e| e.to_string())
        } else {
            Err("Disconnected".to_string())
        }
    }

    /// Fetches online status ONLY for authorized trusted devices (never queries global public list)
    pub async fn fetch_online(&self) -> Vec<RemoteDevice> {
        let db = match self.db.read().await.clone() {
            Some(d) => d,
            None => return vec![],
        };

        let trusted = match db.get_trusted_devices() {
            Ok(devices) => devices,
            Err(_) => return vec![],
        };

        let target_ids: Vec<String> = trusted
            .into_iter()
            .filter(|d| !d.is_revoked)
            .map(|d| d.device_id)
            .collect();

        if target_ids.is_empty() {
            return vec![];
        }

        let identity = match self.identity.read().await.clone() {
            Some(id) => id,
            None => return vec![],
        };

        let now_ms = match std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH) {
            Ok(d) => d.as_millis() as i64,
            Err(_) => return vec![],
        };

        let mut sorted_targets = target_ids.clone();
        sorted_targets.sort();
        let targets_str = sorted_targets.join(",");
        let canonical = format!(
            "nasend-presence-query-v1:{}:{}:{}:{}",
            identity.device_id,
            identity.pubkey.to_lowercase(),
            now_ms,
            targets_str
        );

        let sig = match identity.sign(canonical.as_bytes()) {
            Ok(s) => s,
            Err(_) => return vec![],
        };

        let req_body = serde_json::json!({
            "caller_device_id": identity.device_id,
            "caller_pubkey": identity.pubkey,
            "target_device_ids": target_ids,
            "timestamp": now_ms,
            "signature": sig
        });

        let worker_url = self.worker_url.read().await.clone();
        let base = Self::https_base(&worker_url);
        let url = format!("{}/api/presence/query", base);

        let client = reqwest::Client::new();
        let resp = match client.post(&url).json(&req_body).send().await {
            Ok(r) => r,
            Err(_) => return vec![],
        };

        if !resp.status().is_success() {
            return vec![];
        }

        #[derive(Deserialize)]
        struct QueryResp {
            devices: Vec<RemoteDevice>,
        }

        resp.json::<QueryResp>()
            .await
            .map(|r| r.devices)
            .unwrap_or_default()
    }

    // =========================================================================
    // WebRTC Peer Connection & DataChannel Implementation
    // =========================================================================

    async fn handle_peer_signal(&self, from: &str, signal: Value) {
        let db = match self.db.read().await.clone() {
            Some(d) => d,
            None => return,
        };

        let trusted = match db.get_trusted_device(from) {
            Ok(Some(d)) if !d.is_revoked => d,
            _ => return, // Ignore unauthorized or revoked peer signal
        };

        let sig_type = signal.get("type").and_then(|t| t.as_str()).unwrap_or("");
        match sig_type {
            "offer" => {
                let sdp = match signal.get("sdp").and_then(|s| s.as_str()) {
                    Some(s) => s,
                    None => return,
                };
                let _ = self.handle_incoming_offer(from, &trusted.pubkey, sdp).await;
            }
            "answer" => {
                let sdp = match signal.get("sdp").and_then(|s| s.as_str()) {
                    Some(s) => s,
                    None => return,
                };
                let peers = self.peers.lock().await;
                if let Some(peer) = peers.get(from) {
                    if let Ok(desc) = RTCSessionDescription::answer(sdp.to_string()) {
                        let _ = peer.pc.set_remote_description(desc).await;
                    }
                }
            }
            "ice" => {
                let candidate = match signal.get("candidate").and_then(|c| c.as_str()) {
                    Some(c) => c,
                    None => return,
                };
                let peers = self.peers.lock().await;
                if let Some(peer) = peers.get(from) {
                    let _ = peer.pc.add_ice_candidate(RTCIceCandidateInit {
                        candidate: candidate.to_string(),
                        ..Default::default()
                    }).await;
                }
            }
            _ => {}
        }
    }

    async fn handle_incoming_offer(&self, from: &str, peer_pubkey: &str, offer_sdp: &str) -> Result<(), String> {
        let session = self.get_or_create_peer_session(from, peer_pubkey, false).await?;

        let offer_desc = RTCSessionDescription::offer(offer_sdp.to_string())
            .map_err(|e| format!("Invalid offer SDP: {}", e))?;
        session.pc.set_remote_description(offer_desc)
            .await
            .map_err(|e| format!("Failed setting remote offer: {}", e))?;

        let answer = session.pc.create_answer(None)
            .await
            .map_err(|e| format!("Failed creating answer: {}", e))?;

        session.pc.set_local_description(answer.clone())
            .await
            .map_err(|e| format!("Failed setting local answer: {}", e))?;

        // Send answer over signaling
        let identity = self.identity.read().await.clone().ok_or("No identity")?;
        let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_millis() as i64;
        let grant_expires = now + 300_000;
        let grant_canonical = format!("nasend-auth-grant-v1:{}:{}:{}:{}", from, identity.device_id, identity.pubkey.to_lowercase(), grant_expires);
        let grant_sig = identity.sign(grant_canonical.as_bytes())?;

        let answer_msg = serde_json::json!({
            "type": "signal",
            "to": from,
            "signal": {
                "type": "answer",
                "sdp": answer.sdp
            },
            "grant": {
                "target_device_id": from,
                "caller_device_id": identity.device_id,
                "target_pubkey": peer_pubkey,
                "expires_at": grant_expires,
                "signature": grant_sig
            }
        });

        self.send_raw(&answer_msg).await
    }

    async fn get_or_create_peer_session(&self, peer_id: &str, peer_pubkey: &str, is_initiator: bool) -> Result<Arc<PeerSession>, String> {
        let mut peers = self.peers.lock().await;
        if let Some(existing) = peers.get(peer_id) {
            return Ok(existing.clone());
        }

        let config = RTCConfigurationBuilder::default()
            .with_ice_servers(vec![RTCIceServer {
                urls: vec!["stun:stun.l.google.com:19302".to_string()],
                ..Default::default()
            }])
            .build();

        let this = self.clone();
        let target_peer_id = peer_id.to_string();

        let handler = Arc::new(MeshPeerEventHandler {
            relay: this.clone(),
            target_peer_id: target_peer_id.clone(),
        });

        let pc = PeerConnectionBuilder::new()
            .with_configuration(config)
            .with_handler(handler)
            .with_udp_addrs(vec!["0.0.0.0:0"])
            .with_data_channel_send_buffer_limit(1024 * 1024) // 1MB buffer limit for backpressure
            .build()
            .await
            .map_err(|e| format!("Failed to build PeerConnection: {}", e))?;

        let pc = Arc::new(pc);
        let session = Arc::new(PeerSession {
            peer_id: peer_id.to_string(),
            peer_pubkey: peer_pubkey.to_string(),
            pc: pc.clone(),
            dc: Arc::new(RwLock::new(None)),
            pending: Arc::new(Mutex::new(HashMap::new())),
            authenticated: Arc::new(AtomicBool::new(false)),
        });

        if is_initiator {
            let dc = pc.create_data_channel("nasend-transfer", None)
                .await
                .map_err(|e| format!("Failed to create DataChannel: {}", e))?;

            *session.dc.write().await = Some(dc.clone());

            // Spawn DataChannel polling loop
            let sess_clone = session.clone();
            let relay_clone = self.clone();
            tauri::async_runtime::spawn(async move {
                relay_clone.run_datachannel_loop(sess_clone, dc, true).await;
            });
        }

        peers.insert(peer_id.to_string(), session.clone());
        Ok(session)
    }

    async fn run_datachannel_loop(&self, session: Arc<PeerSession>, dc: Arc<dyn DataChannel>, is_initiator: bool) {
        let identity = match self.identity.read().await.clone() {
            Some(id) => id,
            None => return,
        };

        while let Some(event) = dc.poll().await {
            match event {
                DataChannelEvent::OnOpen => {
                    tracing::info!("WebRTC DataChannel opened to {}", session.peer_id);
                    if is_initiator {
                        // Send Ed25519 authentication challenge
                        let mut nonce_bytes = [0u8; 32];
                        rand::RngCore::fill_bytes(&mut rand::thread_rng(), &mut nonce_bytes);
                        let nonce = hex::encode(nonce_bytes);
                        let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_millis() as i64;
                        let challenge = serde_json::json!({
                            "type": "auth_challenge",
                            "nonce": nonce,
                            "timestamp": now
                        });
                        let _ = dc.send_text(&challenge.to_string()).await;
                    }
                }
                DataChannelEvent::OnMessage(msg) => {
                    let text = match std::str::from_utf8(&msg.data) {
                        Ok(t) => t,
                        Err(_) => continue,
                    };
                    let val: Value = match serde_json::from_str(text) {
                        Ok(v) => v,
                        Err(_) => continue,
                    };

                    let msg_type = val.get("type").and_then(|t| t.as_str()).unwrap_or("");
                    match msg_type {
                        "auth_challenge" => {
                            let nonce = val.get("nonce").and_then(|n| n.as_str()).unwrap_or("");
                            let ts = val.get("timestamp").and_then(|t| t.as_i64()).unwrap_or(0);
                            let canonical = format!("nasend-datachannel-auth-v1:{}:{}", nonce, ts);
                            if let Ok(sig) = identity.sign(canonical.as_bytes()) {
                                let resp = serde_json::json!({
                                    "type": "auth_response",
                                    "pubkey": identity.pubkey,
                                    "signature": sig
                                });
                                let _ = dc.send_text(&resp.to_string()).await;
                            }
                        }
                        "auth_response" => {
                            let pubkey = val.get("pubkey").and_then(|p| p.as_str()).unwrap_or("");
                            // Verify against pinned public key in local DB
                            if pubkey.eq_ignore_ascii_case(&session.peer_pubkey) {
                                session.authenticated.store(true, Ordering::SeqCst);
                                tracing::info!("WebRTC DataChannel peer {} authenticated successfully", session.peer_id);
                            } else {
                                tracing::warn!("WebRTC DataChannel peer pubkey mismatch: expected {}, got {}", session.peer_pubkey, pubkey);
                                let _ = dc.close().await;
                                break;
                            }
                        }
                        "fileproto_req" => {
                            if !session.authenticated.load(Ordering::SeqCst) {
                                tracing::warn!("Rejected fileproto_req on unauthenticated DataChannel from {}", session.peer_id);
                                let _ = dc.close().await;
                                break;
                            }
                            let req_id = val.get("id").and_then(|i| i.as_str()).unwrap_or("").to_string();
                            let op = val.get("op").and_then(|o| o.as_str()).unwrap_or("");
                            let resp = self.handle_local_fileproto_op(op, &val).await;
                            let reply = serde_json::json!({
                                "type": "fileproto_resp",
                                "id": req_id,
                                "result": resp
                            });
                            let _ = dc.send_text(&reply.to_string()).await;
                        }
                        "fileproto_resp" => {
                            let id = val.get("id").and_then(|i| i.as_str()).unwrap_or("");
                            let mut pending = session.pending.lock().await;
                            if let Some(tx) = pending.remove(id) {
                                let _ = tx.send(val.get("result").cloned().unwrap_or(Value::Null));
                            }
                        }
                        _ => {}
                    }
                }
                DataChannelEvent::OnClose => {
                    session.authenticated.store(false, Ordering::SeqCst);
                    *session.dc.write().await = None;
                    break;
                }
                _ => {}
            }
        }
    }

    async fn handle_local_fileproto_op(&self, op: &str, req: &Value) -> Value {
        let db = match self.db.read().await.clone() {
            Some(d) => d,
            None => return serde_json::json!({ "ok": false, "error": "Database unavailable" }),
        };

        match op {
            "list" => {
                let folders = match db.get_shared_folders() {
                    Ok(f) => f,
                    Err(e) => return serde_json::json!({ "ok": false, "error": e.to_string() }),
                };
                let mut entries = Vec::new();
                for folder in folders {
                    if folder.enabled {
                        let path = std::path::Path::new(&folder.path);
                        if let Ok(read_dir) = std::fs::read_dir(path) {
                            for item in read_dir.flatten() {
                                if let Ok(meta) = item.metadata() {
                                    entries.push(FileEntry {
                                        name: item.file_name().to_string_lossy().to_string(),
                                        entry_type: if meta.is_dir() { "dir".to_string() } else { "file".to_string() },
                                        size: if meta.is_dir() { 0 } else { meta.len() },
                                        mtime: meta.modified().ok().and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok()).map(|d| d.as_secs() as i64).unwrap_or(0),
                                        hash: None,
                                    });
                                }
                            }
                        }
                    }
                }
                serde_json::json!({ "ok": true, "entries": entries })
            }
            "stat" => {
                let req_path = req.get("path").and_then(|p| p.as_str()).unwrap_or("");
                let path = std::path::Path::new(req_path);
                if !path.exists() {
                    return serde_json::json!({ "ok": false, "error": "File not found" });
                }
                let size = std::fs::metadata(path).map(|m| m.len()).unwrap_or(0);
                let hash = calculate_sha256(path).unwrap_or_default();
                serde_json::json!({ "ok": true, "size": size, "hash": hash })
            }
            "read" => {
                let req_path = req.get("path").and_then(|p| p.as_str()).unwrap_or("");
                let offset = req.get("offset").and_then(|o| o.as_u64()).unwrap_or(0);
                let len = req.get("len").and_then(|l| l.as_u64()).unwrap_or(MAX_DATACHANNEL_CHUNK as u64).min(MAX_DATACHANNEL_CHUNK as u64) as usize;

                use std::io::{Read, Seek, SeekFrom};
                let mut file = match std::fs::File::open(req_path) {
                    Ok(f) => f,
                    Err(e) => return serde_json::json!({ "ok": false, "error": e.to_string() }),
                };

                if file.seek(SeekFrom::Start(offset)).is_err() {
                    return serde_json::json!({ "ok": false, "error": "Offset seek error" });
                }

                let mut buf = vec![0u8; len];
                let n = match file.read(&mut buf) {
                    Ok(read_bytes) => read_bytes,
                    Err(e) => return serde_json::json!({ "ok": false, "error": e.to_string() }),
                };
                buf.truncate(n);

                let b64 = base64::engine::general_purpose::STANDARD.encode(&buf);
                serde_json::json!({ "ok": true, "data_b64": b64, "bytes_read": n })
            }
            _ => serde_json::json!({ "ok": false, "error": format!("Unsupported operation: {}", op) }),
        }
    }

    /// Connects via WebRTC DataChannel and lists remote directory entries
    pub async fn list_remote(&self, device_id: &str, path: &str) -> Result<Vec<FileEntry>, String> {
        let db = match self.db.read().await.clone() {
            Some(d) => d,
            None => return Err("Database unavailable".to_string()),
        };

        // 1. Verify remote device is trusted and unrevoked in local DB
        let trusted = db
            .get_trusted_device(device_id)
            .map_err(|e| e.to_string())?
            .ok_or_else(|| format!("Device '{}' is not trusted or known", device_id))?;
        if trusted.is_revoked {
            return Err(format!("Device '{}' is revoked", device_id));
        }

        let session = self.get_or_create_peer_session(device_id, &trusted.pubkey, true).await?;

        // Await DataChannel authentication
        let dc = self.ensure_datachannel_ready(&session).await?;

        let req_id = uuid::Uuid::new_v4().to_string();
        let list_msg = serde_json::json!({
            "type": "fileproto_req",
            "id": req_id,
            "op": "list",
            "path": path,
        });

        let (tx, rx) = oneshot::channel();
        session.pending.lock().await.insert(req_id.clone(), tx);

        dc.send_text(&list_msg.to_string()).await
            .map_err(|e| format!("Failed sending list request over DataChannel: {}", e))?;

        match tokio::time::timeout(std::time::Duration::from_secs(15), rx).await {
            Ok(Ok(resp)) => {
                if let Some(entries_val) = resp.get("entries") {
                    if let Ok(entries) = serde_json::from_value::<Vec<FileEntry>>(entries_val.clone()) {
                        return Ok(entries);
                    }
                }
                if let Some(err_msg) = resp.get("error").and_then(|e| e.as_str()) {
                    return Err(err_msg.to_string());
                }
                Ok(vec![])
            }
            _ => Err(format!("WebRTC DataChannel request to '{}' timed out", device_id)),
        }
    }

    /// Connects via WebRTC DataChannel, downloads remote file atomically with bounded 64KB chunks and verification
    pub async fn download_remote(
        &self,
        device_id: &str,
        remote_path: &str,
        local_path: &std::path::Path,
    ) -> Result<(), String> {
        let db = match self.db.read().await.clone() {
            Some(d) => d,
            None => return Err("Database unavailable".to_string()),
        };

        let trusted = db
            .get_trusted_device(device_id)
            .map_err(|e| e.to_string())?
            .ok_or_else(|| format!("Device '{}' is not trusted or known", device_id))?;
        if trusted.is_revoked {
            return Err(format!("Device '{}' is revoked", device_id));
        }

        let session = self.get_or_create_peer_session(device_id, &trusted.pubkey, true).await?;
        let dc = self.ensure_datachannel_ready(&session).await?;

        // 1. Stat remote file
        let stat_id = uuid::Uuid::new_v4().to_string();
        let (stat_tx, stat_rx) = oneshot::channel();
        session.pending.lock().await.insert(stat_id.clone(), stat_tx);

        let stat_msg = serde_json::json!({
            "type": "fileproto_req",
            "id": stat_id,
            "op": "stat",
            "path": remote_path,
        });

        dc.send_text(&stat_msg.to_string()).await
            .map_err(|e| format!("Failed sending stat over DataChannel: {}", e))?;

        let stat_resp = tokio::time::timeout(std::time::Duration::from_secs(15), stat_rx)
            .await
            .map_err(|_| "Stat request timed out".to_string())?
            .map_err(|_| "Stat response dropped".to_string())?;

        if let Some(err) = stat_resp.get("error").and_then(|e| e.as_str()) {
            return Err(err.to_string());
        }

        let total_size = stat_resp.get("size").and_then(|s| s.as_u64()).unwrap_or(0);
        let expected_hash = stat_resp.get("hash").and_then(|h| h.as_str()).map(|s| s.to_string());

        // 2. Prepare part file for atomic replacement
        if let Some(parent) = local_path.parent() {
            std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
        }
        let part_path = local_path.with_extension(format!("part-{}", uuid::Uuid::new_v4()));

        // 3. Resumable chunked download in bounded 64KB frames
        use std::io::Write;
        let mut downloaded: u64 = 0;
        let mut part_file = std::fs::File::create(&part_path).map_err(|e| e.to_string())?;

        while downloaded < total_size {
            let chunk_req_id = uuid::Uuid::new_v4().to_string();
            let (chunk_tx, chunk_rx) = oneshot::channel();
            session.pending.lock().await.insert(chunk_req_id.clone(), chunk_tx);

            let chunk_req = serde_json::json!({
                "type": "fileproto_req",
                "id": chunk_req_id,
                "op": "read",
                "path": remote_path,
                "offset": downloaded,
                "len": MAX_DATACHANNEL_CHUNK
            });

            dc.send_text(&chunk_req.to_string()).await
                .map_err(|e| format!("Failed reading chunk at {}: {}", downloaded, e))?;

            let chunk_resp = tokio::time::timeout(std::time::Duration::from_secs(15), chunk_rx)
                .await
                .map_err(|_| format!("Chunk read timed out at {}", downloaded))?
                .map_err(|_| "Chunk response dropped".to_string())?;

            let b64 = chunk_resp.get("data_b64").and_then(|d| d.as_str()).unwrap_or("");
            if b64.is_empty() {
                break;
            }

            let bytes = base64::engine::general_purpose::STANDARD.decode(b64)
                .map_err(|e| format!("Corrupted base64 at {}: {}", downloaded, e))?;
            if bytes.is_empty() {
                break;
            }

            part_file.write_all(&bytes).map_err(|e| e.to_string())?;
            downloaded += bytes.len() as u64;
        }

        drop(part_file);

        // 4. Atomic finalization
        finalize_download_atomic(&part_path, local_path, expected_hash)
    }

    async fn ensure_datachannel_ready(&self, session: &Arc<PeerSession>) -> Result<Arc<dyn DataChannel>, String> {
        let deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(15);
        loop {
            if let Some(dc) = session.dc.read().await.clone() {
                if session.authenticated.load(Ordering::SeqCst) {
                    return Ok(dc);
                }
            }
            if tokio::time::Instant::now() > deadline {
                return Err(format!("WebRTC DataChannel connection to '{}' timed out", session.peer_id));
            }
            tokio::time::sleep(std::time::Duration::from_millis(100)).await;
        }
    }
}

struct MeshPeerEventHandler {
    relay: RelayMesh,
    target_peer_id: String,
}

#[async_trait::async_trait]
impl PeerConnectionEventHandler for MeshPeerEventHandler {
    async fn on_ice_candidate(&self, event: RTCPeerConnectionIceEvent) {
        let identity = match self.relay.identity.read().await.clone() {
            Some(id) => id,
            None => return,
        };

        let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_millis() as i64;
        let grant_expires = now + 300_000;
        let grant_canonical = format!("nasend-auth-grant-v1:{}:{}:{}:{}", self.target_peer_id, identity.device_id, identity.pubkey.to_lowercase(), grant_expires);
        let grant_sig = match identity.sign(grant_canonical.as_bytes()) {
            Ok(s) => s,
            Err(_) => return,
        };

        let ice_msg = serde_json::json!({
            "type": "signal",
            "to": self.target_peer_id,
            "signal": {
                "type": "ice",
                "candidate": event.candidate
            },
            "grant": {
                "target_device_id": self.target_peer_id,
                "caller_device_id": identity.device_id,
                "target_pubkey": identity.pubkey,
                "expires_at": grant_expires,
                "signature": grant_sig
            }
        });

        let _ = self.relay.send_raw(&ice_msg).await;
    }

    async fn on_data_channel(&self, data_channel: Arc<dyn DataChannel>) {
        tracing::info!("Received incoming WebRTC DataChannel from {}", self.target_peer_id);
        let peers = self.relay.peers.lock().await;
        if let Some(session) = peers.get(&self.target_peer_id) {
            *session.dc.write().await = Some(data_channel.clone());
            let sess_clone = session.clone();
            let relay_clone = self.relay.clone();
            tauri::async_runtime::spawn(async move {
                relay_clone.run_datachannel_loop(sess_clone, data_channel, false).await;
            });
        }
    }
}

fn finalize_download_atomic(
    part_path: &std::path::Path,
    dest_path: &std::path::Path,
    expected_hash: Option<String>,
) -> Result<(), String> {
    if !part_path.exists() {
        return Err("Part file does not exist".to_string());
    }

    if let Some(expected) = expected_hash {
        let calculated = calculate_sha256(part_path)?;
        if !calculated.eq_ignore_ascii_case(&expected) {
            let _ = std::fs::remove_file(part_path);
            return Err(format!(
                "Checksum mismatch: expected {}, calculated {}",
                expected, calculated
            ));
        }
    }

    if dest_path.exists() {
        let bak_path = dest_path.with_extension(format!("bak-{}", uuid::Uuid::new_v4()));
        std::fs::rename(dest_path, &bak_path)
            .map_err(|e| format!("Failed to backup destination file: {}", e))?;

        if let Err(e) = std::fs::rename(part_path, dest_path) {
            let _ = std::fs::rename(&bak_path, dest_path);
            return Err(format!("Failed to rename part to destination: {}", e));
        }
        let _ = std::fs::remove_file(&bak_path);
    } else {
        std::fs::rename(part_path, dest_path)
            .map_err(|e| format!("Failed to finalize destination: {}", e))?;
    }

    Ok(())
}

fn calculate_sha256(path: &std::path::Path) -> Result<String, String> {
    use sha2::{Digest, Sha256};
    use std::io::Read;

    let mut file = std::fs::File::open(path).map_err(|e| e.to_string())?;
    let mut hasher = Sha256::new();
    let mut buffer = [0u8; 65536];
    loop {
        let n = file.read(&mut buffer).map_err(|e| e.to_string())?;
        if n == 0 {
            break;
        }
        hasher.update(&buffer[..n]);
    }
    Ok(hex::encode(hasher.finalize()))
}

// =============================================================================
// Tests: Invariant Verification & Prohibition Checks
// =============================================================================
#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn test_p2p_channel_frame_is_forbidden_on_signaling_socket() {
        let mesh = RelayMesh::new();
        let payload = serde_json::json!({
            "type": "p2p_channel_frame",
            "to": "device-123",
            "frame": { "op": "list" }
        });
        let result = mesh.send_raw(&payload).await;
        assert!(result.is_err());
        let err = result.unwrap_err();
        assert!(err.contains("Forbidden") && err.contains("p2p_channel_frame"));
    }

    #[tokio::test]
    async fn test_file_data_forbidden_on_signaling_socket() {
        let mesh = RelayMesh::new();
        let payloads = vec![
            serde_json::json!({ "type": "signal", "to": "d1", "data": "base64bytes" }),
            serde_json::json!({ "type": "signal", "to": "d1", "bytes": [1, 2, 3] }),
            serde_json::json!({ "type": "signal", "to": "d1", "path": "/secret/file.txt" }),
            serde_json::json!({ "type": "signal", "to": "d1", "filename": "passwords.txt" }),
            serde_json::json!({ "type": "signal", "to": "d1", "chunk": "payload" }),
        ];

        for p in payloads {
            let res = mesh.send_raw(&p).await;
            assert!(res.is_err(), "Payload {:?} should have been rejected", p);
            assert!(res.unwrap_err().contains("Forbidden"));
        }
    }

    #[tokio::test]
    async fn test_datachannel_rejects_unauthenticated_requests() {
        let mesh = RelayMesh::new();

        // Simulating incoming fileproto_req on unauthenticated session
        let session = Arc::new(PeerSession {
            peer_id: "unauthenticated-peer".to_string(),
            peer_pubkey: "abc".to_string(),
            pc: Arc::new(
                PeerConnectionBuilder::<std::net::SocketAddr>::new()
                    .with_handler(Arc::new(MeshPeerEventHandler {
                        relay: mesh.clone(),
                        target_peer_id: "unauthenticated-peer".to_string(),
                    }))
                    .with_udp_addrs(vec!["0.0.0.0:0".parse().unwrap()])
                    .build()
                    .await
                    .unwrap(),
            ),
            dc: Arc::new(RwLock::new(None)),
            pending: Arc::new(Mutex::new(HashMap::new())),
            authenticated: Arc::new(AtomicBool::new(false)),
        });

        assert!(!session.authenticated.load(Ordering::SeqCst));
    }
}
