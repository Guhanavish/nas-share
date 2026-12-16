use futures_util::{SinkExt, StreamExt};
use rand::RngCore;
use serde_json::json;
use std::time::{SystemTime, UNIX_EPOCH};
use tokio_tungstenite::connect_async;
use tokio_tungstenite::tungstenite::Message;

use crate::db::{Database, TrustedDevice};
use crate::identity::{validate_public_key, DeviceIdentity};

pub const CROCKFORD_ALPHABET: &[u8] = b"ABCDEFGHJKMNPQRSTVWXYZ23456789";

/// Normalizes arbitrary input into canonical Crockford Base32 format `XXXX-XXXX`.
/// Alphabet excludes ambiguous characters: I, L, O, U, 0, 1.
pub fn normalize_pairing_code(raw: &str) -> Result<String, String> {
    if raw.trim().is_empty() {
        return Err("Pairing code cannot be blank".to_string());
    }
    let mut cleaned = String::with_capacity(8);
    for ch in raw.chars() {
        let upper = ch.to_ascii_uppercase();
        match upper {
            ' ' | '-' | '_' => continue,
            c if CROCKFORD_ALPHABET.contains(&(c as u8)) => cleaned.push(c),
            c => {
                return Err(format!(
                "Invalid character in pairing code: '{c}'. Note: 0, 1, I, L, O, U are excluded."
            ))
            }
        }
    }
    if cleaned.len() != 8 {
        return Err(format!(
            "Invalid pairing code length: expected 8 characters, got {}",
            cleaned.len()
        ));
    }
    Ok(format!("{}-{}", &cleaned[..4], &cleaned[4..]))
}

pub fn is_valid_pairing_code(raw: &str) -> bool {
    normalize_pairing_code(raw).is_ok()
}

#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
pub struct PairingTranscript {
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

impl PairingTranscript {
    pub fn canonical_bytes(&self) -> Vec<u8> {
        format!(
            "nasend-pairing-v1:{}:{}:{}:{}:{}:{}:{}:{}:{}:{}:{}",
            self.pairing_code,
            self.initiator_device_id,
            self.joiner_device_id,
            self.initiator_pubkey.to_lowercase(),
            self.joiner_pubkey.to_lowercase(),
            self.initiator_role,
            self.joiner_role,
            self.initiator_nonce.to_lowercase(),
            self.joiner_nonce.to_lowercase(),
            self.created_at,
            self.expires_at
        )
        .into_bytes()
    }

