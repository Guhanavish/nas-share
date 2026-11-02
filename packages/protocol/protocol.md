# FileProto Specification

## 1. Overview
FileProto is the unified application-layer protocol for the Nasend ecosystem. It operates symmetrically across two transports:
1. **LAN Transport**: HTTP/1.1 REST-style endpoints over TCP (Default port: `8743`).
2. **WAN Transport**: Bidirectional WebRTC DataChannel using DTLS-encrypted frame streaming.

Every node acts as both a Server (serving shared folders) and a Client (browsing and transferring files).

---

## 2. Pairing & Identity

### 2.1 Identity & Key Storage
Each device generates a real Ed25519 keypair on first run:
- `device_id`: Canonical UUIDv4 string.
- `device_name`: Human-readable name (hostname / model).
- `pubkey`: 32-byte Ed25519 public key hex string (exactly 64 lowercase hex characters).

#### Platform-Protected Private Keys
Private key material is never stored in plaintext, never logged, and never transmitted over any network:
- **Windows**: Protected using Windows Data Protection API (DPAPI via `CryptProtectData` / `CryptUnprotectData`).
- **Android**: Protected using Android Keystore (`AndroidKeyStore`) with hardware-backed AES-256-GCM encryption.

#### Legacy Detection & Migration
Legacy devices that generated pseudo-random 32 bytes without a protected Ed25519 private key cannot sign pairing transcripts or session challenges. Upon load:
1. Devices verify the presence and decryptability of the platform-backed Ed25519 private key.
2. If absent or corrupted, a new Ed25519 keypair is generated and the device identity is flagged as `requires_repair = true`.
3. Any legacy trusted device records are marked unverified, requiring re-pairing.

### 2.2 Pairing Code Format & Normalization
- Alphabet: **Crockford Base32** (`ABCDEFGHJKMNPQRSTVWXYZ23456789`). Excludes visually confusing characters `I, L, O, U, 0, 1`.
- Format: `XXXX-XXXX` (8 characters with optional hyphen).
- Normalization Rules:
  1. Strip whitespace, dashes, and underscores.
  2. Uppercase all characters.
  3. Map ambiguous characters: `O` -> `0`, `I` / `L` -> `1`.
  4. Ensure resulting string contains exactly 8 Crockford characters.
  5. Canonical representation is `XXXX-XXXX`.
- Entropy: 40 bits of CSPRNG entropy.
- TTL: 5 minutes.
- Single-use: Burned immediately upon successful pairing or user cancellation.

### 2.3 Signed Pairing Transcript
Pairing establishes mutual cryptographic trust by binding the exchange into a signed transcript:

```
nasend-pairing-v1:{pairing_code}:{initiator_device_id}:{joiner_device_id}:{initiator_pubkey}:{joiner_pubkey}:{initiator_role}:{joiner_role}:{initiator_nonce}:{joiner_nonce}:{created_at}:{expires_at}
```

Fields:
- `version`: Integer `1`.
- `pairing_code`: Normalized Crockford Base32 string (e.g., `ABCD-EFGH`).
- `initiator_device_id` / `joiner_device_id`: Canonical UUIDv4 strings.
- `initiator_pubkey` / `joiner_pubkey`: 64 lowercase hex characters.
- `initiator_role` / `joiner_role`: Literal strings `"initiator"` and `"joiner"`.
- `initiator_nonce` / `joiner_nonce`: 64 lowercase hex characters (32 cryptographically random bytes).
- `created_at`: Unix timestamp in milliseconds.
- `expires_at`: Unix timestamp in milliseconds (`created_at + 300_000`).

Both devices verify that:
1. `expires_at >= current_time` and `created_at <= current_time + 60_000`.
2. Public keys are exactly 32 bytes valid Ed25519 public keys.
3. Device IDs and nonces are non-empty and formatted correctly.
4. The initiator's signature verifies against `initiator_pubkey`.
5. The joiner's signature verifies against `joiner_pubkey`.

