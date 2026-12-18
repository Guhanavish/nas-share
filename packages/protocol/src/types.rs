// =============================================================================
// Nasend — Rust Protocol Types (serde)
// =============================================================================

use serde::{Deserialize, Serialize};

// ---------------------------------------------------------------------------
// Crockford Base32
// ---------------------------------------------------------------------------
pub const CROCKFORD_ALPHABET: &[u8] = b"ABCDEFGHJKMNPQRSTVWXYZ23456789";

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
            c => return Err(format!("Invalid Crockford character in pairing code: '{c}'. Note: 0, 1, I, L, O, U are excluded.")),
        }
    }
    if cleaned.len() != 8 {
        return Err(format!("Invalid pairing code length: expected 8 characters, got {}", cleaned.len()));
    }
    Ok(format!("{}-{}", &cleaned[..4], &cleaned[4..]))
}

pub fn is_valid_pairing_code(raw: &str) -> bool {
    normalize_pairing_code(raw).is_ok()
}

// ---------------------------------------------------------------------------
// Device Identity
// ---------------------------------------------------------------------------
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeviceInfo {
    pub device_id: String,
    pub device_name: String,
    pub pubkey: String, // Ed25519 hex
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TrustedDevice {
    pub device_id: String,
    pub device_name: String,
    pub pubkey: String,
    pub pinned_at: i64,
    pub last_seen: Option<i64>,
    pub is_revoked: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub auth_grant: Option<String>,
}

// ---------------------------------------------------------------------------
// Shared Folder
// ---------------------------------------------------------------------------
#[derive(Debug, Clone, Serialize, Deserialize)]
pub enum AclMode {
    #[serde(rename = "READ")]
    Read,
    #[serde(rename = "READWRITE")]
    ReadWrite,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SharedFolder {
    pub id: String,
    pub path: String,
    pub label: String,
    pub acl: AclMode,
    pub enabled: bool,
}

// ---------------------------------------------------------------------------
// File Entry & Meta
// ---------------------------------------------------------------------------
#[derive(Debug, Clone, Serialize, Deserialize)]
pub enum EntryType {
    #[serde(rename = "file")]
    File,
    #[serde(rename = "dir")]
    Dir,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FileEntry {
    pub name: String,
    pub entry_type: EntryType,
    pub size: u64,
    pub mtime: i64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub hash: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FileMeta {
    pub name: String,
    pub entry_type: EntryType,
    pub size: u64,
    pub mtime: i64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub hash: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub mime_type: Option<String>,
}

// ---------------------------------------------------------------------------
// FileProto Requests
// ---------------------------------------------------------------------------
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type")]
pub enum FileProtoRequest {
    #[serde(rename = "list")]
    List { id: String, path: String },
    #[serde(rename = "stat")]
    Stat { id: String, path: String },
    #[serde(rename = "read")]
    Read {
        id: String,
        path: String,
        offset: u64,
        len: u64,
    },
    #[serde(rename = "write")]
    Write {
        id: String,
        path: String,
        offset: u64,
        #[serde(skip_serializing_if = "Option::is_none")]
        resume_id: Option<String>,
    },
    #[serde(rename = "thumb")]
    Thumb { id: String, path: String },
    #[serde(rename = "sync_manifest")]
    SyncManifest {
        id: String,
        root: String,
        recursive: bool,
    },
}

// ---------------------------------------------------------------------------
// FileProto Responses
// ---------------------------------------------------------------------------
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type")]
pub enum FileProtoResponse {
    #[serde(rename = "list_response")]
    ListResponse {
        id: String,
        ok: bool,
        entries: Vec<FileEntry>,
    },
    #[serde(rename = "stat_response")]
    StatResponse {
        id: String,
        ok: bool,
        meta: FileMeta,
    },
    #[serde(rename = "read_response")]
    ReadResponse {
        id: String,
        ok: bool,
        offset: u64,
        len: u64,
    },
    #[serde(rename = "write_ack")]
    WriteAck {
        id: String,
        ok: bool,
        bytes_written: u64,
    },
    #[serde(rename = "thumb_response")]
    ThumbResponse { id: String, ok: bool },
    #[serde(rename = "sync_manifest_response")]
    SyncManifestResponse {
        id: String,
        ok: bool,
        entries: Vec<SyncManifestEntry>,
    },
    #[serde(rename = "error")]
    Error {
        id: String,
        ok: bool,
        code: ErrorCode,
        #[serde(skip_serializing_if = "Option::is_none")]
        message: Option<String>,
    },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncManifestEntry {
    pub path: String,
    pub size: u64,
    pub mtime: i64,
    pub sha256: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub enum ErrorCode {
    NOT_FOUND,
    DENIED,
    CONFLICT,
    BUSY,
}

// ---------------------------------------------------------------------------
// Signaling
// ---------------------------------------------------------------------------
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type")]
pub enum SignalingMessage {
    #[serde(rename = "offer")]
    Offer { payload: SdpPayload },
    #[serde(rename = "answer")]
    Answer { payload: SdpPayload },
    #[serde(rename = "ice")]
    Ice { payload: IcePayload },
    #[serde(rename = "join")]
    Join { payload: JoinPayload },
    #[serde(rename = "leave")]
    Leave,
    #[serde(rename = "ping")]
    Ping,
    #[serde(rename = "error")]
    Error { payload: ErrorPayload },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SdpPayload {
    pub sdp: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct IcePayload {
    pub candidate: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub sdp_mid: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub sdp_m_line_index: Option<u32>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct JoinPayload {
    pub role: PeerRole,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub enum PeerRole {
    #[serde(rename = "initiator")]
    Initiator,
    #[serde(rename = "joiner")]
    Joiner,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ErrorPayload {
    pub code: String,
    pub message: String,
}

// ---------------------------------------------------------------------------
// Pairing & Mutual Cryptographic Transcript
// ---------------------------------------------------------------------------
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairingCommit {
    pub commit: String, // SHA-256 hex of code
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairingIdentity {
    pub device_id: String,
    pub device_name: String,
    pub pubkey: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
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
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SignedPairingTranscript {
    pub transcript: PairingTranscript,
    pub initiator_sig: String,
    pub joiner_sig: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairingHello {
    #[serde(rename = "type")]
    pub msg_type: String, // "pairing_hello"
    pub version: u32,
    pub device_id: String,
    pub device_name: String,
    pub pubkey: String,
    pub role: String,
    pub nonce: String,
    pub created_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AuthorizationGrant {
    pub target_device_id: String,
    pub caller_device_id: String,
    pub target_pubkey: String,
    pub expires_at: i64,
    pub signature: String,
}

impl AuthorizationGrant {
    pub fn canonical_bytes(&self, caller_pubkey: &str) -> Vec<u8> {
        format!(
            "nasend-auth-grant-v1:{}:{}:{}:{}",
            self.target_device_id,
            self.caller_device_id,
            caller_pubkey.to_lowercase(),
            self.expires_at
        )
        .into_bytes()
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairingSign {
    #[serde(rename = "type")]
    pub msg_type: String, // "pairing_sign"
    pub signature: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub grant: Option<AuthorizationGrant>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairingComplete {
    #[serde(rename = "type")]
    pub msg_type: String, // "pairing_complete"
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
}

// ---------------------------------------------------------------------------
// WebRTC DataChannel Mutual Authentication
// ---------------------------------------------------------------------------
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DataChannelAuthChallenge {
    #[serde(rename = "type")]
    pub msg_type: String, // "auth_challenge"
    pub nonce: String,
    pub session_id: String,
    pub timestamp: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DataChannelAuthResponse {
    #[serde(rename = "type")]
    pub msg_type: String, // "auth_response"
    pub pubkey: String,
    pub signature: String,
    pub nonce: String,
}

pub fn canonical_datachannel_auth_bytes(
    session_id: &str,
    challenger_device_id: &str,
    responder_device_id: &str,
    nonce: &str,
    timestamp: i64,
) -> Vec<u8> {
    format!(
        "nasend-datachannel-auth-v2:{}:{}:{}:{}:{}",
        session_id, challenger_device_id, responder_device_id, nonce, timestamp
    )
    .into_bytes()
}

// ---------------------------------------------------------------------------
// ICE / TURN
// ---------------------------------------------------------------------------
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct IceServer {
    pub urls: Vec<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub username: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub credential: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TurnResponse {
    pub ice_servers: Vec<IceServer>,
}

// ---------------------------------------------------------------------------
// Discovery
// ---------------------------------------------------------------------------
#[derive(Debug, Clone, Serialize, Deserialize)]
pub enum ConnectionType {
    #[serde(rename = "lan")]
    Lan,
    #[serde(rename = "p2p")]
    P2p,
    #[serde(rename = "relay")]
    Relay,
    #[serde(rename = "offline")]
    Offline,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiscoveredDevice {
    pub device_id: String,
    pub device_name: String,
    pub pubkey: String,
    pub address: String,
    pub connection_type: ConnectionType,
    pub signal_strength: Option<i32>,
}
