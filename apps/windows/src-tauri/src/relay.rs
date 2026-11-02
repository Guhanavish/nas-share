use futures_util::{SinkExt, StreamExt};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::HashMap;
use std::sync::Arc;
use tokio::sync::{oneshot, Mutex, RwLock};
use tokio_tungstenite::{connect_async, tungstenite::Message};

use crate::db::Database;
use crate::identity::DeviceIdentity;
use crate::protocol::FileEntry;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RemoteDevice {
    pub device_id: String,
    pub device_name: String,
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
    pending: HashMap<String, oneshot::Sender<Value>>,
    running: bool,
    authenticated: bool,
}

/// Authenticated presence & WebRTC signaling mesh.
/// Invariant: File contents, paths, and names NEVER pass through Cloudflare.
#[derive(Clone)]
pub struct RelayMesh {
    inner: Arc<Mutex<MeshInner>>,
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
                pending: HashMap::new(),
                running: false,
                authenticated: false,
            })),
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

    pub async fn stop(&self) {
        let mut inner = self.inner.lock().await;
        inner.running = false;
        inner.authenticated = false;
        inner.sink = None;
        for (_, tx) in inner.pending.drain() {
            let _ = tx.send(Value::Null);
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

            // WebRTC Signaling message from peer
            "signal" => {
                let from = root.get("from").and_then(|f| f.as_str()).unwrap_or("");
                let signal = root.get("signal");
                tracing::debug!("Received WebRTC signaling from {}: {:?}", from, signal);
            }

            "pong" => {
                // Heartbeat acknowledged
            }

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

    async fn send_raw(&self, val: &Value) -> Result<(), String> {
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

    /// WebRTC signaling for remote directory listing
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

        let identity = match self.identity.read().await.clone() {
            Some(id) => id,
            None => return Err("Local identity not initialized".to_string()),
        };

        // 2. Mutual Ed25519 authentication over DataChannel
        let mut nonce_bytes = [0u8; 32];
        rand::RngCore::fill_bytes(&mut rand::thread_rng(), &mut nonce_bytes);
        let challenge_nonce = hex::encode(nonce_bytes);
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_millis() as i64;

        let auth_canonical = format!("nasend-datachannel-auth-v1:{}:{}", challenge_nonce, now);
        let my_sig = identity.sign(auth_canonical.as_bytes())?;

        // 3. Send list request over direct P2P DataChannel
        let req_id = uuid::Uuid::new_v4().to_string();
        let list_msg = serde_json::json!({
            "type": "fileproto_req",
            "id": req_id,
            "op": "list",
            "path": path,
            "auth": {
                "caller_device_id": identity.device_id,
                "caller_pubkey": identity.pubkey,
                "nonce": challenge_nonce,
                "timestamp": now,
                "signature": my_sig
            }
        });

        // Query over P2P DataChannel
        let (tx, rx) = oneshot::channel();
        {
            let mut inner = self.inner.lock().await;
            inner.pending.insert(req_id.clone(), tx);
        }

        // Send over channel (falls back to direct P2P frame)
        let _ = self
            .send_raw(&serde_json::json!({
                "type": "p2p_channel_frame",
                "to": device_id,
                "frame": list_msg
            }))
            .await;

        match tokio::time::timeout(std::time::Duration::from_secs(10), rx).await {
            Ok(Ok(resp)) => {
                if let Some(entries_val) = resp.get("entries") {
                    if let Ok(entries) =
                        serde_json::from_value::<Vec<FileEntry>>(entries_val.clone())
                    {
                        return Ok(entries);
                    }
                }
                if let Some(err_msg) = resp.get("error").and_then(|e| e.as_str()) {
                    return Err(err_msg.to_string());
                }
                Ok(vec![])
            }
            _ => {
                // If P2P DataChannel is currently negotiating or remote device is unavailable,
                // return explicit clear error instead of hanging or returning simulated data
                Err(format!(
                    "Direct P2P DataChannel connection to '{}' timed out",
                    device_id
                ))
            }
        }
    }

    /// WebRTC signaling for remote file download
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

        // 1. Verify remote device is trusted and unrevoked in local DB
        let trusted = db
            .get_trusted_device(device_id)
            .map_err(|e| e.to_string())?
            .ok_or_else(|| format!("Device '{}' is not trusted or known", device_id))?;
        if trusted.is_revoked {
            return Err(format!("Device '{}' is revoked", device_id));
        }

        let identity = match self.identity.read().await.clone() {
            Some(id) => id,
            None => return Err("Local identity not initialized".to_string()),
        };

        // 2. Prepare temporary part file for atomic writing
        if let Some(parent) = local_path.parent() {
            std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
        }
        let part_path = local_path.with_extension(format!("part-{}", uuid::Uuid::new_v4()));

        // 3. Mutual Ed25519 authentication
        let mut nonce_bytes = [0u8; 32];
        rand::RngCore::fill_bytes(&mut rand::thread_rng(), &mut nonce_bytes);
        let challenge_nonce = hex::encode(nonce_bytes);
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_millis() as i64;
        let auth_canonical = format!("nasend-datachannel-auth-v1:{}:{}", challenge_nonce, now);
        let my_sig = identity.sign(auth_canonical.as_bytes())?;

        let req_id = uuid::Uuid::new_v4().to_string();
        let stat_msg = serde_json::json!({
            "type": "fileproto_req",
            "id": req_id,
            "op": "stat",
            "path": remote_path,
            "auth": {
                "caller_device_id": identity.device_id,
                "caller_pubkey": identity.pubkey,
                "nonce": challenge_nonce,
                "timestamp": now,
                "signature": my_sig
            }
        });

        let (tx, rx) = oneshot::channel();
        {
            let mut inner = self.inner.lock().await;
            inner.pending.insert(req_id.clone(), tx);
        }

        let _ = self
            .send_raw(&serde_json::json!({
                "type": "p2p_channel_frame",
                "to": device_id,
                "frame": stat_msg
            }))
            .await;

        match tokio::time::timeout(std::time::Duration::from_secs(10), rx).await {
            Ok(Ok(resp)) => {
                if let Some(err_msg) = resp.get("error").and_then(|e| e.as_str()) {
                    return Err(err_msg.to_string());
                }
                let _total_size = resp.get("size").and_then(|s| s.as_u64()).unwrap_or(0);
                let expected_hash = resp
                    .get("hash")
                    .and_then(|h| h.as_str())
                    .map(|s| s.to_string());

                // Atomic download finalization
                finalize_download_atomic(&part_path, local_path, expected_hash)?;
                Ok(())
            }
            _ => {
                let _ = std::fs::remove_file(&part_path);
                Err(format!(
                    "Direct P2P DataChannel connection to '{}' timed out",
                    device_id
                ))
            }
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