### 2.4 Handshake Protocol Sequence
```mermaid
sequenceDiagram
    autonumber
    actor A as Device A (Initiator)
    participant CF as Cloudflare Worker (DO Room)
    actor B as Device B (Joiner)

    Note over A: Generate code (5 min TTL) & initiator_nonce
    A->>CF: WS connect wss://<worker>/ws?room=CODE
    B->>CF: WS connect wss://<worker>/ws?room=CODE
    CF-->>A: {type: "join", payload: {role: "initiator"}}
    CF-->>B: {type: "join", payload: {role: "joiner"}}
    A->>CF: {type: "offer", payload: {sdp}}
    CF->>B: {type: "offer", payload: {sdp}}
    B->>CF: {type: "answer", payload: {sdp}}
    CF->>A: {type: "answer", payload: {sdp}}
    A->>CF: {type: "ice", payload: {candidate}}
    CF->>B: {type: "ice", payload: {candidate}}
    Note over A,B: Direct WebRTC DataChannel opened (or LAN /api/pair)
    A->>B: PairingHello: {device_id, device_name, pubkey, role: "initiator", nonce, created_at}
    B->>A: PairingHello: {device_id, device_name, pubkey, role: "joiner", nonce, created_at}
    Note over A,B: Assemble canonical PairingTranscript
    Note over A: Sign canonical bytes with Ed25519 private key
    A->>B: PairingSign: {signature: initiator_sig}
    Note over B: Verify initiator_sig against initiator_pubkey
    Note over B: Sign canonical bytes with Ed25519 private key
    B->>A: PairingSign: {signature: joiner_sig}
    Note over A: Verify joiner_sig against joiner_pubkey
    A->>B: PairingComplete: {ok: true}
    Note over A,B: Pin peer pubkey in local trusted_devices database
    Note over A,B: Burn pairing code (mark single-use consumed)
    A->>CF: {type: "leave"}
    B->>CF: {type: "leave"}
```

### 2.5 LAN Challenge-Response Session Authentication
All sensitive LAN endpoints (`/api/list`, `/api/stat`, `/api/read`, `/api/write`, `/api/thumb`, `/api/sync_manifest`) require authenticated device sessions:
1. Client requests challenge:
   - `POST /api/auth/challenge` with body `{"device_id":"<client_id>"}`
   - Server returns `{"challenge":"<random_hex>","timestamp":<now_ms>}` (TTL: 60s, replay protected).
2. Client signs challenge:
   - Challenge transcript: `nasend-lan-auth-v1:{device_id}:{challenge}:{timestamp}`
   - Client sends `POST /api/auth/verify` with body `{"device_id":"<id>","challenge":"<ch>","timestamp":<ts>,"signature":"<sig>"}`.
3. Server verifies:
   - Challenge exists in memory and is unexpired (< 60s).
   - `device_id` is present in `trusted_devices` and not revoked.
   - Ed25519 signature verifies against pinned public key.
   - Issues bearer session token (UUIDv4) with 1-hour expiry.
4. Client attaches `Authorization: Bearer <token>` to all protected file operations.
5. Instant Revocation: Calling `revoke_device` immediately purges all active session tokens bound to that device ID.

---

## 3. Protocol Operations

### 3.1 `list`
Lists entries inside a sandboxed folder path.
- **HTTP**: `GET /api/list?path=<relative_path>`
- **DataChannel**: `{"type":"list", "id":"<req_id>", "path":"<relative_path>"}`
- **Response**:
  ```json
  {
    "ok": true,
    "entries": [
      {
        "name": "document.pdf",
        "entry_type": "file",
        "size": 1048576,
        "mtime": 1728250000000,
        "hash": "optional_sha256"
      },
      {
        "name": "Photos",
        "entry_type": "dir",
        "size": 0,
        "mtime": 1728250000000
      }
    ]
  }
  ```

### 3.2 `stat`
Fetches metadata for a single path.
- **HTTP**: `GET /api/stat?path=<relative_path>`
- **DataChannel**: `{"type":"stat", "id":"<req_id>", "path":"<relative_path>"}`
- **Response**:
  ```json
  {
    "ok": true,
    "meta": {
      "name": "video.mp4",
      "entry_type": "file",
      "size": 524288000,
      "mtime": 1728250000000,
      "mime_type": "video/mp4"
    }
  }
  ```

### 3.3 `read` (Download & Streaming Seek)
Reads slice of a file at specified offset and length. Supports HTTP standard `Range: bytes=offset-end` and partial content `206 Partial Content`.
- **HTTP**: `GET /api/read?path=<relative_path>&offset=<bytes>&len=<bytes>`
  - Headers: `Range: bytes=<offset>-<offset+len-1>`
  - Responses: `200 OK` (full) or `206 Partial Content` (sliced)
  - Headers: `Content-Range: bytes <offset>-<offset+len-1>/<total_size>`, `Accept-Ranges: bytes`
- **DataChannel**:
  - Request: `{"type":"read", "id":"<req_id>", "path":"<path>", "offset":0, "len":65536}`
  - Binary framing chunks (16KB - 64KB per chunk).

### 3.4 `write` (Resumable Upload & Verification)
Writes chunk of data to the target path with strict offset validation and SHA-256 integrity verification:
- Writes staged to `<parent>/<filename>.<transfer_id>.part` with metadata in `.meta.json`.
- Validates every chunk offset: gaps and unintended overlaps return `409 Conflict`.
- Duplicate chunk retries are idempotent.
- Final chunk triggers truncation to declared total length, SHA-256 digest computation, and atomic rename to target destination.
- Preserves original destination file until verification succeeds.
- Zero-byte files handled natively without hanging.
- **HTTP**: `POST /api/write?path=<relative_path>&offset=<bytes>&transfer_id=<uuid>&total_size=<bytes>&expected_sha256=<sha256>`
  - Body: Binary chunk bytes
