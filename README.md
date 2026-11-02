# Nasend — Sovereign Device-as-NAS Ecosystem

> Every device is both **server** (shares folders) and **client** (browses others).
> Like Syncthing + LAN-Share + DropStream combined. Zero cloud storage, no accounts, hardware-backed cryptography, $0 operating cost.

## Architecture

```
┌──────────────────────┐         ┌──────────────────────┐
│     Android Phone    │  LAN    │     Windows PC       │
│  ┌────────────────┐  │◄──────►│  ┌────────────────┐  │
│  │ Ktor HTTP :8743│  │ mDNS   │  │ Axum HTTP :8743│  │
│  │ FileProto API  │  │ direct │  │ FileProto API  │  │
│  │ Auth Sessions  │  │ Ed25519│  │ Auth Sessions  │  │
│  └────────────────┘  │        │  └────────────────┘  │
│  ┌────────────────┐  │  WAN   │  ┌────────────────┐  │
│  │ WebRTC DC      │◄─┼──────►─┼─►│ WebRTC DC      │  │
│  │ DTLS encrypted │  │signaling│  │ DTLS encrypted │  │
│  └────────────────┘  │  only  │  └────────────────┘  │
└──────────────────────┘   │    └──────────────────────┘
                           │
                    ┌──────┴───────┐
                    │  Cloudflare  │
                    │  Worker+DO   │
                    │  (signaling) │
                    │  zero bytes  │
                    └──────────────┘
```

## Monorepo Structure

| Path | Description |
|------|-------------|
| `packages/protocol/` | Shared FileProto types (TS, Kotlin, Rust) + wire specification |
| `server/cloudflare/` | Sharded Signaling Worker + Durable Object Room & Presence |
| `apps/android/` | Android & Android TV app (Kotlin + Jetpack Compose + Keystore) |
| `apps/windows/` | Windows app (Tauri v2 + Rust Axum + DPAPI + React) |
| `apps/site/` | Public website, security whitepaper, and documentation |
| `scripts/` | E2E integration and security test suites |

## Quick Start

### 1. Deploy Signaling Server
```bash
cd server/cloudflare
npm install
npx wrangler deploy
```

### 2. Build Android App
```bash
cd apps/android
./gradlew assembleDebug
# Install APK from app/build/outputs/apk/debug/
```

### 3. Build Windows App
```bash
cd apps/windows
npm install
cargo tauri build
# Installer at src-tauri/target/release/bundle/nsis/
```

## Security & Architectural Guarantees

- **Ed25519 Hardware-Protected Identities**:
  - **Windows**: Master private key protected using Windows Data Protection API (DPAPI via `CryptProtectData` / `CryptUnprotectData`).
  - **Android**: Master private key protected using Android Keystore with hardware-backed AES-256-GCM encryption.
  - Private key material is never logged, serialized, or transmitted.
- **Signed Mutual Pairing Transcript**:
  - 8-character single-use Crockford Base32 pairing code (`XXXX-XXXX`, 5-minute TTL).
  - Both devices sign a canonical transcript binding protocol version, code, device IDs, public keys, roles, nonces, and timestamps.
- **LAN Endpoint Authentication**:
  - Challenge-response handshake (`/api/auth/challenge` and `/api/auth/verify`) issues expiring bearer session tokens (TTL 3600s).
  - All file mutation and read endpoints require valid session tokens.
  - Calling `revoke_device` immediately purges active sessions.
- **Sharded Cloudflare Signaling (Zero File Transit)**:
  - Presence sharded across 16 Durable Object shards with Ed25519 challenge-response authentication.
  - WebSockets utilize Cloudflare Hibernation API with strict 2-peer room caps.
  - Zero file bytes, filenames, or file paths ever touch Cloudflare servers.
- **Canonical Filesystem Sandboxing**:
  - Component-wise canonicalization prevents path traversal (`..`), UNC paths, drive letters, and Windows reserved device names (`CON`, `PRN`, `AUX`, `NUL`).
  - Resolves nearest existing ancestor to enforce share boundaries on upload targets.
- **Resumable Chunked Transfers with SHA-256**:
  - Writes staged to `.part` and `.meta.json` files with strict chunk offset, gap, and overlap validation.
  - Final chunk verified against declared SHA-256 digest before atomic rename.
- **Three-Way Hash Synchronization & Tombstones**:
  - Synchronizes changes by comparing base, local, and remote SHA-256 digests in SQLite `sync_history`.
  - Propagates file deletions cleanly via tombstones without file resurrection.
  - Concurrent modifications preserved using Keep-Both policy (`<stem>.conflict-<device-id>-<timestamp>.<ext>`).
- **Decompression-Bomb Safe Thumbnails**:
  - Bounds check inspects image headers and rejects dimensions over 8192x8192 prior to decoding.
  - Aspect-ratio preserving downscaling to 200x200 with 50MB LRU disk caching.

## Features & Implementation Status

- [x] **Phase 0**: Baseline builds & multi-platform architecture verification
- [x] **Phase 1**: Real Ed25519 identities with DPAPI & Keystore platform security
- [x] **Phase 2**: Authenticated LAN endpoints, challenge-response sessions, and instant revocation
- [x] **Phase 3**: Sharded Cloudflare presence, WebRTC DataChannels, and zero payload transit
- [x] **Phase 4**: Canonical filesystem sandbox hardening against adversarial path traversal
- [x] **Phase 5**: Resumable chunked transfers with offset validation, SHA-256 verification, and atomic rename
- [x] **Phase 6**: Three-way hash synchronization, tombstone tracking, and keep-both conflict preservation
- [x] **Phase 7**: Decompression-bomb safe 200x200 thumbnail downscaling and LRU disk caching
- [x] **Phase 8**: User-facing feature completion: Transfer Manager with speed/ETA, Cryptographic Identity card, and Conflict Resolution UI
- [x] **Phase 9**: Full automated regression and security test suites across all platforms
- [x] **Phase 10**: Documentation & security claims alignment

## License

MIT