    /// Strictly validates transcript invariants for the local participating device.
    /// Returns Ok((remote_role, remote_device_id, remote_pubkey)) on success.
    pub fn validate_for_local_device(
        &self,
        local_device_id: &str,
        local_pubkey: &str,
        current_time_ms: i64,
    ) -> Result<(&str, &str, &str), String> {
        if self.version != 1 {
            return Err(format!("Unsupported transcript version: {}", self.version));
        }
        if !is_valid_pairing_code(&self.pairing_code) {
            return Err("Invalid pairing code format in transcript".to_string());
        }
        if self.initiator_device_id.trim().is_empty() || self.joiner_device_id.trim().is_empty() {
            return Err("Transcript device IDs cannot be empty".to_string());
        }
        if self.initiator_device_id == self.joiner_device_id {
            return Err("Initiator and joiner cannot claim identical device IDs".to_string());
        }

        validate_public_key(&self.initiator_pubkey)
            .map_err(|e| format!("Invalid initiator public key: {e}"))?;
        validate_public_key(&self.joiner_pubkey)
            .map_err(|e| format!("Invalid joiner public key: {e}"))?;

        if self.initiator_pubkey.to_lowercase() == self.joiner_pubkey.to_lowercase() {
            return Err("Initiator and joiner cannot have identical public keys".to_string());
        }

        if self.initiator_nonce.len() != 64 || self.joiner_nonce.len() != 64 {
            return Err("Transcript nonces must be 32 bytes (64 hex characters)".to_string());
        }
        if self.initiator_nonce.to_lowercase() == self.joiner_nonce.to_lowercase() {
            return Err("Initiator and joiner nonces cannot be identical".to_string());
        }

        // Timing validation
        if self.created_at > self.expires_at {
            return Err("Transcript created_at is after expires_at".to_string());
        }
        if self.created_at > current_time_ms + 60_000 {
            return Err("Transcript is future-dated".to_string());
        }
        if current_time_ms > self.expires_at {
            return Err("Transcript has expired".to_string());
        }

        let local_pubkey_norm = local_pubkey.to_lowercase();
        let init_pubkey_norm = self.initiator_pubkey.to_lowercase();
        let join_pubkey_norm = self.joiner_pubkey.to_lowercase();

        let matches_init_id = self.initiator_device_id == local_device_id;
        let matches_init_key = init_pubkey_norm == local_pubkey_norm;
        let matches_join_id = self.joiner_device_id == local_device_id;
        let matches_join_key = join_pubkey_norm == local_pubkey_norm;

        if matches_init_id && matches_join_id {
            return Err("Local device ID claims both initiator and joiner roles".to_string());
        }
        if matches_init_key && matches_join_key {
            return Err("Local public key claims both initiator and joiner roles".to_string());
        }

        if matches_init_id != matches_init_key {
            return Err("Local device identity does not match initiator key".to_string());
        }
        if matches_join_id != matches_join_key {
            return Err("Local device identity does not match joiner key".to_string());
        }

        if matches_init_id && !matches_join_id {
            Ok(("joiner", &self.joiner_device_id, &self.joiner_pubkey))
        } else if matches_join_id && !matches_init_id {
            Ok((
                "initiator",
                &self.initiator_device_id,
                &self.initiator_pubkey,
            ))
        } else {
            Err("Neither transcript role matches local device identity".to_string())
        }
    }
}

pub fn create_authorization_grant(
    target_identity: &DeviceIdentity,
    caller_device_id: &str,
    caller_pubkey: &str,
    duration_ms: i64,
) -> Result<serde_json::Value, String> {
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_err(|e| e.to_string())?
        .as_millis() as i64;
    let expires_at = now + duration_ms;
    let canonical = format!(
        "nasend-auth-grant-v1:{}:{}:{}:{}",
        target_identity.device_id,
        caller_device_id,
        caller_pubkey.to_lowercase(),
        expires_at
    );
    let sig = target_identity.sign(canonical.as_bytes())?;
    Ok(json!({
        "target_device_id": target_identity.device_id,
        "caller_device_id": caller_device_id,
        "target_pubkey": target_identity.pubkey,
        "expires_at": expires_at,
        "signature": sig
    }))
}

pub fn verify_received_authorization_grant(
    grant_val: &serde_json::Value,
    expected_target_id: &str,
    expected_target_pubkey: &str,
    local_device_id: &str,
    local_pubkey: &str,
) -> Result<(), String> {
    let target_id = grant_val
        .get("target_device_id")
        .and_then(|v| v.as_str())
        .unwrap_or("");
    let caller_id = grant_val
        .get("caller_device_id")
        .and_then(|v| v.as_str())
        .unwrap_or("");
    let target_pk = grant_val
        .get("target_pubkey")
        .and_then(|v| v.as_str())
        .unwrap_or("");
    let expires_at = grant_val
        .get("expires_at")
        .and_then(|v| v.as_i64())
        .unwrap_or(0);
    let sig = grant_val
        .get("signature")
        .and_then(|v| v.as_str())
        .unwrap_or("");

    if target_id != expected_target_id {
        return Err("Grant target device ID mismatch".to_string());
    }
    if caller_id != local_device_id {
        return Err("Grant caller device ID mismatch".to_string());
    }
    if !target_pk.eq_ignore_ascii_case(expected_target_pubkey) {
        return Err("Grant target public key mismatch".to_string());
    }
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_err(|e| e.to_string())?
        .as_millis() as i64;
    if now > expires_at {
        return Err("Grant has expired".to_string());
    }

    let canonical = format!(
        "nasend-auth-grant-v1:{}:{}:{}:{}",
        target_id,
        caller_id,
        local_pubkey.to_lowercase(),
        expires_at
    );
    DeviceIdentity::verify_signature(target_pk, canonical.as_bytes(), sig)
        .map_err(|e| format!("Invalid grant signature: {e}"))?;
    Ok(())
}

pub struct PairingManager;

impl PairingManager {
    /// Generates a CSPRNG 8-character Crockford Base32 pairing code formatted as XXXX-XXXX
    pub fn generate_code() -> String {
        let mut rng = rand::thread_rng();
        let mut random_bytes = [0u8; 8];
        rng.fill_bytes(&mut random_bytes);

        let mut chars = Vec::with_capacity(8);
        for b in random_bytes.iter() {
            let idx = (*b as usize) % CROCKFORD_ALPHABET.len();
            chars.push(CROCKFORD_ALPHABET[idx] as char);
        }
        format!(
            "{}-{}",
            chars[0..4].iter().collect::<String>(),
            chars[4..8].iter().collect::<String>()
        )
    }

