# Nasend Security Hardening & Implementation Plan

This implementation plan maps all security, data-integrity, transfer, Durable Object, and feature requirements across the 10 sequential phases to specific files, functions, protocols, and tests.

---

## Environment & Build Configuration Baseline

All Phase 0 baselines have been verified:
- **`apps/site`**: `npm run build` (success, chunk size < 500kB) and `npm run lint` (0 errors, 0 warnings).
- **`apps/windows`**: `npm run build` (success).
- **`server/cloudflare`**: `tsc -p tsconfig.json --noEmit` (0 errors).
- **`apps/windows/src-tauri`**: `cargo check` (success using bundled MSVC/xwin environment: `tools\bin` and `tools\xwin-root` via `$env:LIB`).
- **`apps/android`**: `.\gradlew.bat assembleDebug` and `testDebugUnitTest` (success).

---

## Phase 1: Identity and Pairing Security

### Objectives & Requirements
1. Generate real Ed25519 keypair on first launch.
2. Store public key in ordinary application data (hex-encoded).
3. Protect private key with platform-native secure storage:
   - **Windows**: DPAPI (`CryptProtectData` / `CryptUnprotectData` via `windows-sys`).
   - **Android**: Android Keystore (`AndroidKeyStore`, KeyGenParameterSpec for Ed25519 / KeyPairGenerator).
4. Strictly forbid logging, serialization, relaying, or returning private keys.
5. Detect legacy random-byte identities, require re-pair, and reject them as invalid Ed25519 keys.
6. Enforce strict public key validation (32 bytes / 64 hex characters) and non-empty metadata at trust boundaries.
7. Implement signed pairing transcript binding:
   - `version` (1)
   - `pairing_code` (normalized Crockford Base32)
   - `initiator_device_id`, `joiner_device_id`
   - `initiator_pubkey`, `joiner_pubkey`
   - `initiator_role`, `joiner_role`
   - `initiator_nonce`, `joiner_nonce` (32 bytes CSPRNG each)
   - `created_at`, `expires_at` (5 min TTL)
   - `initiator_sig`, `joiner_sig` (Ed25519 signatures over canonical transcript bytes)
8. Pairing codes: CSPRNG, Crockford Base32 (`ABCDEFGHJKMNPQRSTVWXYZ23456789`), 5-minute TTL, single-use, burned after pairing or cancellation.

### Files to Modify / Create
- `packages/protocol/src/types.ts`: Define `SignedPairingTranscript`, `PairingExchangeMessage`, `PairingProof`.
- `packages/protocol/src/types.rs`: Serde structs for transcripts, signatures, nonces.
- `packages/protocol/src/types.kt`: Kotlin `data class` with `@Serializable` for pairing transcript and verification.
- `packages/protocol/protocol.md`: Document exact transcript canonicalization and message exchange sequence.
- `apps/windows/src-tauri/Cargo.toml`: Add `ed25519-dalek` (v2), `rand`, `windows-sys` (features `Win32_Security_Cryptography`).
- `apps/windows/src-tauri/src/identity.rs`: Real Ed25519 generation, DPAPI protection for private key (`identity.key.enc`), legacy random-byte detection.
- `apps/windows/src-tauri/src/pairing.rs`: Signed transcript generation, exchange, and mutual verification.
- `apps/android/app/src/main/kotlin/com/nas/app/pairing/DeviceIdentity.kt`: Ed25519 key generation using Android Keystore / Java security, legacy detection.
- `apps/android/app/src/main/kotlin/com/nas/app/pairing/PairingManager.kt`: Signed transcript verification and pinning.

---

## Phase 2: LAN Endpoint Authentication and Authorization

### Objectives & Requirements
1. Require authenticated device sessions for `/api/list`, `/api/stat`, `/api/read`, `/api/write`, `/api/thumb`, `/api/sync_manifest`.
2. Limit `/api/info` to non-sensitive metadata (device ID, name, version, pairing status; no shared paths or internal details).
3. Restrict `/api/pair` to active pairing mode only with single-use session tokens.
4. Issue expiring session credentials (`Nasend-Session <token>`) following mutual cryptographic handshake.
5. Enforce nonce replay protection and immediate session revocation upon device unpairing/revocation.
6. Standardize error codes (`401 Unauthorized`, `403 Forbidden`, `404 Not Found`, `409 Conflict`, `416 Range Not Satisfiable`) with opaque JSON messages.
7. Restrict CORS to narrow local/Tauri origins.

---

## Phase 3: Cloudflare Signaling & Remote-Access Security

### Objectives & Requirements
1. Zero file content or filename forwarding through Cloudflare (WebRTC signaling and presence only).
2. Challenge-response Ed25519 authentication for WebSocket presence.
3. Proper WebSocket Hibernation restoration (`ctx.getWebSockets()` and serialized tags).
4. Eviction-safe rate limiting and room cleanup using Durable Object alarms and storage.

---

## Phase 4: Filesystem Sandbox Hardening

### Objectives & Requirements
1. Component-by-component path canonicalization preventing sibling prefix attacks (`/share-other` vs `/share`).
2. Reject path traversal, UNC, Windows device names (`CON`, `PRN`, `AUX`, `NUL`, `COM1-9`, `LPT1-9`).
3. For uploads, validate the nearest existing ancestor directory against share roots.

---

## Phase 5: Transfer Correctness & Scalability

### Objectives & Requirements
1. Chunked binary streaming with bounded memory (16–64 KB frames).
2. Resumable uploads writing to `.part` files with SHA-256 integrity validation and atomic rename.
3. Resumable downloads honoring HTTP `Range` headers and `206 Partial Content`.

---

## Phase 6: Sync Correctness

### Objectives & Requirements
1. Keep-both conflict resolution: `<filename>.conflict-<device_id>-<timestamp>.<ext>`.
2. Sync activity logging and transactional file operations.

---

## Phase 7: Real Thumbnails

### Objectives & Requirements
1. On-demand generation of downscaled JPEG thumbnails (max 200x200).
2. Dedicated cache directory with LRU / size bounds.

---

## Phase 8: User-Facing Features

### Objectives & Requirements
1. Complete Transfer Manager UI (active transfers, speed, pause/resume, cancel).
2. Security Center (trusted devices, public keys, revocation, key rotation).
3. Sync Dashboard (monitored folders, conflict resolution log).

---

## Phase 9 & 10: Verification, Automated Tests, Documentation

### Objectives & Requirements
1. Comprehensive protocol unit tests in Rust, TypeScript, and Kotlin.
2. Synchronized `protocol.md`, `README.md`, and security docs on public site.
