// =============================================================================
// Nasend — FileProto & Signaling Types (TypeScript canonical)
// =============================================================================

// ---------------------------------------------------------------------------
// Crockford Base32 Alphabet (no I, L, O, U, 0, 1)
// ---------------------------------------------------------------------------
export const CROCKFORD_ALPHABET = "ABCDEFGHJKMNPQRSTVWXYZ23456789";

/**
 * Normalizes an arbitrary input into canonical Crockford Base32 pairing code format `XXXX-XXXX`.
 * Strips whitespace, hyphens, and handles common visual ambiguities (O->0, I/L->1).
 * Throws an Error if the resulting code is not exactly 8 valid Crockford characters.
 */
export function normalizePairingCode(raw: string): string {
  if (!raw) {
    throw new Error("Pairing code cannot be empty");
  }
  const cleaned = raw
    .toUpperCase()
    .replace(/[\s\-_]/g, "");
  if (cleaned.length !== 8) {
    throw new Error(`Invalid pairing code length: expected 8 characters, got ${cleaned.length}`);
  }
  for (const ch of cleaned) {
    if (!CROCKFORD_ALPHABET.includes(ch)) {
      throw new Error(`Invalid Crockford character in pairing code: '${ch}'. Note: 0, 1, I, L, O, U are excluded.`);
    }
  }
  return `${cleaned.slice(0, 4)}-${cleaned.slice(4)}`;
}

/**
 * Validates whether a given string is a valid Crockford pairing code.
 */
export function isValidPairingCode(raw: string): boolean {
  try {
    normalizePairingCode(raw);
    return true;
  } catch {
    return false;
  }
}

// ---------------------------------------------------------------------------
// Device Identity
// ---------------------------------------------------------------------------
export interface DeviceInfo {
  device_id: string;      // UUID v4
  device_name: string;    // hostname or user-chosen
  pubkey: string;         // Ed25519 public key, hex-encoded
}

export interface TrustedDevice extends DeviceInfo {
  pinned_at: number;      // Unix timestamp ms
  last_seen?: number;     // Unix timestamp ms
  is_revoked: boolean;
  auth_grant?: string;    // JSON-serialized AuthorizationGrant
}

// ---------------------------------------------------------------------------
// Shared Folder
// ---------------------------------------------------------------------------
export type AclMode = "READ" | "READWRITE";

export interface SharedFolder {
  id: string;
  path: string;
  label: string;
  acl: AclMode;
  enabled: boolean;
}

// ---------------------------------------------------------------------------
// FileProto — File Entry & Metadata
// ---------------------------------------------------------------------------
export type EntryType = "file" | "dir";

export interface FileEntry {
  name: string;
  entry_type: EntryType;
  size: number;           // bytes, 0 for dirs
  mtime: number;          // Unix timestamp ms
  hash?: string;          // SHA-256 hex, optional
}

export interface FileMeta {
  name: string;
  entry_type: EntryType;
  size: number;
  mtime: number;
  hash?: string;
  mime_type?: string;
}

// ---------------------------------------------------------------------------
// FileProto — Requests
// ---------------------------------------------------------------------------
export type FileProtoRequest =
  | ListRequest
  | StatRequest
  | ReadRequest
  | WriteRequest
  | ThumbRequest
  | SyncManifestRequest;

export interface ListRequest {
  type: "list";
  id: string;
  path: string;
}

export interface StatRequest {
  type: "stat";
  id: string;
  path: string;
}

export interface ReadRequest {
  type: "read";
  id: string;
  path: string;
  offset: number;
  len: number;
}

export interface WriteRequest {
  type: "write";
  id: string;
  path: string;
  offset: number;
  resume_id?: string;
}

export interface ThumbRequest {
  type: "thumb";
  id: string;
  path: string;
}

export interface SyncManifestRequest {
  type: "sync_manifest";
  id: string;
  root: string;
  recursive: boolean;
}

// ---------------------------------------------------------------------------
// FileProto — Responses
// ---------------------------------------------------------------------------
export type FileProtoResponse =
  | ListResponse
  | StatResponse
  | ReadResponse
  | WriteAckResponse
  | ThumbResponse
  | SyncManifestResponse
  | ErrorResponse;

export interface ListResponse {
  type: "list_response";
  id: string;
  ok: true;
  entries: FileEntry[];
}

export interface StatResponse {
  type: "stat_response";
  id: string;
  ok: true;
  meta: FileMeta;
}

export interface ReadResponse {
  type: "read_response";
  id: string;
  ok: true;
  offset: number;
  len: number;
  // binary data follows in separate binary frame / chunk
}

export interface WriteAckResponse {
  type: "write_ack";
  id: string;
  ok: true;
  bytes_written: number;
}

export interface ThumbResponse {
  type: "thumb_response";
  id: string;
  ok: true;
  // JPEG binary follows
}

export interface SyncManifestResponse {
  type: "sync_manifest_response";
  id: string;
  ok: true;
  entries: SyncManifestEntry[];
}

export interface SyncManifestEntry {
  path: string;
  size: number;
  mtime: number;
  sha256: string;
}

// ---------------------------------------------------------------------------
// Error Codes
// ---------------------------------------------------------------------------
export type ErrorCode = "NOT_FOUND" | "DENIED" | "CONFLICT" | "BUSY";