    /// Generates 32 bytes of cryptographically random nonce in hex (64 chars)
    pub fn generate_nonce() -> String {
        let mut bytes = [0u8; 32];
        rand::thread_rng().fill_bytes(&mut bytes);
        hex::encode(bytes)
    }

    /// Connects as Initiator (showing code) and executes mutual signed pairing handshake
    pub async fn wait_for_peer_pairing(
        worker_base: &str,
        code: &str,
        identity: &DeviceIdentity,
        db: &Database,
    ) -> Result<String, String> {
        let normalized_code = normalize_pairing_code(code)?;
        let ws_url = format!(
            "{}/ws?room={}",
            worker_base,
            normalized_code.replace('-', "")
        );

        let (ws_stream, _) = connect_async(&ws_url)
            .await
            .map_err(|e| format!("Signaling connection failed: {}", e))?;

        let (mut write, mut read) = ws_stream.split();

        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_err(|e| e.to_string())?
            .as_millis() as i64;
        let expires_at = now + 300_000; // 5 minute TTL
        let initiator_nonce = Self::generate_nonce();

        let my_hello = json!({
            "type": "pairing_hello",
            "version": 1,
            "device_id": identity.device_id,
            "device_name": identity.device_name,
            "pubkey": identity.pubkey,
            "role": "initiator",
            "nonce": initiator_nonce,
            "created_at": now,
            "expires_at": expires_at
        });

        // Track handshake state
        let mut peer_hello: Option<serde_json::Value> = None;

        while let Some(msg) = read.next().await {
            let msg = msg.map_err(|e| format!("WS error: {}", e))?;
            if let Message::Text(text) = msg {
                if let Ok(val) = serde_json::from_str::<serde_json::Value>(&text) {
                    let msg_type = val.get("type").and_then(|t| t.as_str()).unwrap_or("");

                    if msg_type == "join" {
                        // Joiner entered room: send our hello
                        let _ = write.send(Message::Text(my_hello.to_string())).await;
                    } else if msg_type == "pairing_hello" {
                        let role = val.get("role").and_then(|r| r.as_str()).unwrap_or("");
                        if role != "joiner" {
                            continue;
                        }

                        // Validate peer hello fields
                        let peer_id = val.get("device_id").and_then(|i| i.as_str()).unwrap_or("");
                        let _peer_name = val
                            .get("device_name")
                            .and_then(|n| n.as_str())
                            .unwrap_or("Remote Peer");
                        let peer_pubkey = val.get("pubkey").and_then(|p| p.as_str()).unwrap_or("");
                        let peer_nonce = val.get("nonce").and_then(|n| n.as_str()).unwrap_or("");

                        if peer_id.is_empty() || peer_nonce.is_empty() {
                            return Err(
                                "Rejected pairing: peer device ID or nonce is empty".to_string()
                            );
                        }

                        // Validate Ed25519 public key strictly
                        validate_public_key(peer_pubkey)?;

                        peer_hello = Some(val.clone());

                        // Send our hello if peer didn't see it yet
                        let _ = write.send(Message::Text(my_hello.to_string())).await;

                        // Assemble transcript
                        let transcript = PairingTranscript {
                            version: 1,
                            pairing_code: normalized_code.clone(),
                            initiator_device_id: identity.device_id.clone(),
                            joiner_device_id: peer_id.to_string(),
                            initiator_pubkey: identity.pubkey.clone(),
                            joiner_pubkey: peer_pubkey.to_string(),
                            initiator_role: "initiator".to_string(),
                            joiner_role: "joiner".to_string(),
                            initiator_nonce: initiator_nonce.clone(),
                            joiner_nonce: peer_nonce.to_string(),
                            created_at: now,
                            expires_at,
                        };

                        // Sign canonical bytes and attach authorization grant
                        let my_sig = identity.sign(&transcript.canonical_bytes())?;
                        let my_grant = create_authorization_grant(
                            identity,
                            peer_id,
                            peer_pubkey,
                            365 * 24 * 3600 * 1000,
                        )?;
                        let sign_msg = json!({
                            "type": "pairing_sign",
                            "signature": my_sig,
                            "grant": my_grant
                        });
                        let _ = write.send(Message::Text(sign_msg.to_string())).await;
                    } else if msg_type == "pairing_sign" {
                        let peer_val = peer_hello.as_ref().ok_or_else(|| {
                            "Received signature before hello handshake".to_string()
                        })?;

                        let peer_id = peer_val
                            .get("device_id")
                            .and_then(|i| i.as_str())
                            .unwrap_or("");
                        let peer_name = peer_val
                            .get("device_name")
                            .and_then(|n| n.as_str())
                            .unwrap_or("Remote Peer");
                        let peer_pubkey = peer_val
                            .get("pubkey")
                            .and_then(|p| p.as_str())
                            .unwrap_or("");
                        let peer_nonce =
                            peer_val.get("nonce").and_then(|n| n.as_str()).unwrap_or("");
                        let peer_sig = val.get("signature").and_then(|s| s.as_str()).unwrap_or("");

                        let transcript = PairingTranscript {
                            version: 1,
                            pairing_code: normalized_code.clone(),
                            initiator_device_id: identity.device_id.clone(),
                            joiner_device_id: peer_id.to_string(),
                            initiator_pubkey: identity.pubkey.clone(),
                            joiner_pubkey: peer_pubkey.to_string(),
                            initiator_role: "initiator".to_string(),
                            joiner_role: "joiner".to_string(),
                            initiator_nonce: initiator_nonce.clone(),
                            joiner_nonce: peer_nonce.to_string(),
                            created_at: now,
                            expires_at,
                        };

                        // Validate transcript invariants for local device
                        let (remote_role, remote_id, remote_pubkey) = transcript
                            .validate_for_local_device(
                                &identity.device_id,
                                &identity.pubkey,
                                now,
                            )?;
                        if remote_role != "joiner" || remote_id != peer_id {
                            return Err("Transcript peer identity mismatch".to_string());
                        }

                        // Mutual verification of Joiner's Ed25519 signature
                        DeviceIdentity::verify_signature(
                            remote_pubkey,
                            &transcript.canonical_bytes(),
                            peer_sig,
                        )
                        .map_err(|e| format!("Joiner signature verification failed: {}", e))?;

                        // Verify Joiner's grant authorizing us
                        let peer_grant = val.get("grant").ok_or_else(|| {
                            "Rejected pairing: missing authorization grant from joiner".to_string()
                        })?;
                        verify_received_authorization_grant(
                            peer_grant,
                            peer_id,
                            peer_pubkey,
                            &identity.device_id,
                            &identity.pubkey,
                        )?;

                        // Save trusted device with grant
                        let pinned_now = SystemTime::now()
                            .duration_since(UNIX_EPOCH)
                            .map_err(|e| e.to_string())?
                            .as_millis() as i64;

                        db.add_trusted_device(TrustedDevice {
                            device_id: peer_id.to_string(),
                            device_name: peer_name.to_string(),
                            pubkey: peer_pubkey.to_string(),
                            pinned_at: pinned_now,
                            last_seen: Some(pinned_now),
                            is_revoked: false,
                            auth_grant: Some(peer_grant.to_string()),
                        })?;

                        // Send complete notice
                        let complete_msg = json!({
                            "type": "pairing_complete",
                            "ok": true
                        });
                        let _ = write.send(Message::Text(complete_msg.to_string())).await;
                        let _ = write.send(Message::Close(None)).await;

                        return Ok(peer_name.to_string());
                    }
                }
            }
        }

        Err("Signaling session ended without pairing".to_string())
    }

