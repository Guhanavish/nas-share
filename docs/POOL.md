# Nasend Pool architecture

## Product model

The Pool is a **virtual view** over files that stay on their original devices. The phone is the Pool host and coordinator. Windows PCs, other phones, and TVs are Pool nodes. The host never copies all node files into itself to make the view look unified.

Namespace:

```text
Pool/
├── Phone/
│   └── Shared folders...
├── Windows PC/
│   └── Shared folders...
└── Tablet/
    └── Shared folders...
```

Each entry keeps `source_device_id` and `source_path` internally. Identical names on two nodes remain separate under their own device folders.

Pool membership is stored on the host separately from pairing/trust. Pairing alone never adds a node to the Pool. Removing a node from the Pool keeps its pairing and its files.

## Request path

Windows client → phone host → target node:

1. Windows authenticates to the phone with the existing LAN Ed25519 challenge/response (`POST /api/auth/challenge`, `POST /api/auth/verify`). The phone verifies the signature against the pinned public key and rejects revoked devices.
2. Windows calls `GET /api/pool/nodes`, `GET /api/pool/list?path=...`, `GET /api/pool/stat?path=...`, or `GET /api/pool/read?path=...&offset=...&len=...` with the bearer session token.
3. The phone resolves the virtual path to a Pool node plus a source-relative path. It never exposes arbitrary filesystem paths.
4. If the node is the phone itself, the host serves the file through `PathSecurity` and its enabled shared folders.
5. If the node is remote, the host prefers authenticated LAN FileProto (`/api/list`, `/api/stat`, `/api/read`) when the node is reachable on the LAN. Otherwise it uses the authenticated WebRTC DataChannel (`fileproto_req` with `list`, `stat`, `read`).
6. File bytes, paths, names, and directory listings travel directly between authorized peers. Cloudflare carries only presence and WebRTC signaling (`offer`, `answer`, `ice`), never file data or file metadata.
7. The host applies each node's shared-folder ACL from the node itself; it never upgrades a read-only share to writable.
8. A failed node produces an actionable error for that node only. Other nodes remain browsable.

## Security boundaries

- Pool membership requires an existing non-revoked trusted-device record.
- All `/api/pool/*` requests require a validated session; revocation is checked for new and active sessions.
- Paths are parsed into canonical components. Traversal, UNC, drive-qualified, URL-encoded traversal, symlink escape, and sibling-prefix attacks are rejected before routing.
- Listing results, read chunks, and concurrent transfers are bounded.
- Downloads write to a temporary part file and only replace the destination after the full transfer verifies.

## Supported transports

| Transport | Paths | Authentication |
|---|---|---|
| LAN HTTP :8743 | `/api/list`, `/api/stat`, `/api/read` | `nasend-lan-auth-v1` Bearer session |
| WebRTC DataChannel | `fileproto_req` ops `list`, `stat`, `read` | `nasend-datachannel-auth-v2` mutual challenge |
| Cloudflare Worker | presence, signaling only | Ed25519 presence auth + scoped grants |

## Offline behavior

The host marks a node offline when neither LAN nor WebRTC is reachable. Cached listings, if any, are labeled stale and cannot be used for operations. Refresh re-probes nodes and recovers them without re-adding membership.