export interface ErrorResponse {
  type: "error";
  id: string;
  ok: false;
  code: ErrorCode;
  message?: string;
}

// ---------------------------------------------------------------------------
// Signaling Messages (Worker relay)
// ---------------------------------------------------------------------------
export type SignalingType = "offer" | "answer" | "ice" | "join" | "leave" | "ping" | "error";

export interface SignalingMessage {
  type: SignalingType;
  payload?: unknown;
}

export interface SignalingOffer {
  type: "offer";
  payload: { sdp: string };
}

export interface SignalingAnswer {
  type: "answer";
  payload: { sdp: string };
}

export interface SignalingIce {
  type: "ice";
  payload: { candidate: string; sdpMid?: string; sdpMLineIndex?: number };
}

export interface SignalingJoin {
  type: "join";
  payload: { role: "initiator" | "joiner" };
}

export interface SignalingLeave {
  type: "leave";
  payload?: undefined;
}

export interface SignalingPing {
  type: "ping";
  payload?: undefined;
}

export interface SignalingError {
  type: "error";
  payload: { code: string; message: string };
}

// ---------------------------------------------------------------------------
// Pairing & Mutual Cryptographic Transcript
// ---------------------------------------------------------------------------
export interface PairingCommit {
  commit: string;         // SHA-256 hex of pairing code
}

export interface PairingIdentity {
  device_id: string;
  device_name: string;
  pubkey: string;         // Ed25519 public key hex (64 chars)
}

export interface PairingTranscript {
  version: 1;
  pairing_code: string;       // Normalized Crockford Base32: XXXX-XXXX
  initiator_device_id: string;
  joiner_device_id: string;
  initiator_pubkey: string;   // 64 lowercase hex
  joiner_pubkey: string;      // 64 lowercase hex
  initiator_role: "initiator";
  joiner_role: "joiner";
  initiator_nonce: string;    // 64 lowercase hex (32 random bytes)
  joiner_nonce: string;       // 64 lowercase hex (32 random bytes)
  created_at: number;         // Unix timestamp in ms
  expires_at: number;         // Unix timestamp in ms
}

export interface SignedPairingTranscript {
  transcript: PairingTranscript;
  initiator_sig: string;      // 128 lowercase hex (64 bytes Ed25519 signature)
  joiner_sig: string;         // 128 lowercase hex (64 bytes Ed25519 signature)
}

/**
 * Produces the strictly deterministic canonical byte string to be signed by both peers.
 */
export function canonicalPairingBytes(t: PairingTranscript): string {
  return `nasend-pairing-v1:${t.pairing_code}:${t.initiator_device_id}:${t.joiner_device_id}:${t.initiator_pubkey.toLowerCase()}:${t.joiner_pubkey.toLowerCase()}:${t.initiator_role}:${t.joiner_role}:${t.initiator_nonce.toLowerCase()}:${t.joiner_nonce.toLowerCase()}:${t.created_at}:${t.expires_at}`;
}

export interface PairingHello {
  type: "pairing_hello";
  version: 1;
  device_id: string;
  device_name: string;
  pubkey: string;             // 64 hex
  role: "initiator" | "joiner";
  nonce: string;              // 64 hex
  created_at: number;
}

export interface AuthorizationGrant {
  target_device_id: string;
  caller_device_id: string;
  target_pubkey: string;
  expires_at: number;
  signature: string;
}

export function canonicalAuthGrantBytes(grant: AuthorizationGrant, callerPubkey: string): string {
  return `nasend-auth-grant-v1:${grant.target_device_id}:${grant.caller_device_id}:${callerPubkey.toLowerCase()}:${grant.expires_at}`;
}

export interface PairingSign {
  type: "pairing_sign";
  signature: string;          // 128 hex
  grant?: AuthorizationGrant;
}

export interface PairingComplete {
  type: "pairing_complete";
  ok: boolean;
  message?: string;
}

// ---------------------------------------------------------------------------
// WebRTC DataChannel Mutual Authentication
// ---------------------------------------------------------------------------
export interface DataChannelAuthChallenge {
  type: "auth_challenge";
  nonce: string;       // 64 hex
  session_id: string;  // UUID
  timestamp: number;   // ms
}

export interface DataChannelAuthResponse {
  type: "auth_response";
  pubkey: string;      // 64 hex
  signature: string;   // 128 hex
  nonce: string;       // 64 hex
}

export function canonicalDataChannelAuthBytes(
  sessionId: string,
  challengerDeviceId: string,
  responderDeviceId: string,
  nonce: string,
  timestamp: number
): string {
  return `nasend-datachannel-auth-v2:${sessionId}:${challengerDeviceId}:${responderDeviceId}:${nonce}:${timestamp}`;
}

// ---------------------------------------------------------------------------
// ICE Configuration
// ---------------------------------------------------------------------------
export interface IceServer {
  urls: string[];
  username?: string;
  credential?: string;
}

export interface TurnResponse {
  ice_servers: IceServer[];
}

// ---------------------------------------------------------------------------
// Device Discovery (mDNS)
// ---------------------------------------------------------------------------
export type ConnectionType = "lan" | "p2p" | "relay" | "offline";

export interface DiscoveredDevice extends DeviceInfo {
  address: string;        // IP:port
  connection_type: ConnectionType;
  signal_strength?: number;
}

export * from "./tokens.js";