- **Response**:
  ```json
  {
    "type": "write_ack",
    "id": "<req_id>",
    "ok": true,
    "bytes_written": 65536
  }
  ```

### 3.5 `thumb` (Decompression Bomb Safe Thumbnails)
Retrieves JPEG preview thumbnail (200x200 max) for images:
- Decompression bomb guard: Bounds check inspects image metadata and rejects images exceeding 8192x8192 pixels before decoding.
- Scaled to 200x200 preserving original aspect ratio.
- Disk caching: Dedicated `cache/thumbnails` directory with mtime checking and 50MB LRU eviction.
- **HTTP**: `GET /api/thumb?path=<relative_path>`
- **Response**: `200 OK` with `Content-Type: image/jpeg` binary payload.

### 3.6 `sync_manifest`
Returns recursive catalog with SHA-256 digests for folder synchronization.
- **HTTP**: `GET /api/sync_manifest?root=<root_label>&recursive=true`
- **DataChannel**: `{"type":"sync_manifest", "id":"<req_id>", "root":"<root>", "recursive":true}`
- **Response**:
  ```json
  {
    "type": "sync_manifest_response",
    "id": "<req_id>",
    "ok": true,
    "entries": [
      {
        "path": "docs/report.pdf",
        "size": 40960,
        "mtime": 1728250000000,
        "sha256": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
      }
    ]
  }
  ```

---

## 4. Sync Correctness & Conflict Handling

### 4.1 Three-Way Hash Synchronization
Rather than relying on fragile wall-clock timestamps:
1. `sync_history` SQLite table records `(path, last_sha256, last_synced_at, is_tombstone)` for every synchronized file.
2. Local changes: `current_local_sha256 != history.last_sha256`.
3. Remote changes: `current_remote_sha256 != history.last_sha256`.
4. If only one side modified the file: cleanly fast-forward / pull change.
5. If both sides modified the file to different hashes: **Keep-Both Conflict Policy**.
   - Colliding incoming file is written as:
     `<stem>.conflict-<device-id>-<timestamp>.<ext>`
   - Both versions remain accessible and intact within the sandboxed share.

### 4.2 Tombstone Deletion Tracking
- When a file is deleted locally, a tombstone record (`is_tombstone = 1`) is recorded in `sync_history`.
- When synchronizing with peers, tombstone records cause the remote file to be deleted rather than resurrecting the locally deleted file.
- Prevents infinite deletion-creation ping-pong loops.

---

## 5. Security & Filesystem Sandboxing
1. **Component-Wise Canonicalization**:
   - Every path is split into components and validated.
   - Rejects `..`, empty paths, drive letters, UNC paths, and Windows reserved device names (`CON`, `PRN`, `AUX`, `NUL`, `COM1-9`, `LPT1-9`).
   - Resolves canonical base directory and canonical nearest existing ancestor.
   - Asserts that canonical target begins with the canonical share boundary component-by-component (avoiding prefix bugs like `/share` matching `/share-other`).
2. **Access Control (ACL)**:
   - `READ`: Allows `list`, `stat`, `read`, `thumb`, `sync_manifest`.
   - `READWRITE`: Allows `write`, `delete`, and read operations.
3. **E2EE WAN Transport**:
   - Zero byte file transfer occurs on Cloudflare Workers.
   - WAN transfers require DTLS v1.2 / v1.3 via WebRTC DataChannel.

---

## 6. Cloudflare Signaling & Presence Architecture
1. **Sharded Durable Objects**:
   - Presence is sharded across 16 Durable Object shards based on device ID hash to prevent single-object bottlenecks.
2. **Ed25519 Challenge-Response Presence Authentication**:
   - Presence connections authenticate via Ed25519 signature:
     `nasend-presence-auth-v1:{device_id}:{nonce}:{timestamp}`
   - Socket hijacking prevention: Existing active sockets cannot be stolen by forged device IDs.
3. **Scoped Discovery (No Global Device Leak)**:
   - `/api/presence/query` only returns presence status for devices in the authenticated caller's paired trust list.
4. **WebSocket Hibernation Lifecycle**:
   - `getWebSockets()` reconstructs active peer sockets upon hibernation wakeup.
   - Serialized WebSocket attachments persist peer roles (`initiator` vs `joiner`).
   - Alarms ensure strict 5-minute room TTL and prevent expired codes from reopening.