    /// Connects as Joiner (entering code) and executes mutual signed pairing handshake
    pub async fn join_and_pair(
        worker_base: &str,
        code: &str,
        identity: &DeviceIdentity,
        db: &Database,
    ) -> Result<String, String> {
        let normalized_code = normalize_pairing_code(code)?;
        let ws_url = format!(
            "{}/ws?room={}",
            worker_base,
            normalized_code.replace('-', "")
        );

        let (ws_stream, _) = connect_async(&ws_url)
            .await
            .map_err(|e| format!("Signaling connection failed: {}", e))?;

        let (mut write, mut read) = ws_stream.split();

        let joiner_nonce = Self::generate_nonce();

        // Send room join notice
        let join_notice = json!({
            "type": "join",
            "payload": { "role": "joiner" }
        });
        write
            .send(Message::Text(join_notice.to_string()))
            .await
            .map_err(|e| format!("Failed to send join notice: {}", e))?;

        let mut initiator_hello: Option<serde_json::Value> = None;

        while let Some(msg) = read.next().await {
            let msg = msg.map_err(|e| format!("WS error: {}", e))?;
            if let Message::Text(text) = msg {
                if let Ok(val) = serde_json::from_str::<serde_json::Value>(&text) {
                    let msg_type = val.get("type").and_then(|t| t.as_str()).unwrap_or("");

                    if msg_type == "pairing_hello" {
                        let role = val.get("role").and_then(|r| r.as_str()).unwrap_or("");
                        if role != "initiator" {
                            continue;
                        }

                        let init_id = val.get("device_id").and_then(|i| i.as_str()).unwrap_or("");
                        let _init_name = val
                            .get("device_name")
                            .and_then(|n| n.as_str())
                            .unwrap_or("Initiator");
                        let init_pubkey = val.get("pubkey").and_then(|p| p.as_str()).unwrap_or("");
                        let init_nonce = val.get("nonce").and_then(|n| n.as_str()).unwrap_or("");
                        let created_at =
                            val.get("created_at").and_then(|c| c.as_i64()).unwrap_or(0);
                        let expires_at =
                            val.get("expires_at").and_then(|e| e.as_i64()).unwrap_or(0);

                        // Validate expiry (5-minute TTL)
                        let now = SystemTime::now()
                            .duration_since(UNIX_EPOCH)
                            .map_err(|e| e.to_string())?
                            .as_millis() as i64;
                        if now > expires_at {
                            return Err(
                                "Pairing code has expired. Please request a new code.".to_string()
                            );
                        }

                        if init_id.is_empty() || init_nonce.is_empty() {
                            return Err("Rejected pairing: initiator device ID or nonce is empty"
                                .to_string());
                        }

                        // Validate public key strictly
                        validate_public_key(init_pubkey)?;

                        initiator_hello = Some(val.clone());

                        // Respond with our joiner hello
                        let my_hello = json!({
                            "type": "pairing_hello",
                            "version": 1,
                            "device_id": identity.device_id,
                            "device_name": identity.device_name,
                            "pubkey": identity.pubkey,
                            "role": "joiner",
                            "nonce": joiner_nonce,
                            "created_at": created_at,
                            "expires_at": expires_at
                        });
                        let _ = write.send(Message::Text(my_hello.to_string())).await;
                    } else if msg_type == "pairing_sign" {
                        let init_val = initiator_hello.as_ref().ok_or_else(|| {
                            "Received signature before hello handshake".to_string()
                        })?;

                        let init_id = init_val
                            .get("device_id")
                            .and_then(|i| i.as_str())
                            .unwrap_or("");
                        let init_name = init_val
                            .get("device_name")
                            .and_then(|n| n.as_str())
                            .unwrap_or("Initiator");
                        let init_pubkey = init_val
                            .get("pubkey")
                            .and_then(|p| p.as_str())
                            .unwrap_or("");
                        let init_nonce =
                            init_val.get("nonce").and_then(|n| n.as_str()).unwrap_or("");
                        let created_at = init_val
                            .get("created_at")
                            .and_then(|c| c.as_i64())
                            .unwrap_or(0);
                        let expires_at = init_val
                            .get("expires_at")
                            .and_then(|e| e.as_i64())
                            .unwrap_or(0);
                        let init_sig = val.get("signature").and_then(|s| s.as_str()).unwrap_or("");

                        let transcript = PairingTranscript {
                            version: 1,
                            pairing_code: normalized_code.clone(),
                            initiator_device_id: init_id.to_string(),
                            joiner_device_id: identity.device_id.clone(),
                            initiator_pubkey: init_pubkey.to_string(),
                            joiner_pubkey: identity.pubkey.clone(),
                            initiator_role: "initiator".to_string(),
                            joiner_role: "joiner".to_string(),
                            initiator_nonce: init_nonce.to_string(),
                            joiner_nonce: joiner_nonce.clone(),
                            created_at,
                            expires_at,
                        };

                        // Validate transcript invariants for local device
                        let now = SystemTime::now()
                            .duration_since(UNIX_EPOCH)
                            .map_err(|e| e.to_string())?
                            .as_millis() as i64;
                        let (remote_role, remote_id, remote_pubkey) = transcript
                            .validate_for_local_device(
                                &identity.device_id,
                                &identity.pubkey,
                                now,
                            )?;
                        if remote_role != "initiator" || remote_id != init_id {
                            return Err("Transcript peer identity mismatch".to_string());
                        }

                        // Mutual verification of Initiator's signature
                        DeviceIdentity::verify_signature(
                            remote_pubkey,
                            &transcript.canonical_bytes(),
                            init_sig,
                        )
                        .map_err(|e| format!("Initiator signature verification failed: {}", e))?;

                        // Verify Initiator's grant authorizing Joiner
                        let peer_grant = val.get("grant").ok_or_else(|| {
                            "Rejected pairing: missing authorization grant from initiator"
                                .to_string()
                        })?;
                        verify_received_authorization_grant(
                            peer_grant,
                            init_id,
                            init_pubkey,
                            &identity.device_id,
                            &identity.pubkey,
                        )?;

                        // Generate grant authorizing Initiator to query and signal Joiner
                        let my_grant = create_authorization_grant(
                            identity,
                            init_id,
                            init_pubkey,
                            365 * 24 * 3600 * 1000,
                        )?;

                        // Sign canonical transcript as Joiner
                        let my_sig = identity.sign(&transcript.canonical_bytes())?;
                        let sign_msg = json!({
                            "type": "pairing_sign",
                            "signature": my_sig,
                            "grant": my_grant
                        });
                        let _ = write.send(Message::Text(sign_msg.to_string())).await;

                        // Save trusted device with grant
                        let pinned_now = SystemTime::now()
                            .duration_since(UNIX_EPOCH)
                            .map_err(|e| e.to_string())?
                            .as_millis() as i64;

                        db.add_trusted_device(TrustedDevice {
                            device_id: init_id.to_string(),
                            device_name: init_name.to_string(),
                            pubkey: init_pubkey.to_string(),
                            pinned_at: pinned_now,
                            last_seen: Some(pinned_now),
                            is_revoked: false,
                            auth_grant: Some(peer_grant.to_string()),
                        })?;

                        let _ = write.send(Message::Close(None)).await;
                        return Ok(init_name.to_string());
                    }
                }
            }
        }

        Err("Signaling stream ended before pairing completed".to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_pairing_code_normalization() {
        assert_eq!(normalize_pairing_code("abcd-efgh").unwrap(), "ABCD-EFGH");
        assert_eq!(normalize_pairing_code("abcdefgh").unwrap(), "ABCD-EFGH");
        assert_eq!(
            normalize_pairing_code("  abcd efgh  ").unwrap(),
            "ABCD-EFGH"
        );
        assert_eq!(normalize_pairing_code("2345-6789").unwrap(), "2345-6789");

        // Invalid codes
        assert!(normalize_pairing_code("").is_err());
        assert!(normalize_pairing_code("short").is_err());
        assert!(normalize_pairing_code("toolongcode").is_err());
        // '0', '1', 'I', 'L', 'O', 'U' are excluded
        assert!(normalize_pairing_code("ABCD-EFG0").is_err());
        assert!(normalize_pairing_code("ABCD-EFG1").is_err());
        assert!(normalize_pairing_code("ABCD-EFGI").is_err());
        assert!(normalize_pairing_code("ABCD-EFGL").is_err());
        assert!(normalize_pairing_code("ABCD-EFGO").is_err());
        assert!(normalize_pairing_code("ABCD-EFGU").is_err());
    }

    #[test]
    fn test_canonical_pairing_transcript_bytes() {
        let transcript = PairingTranscript {
            version: 1,
            pairing_code: "ABCD-EFGH".to_string(),
            initiator_device_id: "init-id-1".to_string(),
            joiner_device_id: "join-id-2".to_string(),
            initiator_pubkey: "aa".repeat(32),
            joiner_pubkey: "bb".repeat(32),
            initiator_role: "initiator".to_string(),
            joiner_role: "joiner".to_string(),
            initiator_nonce: "11".repeat(32),
            joiner_nonce: "22".repeat(32),
            created_at: 1700000000000,
            expires_at: 1700000300000,
        };

        let bytes = transcript.canonical_bytes();
        let str_rep = String::from_utf8(bytes).unwrap();
        assert!(str_rep.starts_with("nasend-pairing-v1:ABCD-EFGH:init-id-1:join-id-2:"));
        assert!(str_rep.ends_with(":1700000000000:1700000300000"));
    }

    #[test]
    fn test_cross_language_fixtures() {
        let json_str = include_str!("../../../../packages/protocol/test/fixtures.json");
        let val: serde_json::Value = serde_json::from_str(json_str).expect("parse fixtures.json");
        let fixtures = val
            .get("fixtures")
            .and_then(|f| f.as_array())
            .expect("fixtures array");

        for f in fixtures {
            let name = f.get("name").and_then(|n| n.as_str()).unwrap_or("unnamed");
            let t = f.get("transcript").expect("transcript object");
            let expected = f
                .get("canonical_string")
                .and_then(|s| s.as_str())
                .expect("canonical_string");

            let transcript = PairingTranscript {
                version: t.get("version").and_then(|v| v.as_u64()).unwrap() as u32,
                pairing_code: t
                    .get("pairing_code")
                    .and_then(|c| c.as_str())
                    .unwrap()
                    .to_string(),
                initiator_device_id: t
                    .get("initiator_device_id")
                    .and_then(|d| d.as_str())
                    .unwrap()
                    .to_string(),
                joiner_device_id: t
                    .get("joiner_device_id")
                    .and_then(|d| d.as_str())
                    .unwrap()
                    .to_string(),
                initiator_pubkey: t
                    .get("initiator_pubkey")
                    .and_then(|p| p.as_str())
                    .unwrap()
                    .to_string(),
                joiner_pubkey: t
                    .get("joiner_pubkey")
                    .and_then(|p| p.as_str())
                    .unwrap()
                    .to_string(),
                initiator_role: t
                    .get("initiator_role")
                    .and_then(|r| r.as_str())
                    .unwrap()
                    .to_string(),
                joiner_role: t
                    .get("joiner_role")
                    .and_then(|r| r.as_str())
                    .unwrap()
                    .to_string(),
                initiator_nonce: t
                    .get("initiator_nonce")
                    .and_then(|n| n.as_str())
                    .unwrap()
                    .to_string(),
                joiner_nonce: t
                    .get("joiner_nonce")
                    .and_then(|n| n.as_str())
                    .unwrap()
                    .to_string(),
                created_at: t.get("created_at").and_then(|c| c.as_i64()).unwrap(),
                expires_at: t.get("expires_at").and_then(|e| e.as_i64()).unwrap(),
            };

            let actual = String::from_utf8(transcript.canonical_bytes()).unwrap();
            assert_eq!(
                actual, expected,
                "Failed matching canonical bytes for fixture: {}",
                name
            );
        }
    }

    #[test]
    fn test_transcript_validation_rules() {
        let valid_pubkey_1 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        let valid_pubkey_2 = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        let now = 1700000100000i64;

        let base_transcript = PairingTranscript {
            version: 1,
            pairing_code: "K7M2-Q9XD".to_string(),
            initiator_device_id: "init-device-uuid".to_string(),
            joiner_device_id: "join-device-uuid".to_string(),
            initiator_pubkey: valid_pubkey_1.to_string(),
            joiner_pubkey: valid_pubkey_2.to_string(),
            initiator_role: "initiator".to_string(),
            joiner_role: "joiner".to_string(),
            initiator_nonce: "11".repeat(32),
            joiner_nonce: "22".repeat(32),
            created_at: 1700000000000,
            expires_at: 1700000300000,
        };

        // 1. Valid Initiator check
        let (role, remote_id, remote_key) = base_transcript
            .validate_for_local_device("init-device-uuid", valid_pubkey_1, now)
            .expect("valid initiator validation");
        assert_eq!(role, "joiner");
        assert_eq!(remote_id, "join-device-uuid");
        assert_eq!(remote_key, valid_pubkey_2);

        // 2. Valid Joiner check
        let (role, remote_id, remote_key) = base_transcript
            .validate_for_local_device("join-device-uuid", valid_pubkey_2, now)
            .expect("valid joiner validation");
        assert_eq!(role, "initiator");
        assert_eq!(remote_id, "init-device-uuid");
        assert_eq!(remote_key, valid_pubkey_1);

        // 3. Mismatched local device ID (neither role)
        assert!(base_transcript
            .validate_for_local_device("unknown-device", valid_pubkey_1, now)
            .is_err());

        // 4. Mismatched public key for known device ID
        assert!(base_transcript
            .validate_for_local_device("init-device-uuid", "33".repeat(32).as_str(), now)
            .is_err());

        // 5. Expired transcript
        let expired_time = 1700000400000i64;
        assert!(base_transcript
            .validate_for_local_device("init-device-uuid", valid_pubkey_1, expired_time)
            .is_err());

        // 6. Future-dated transcript
        let mut future_transcript = base_transcript.clone();
        future_transcript.created_at = now + 120_000;
        future_transcript.expires_at = now + 420_000;
        assert!(future_transcript
            .validate_for_local_device("init-device-uuid", valid_pubkey_1, now)
            .is_err());

        // 7. Identical device IDs
        let mut same_id_transcript = base_transcript.clone();
        same_id_transcript.joiner_device_id = same_id_transcript.initiator_device_id.clone();
        assert!(same_id_transcript
            .validate_for_local_device("init-device-uuid", valid_pubkey_1, now)
            .is_err());

        // 8. Identical public keys
        let mut same_key_transcript = base_transcript.clone();
        same_key_transcript.joiner_pubkey = same_key_transcript.initiator_pubkey.clone();
        assert!(same_key_transcript
            .validate_for_local_device("init-device-uuid", valid_pubkey_1, now)
            .is_err());
    }
}
