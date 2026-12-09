import { Link } from "react-router-dom";
import { Breadcrumbs } from "../components/Breadcrumbs";
import { useMeta } from "../lib/meta";
import { GITHUB_REPO } from "../lib/site";

export function Security() {
  useMeta({
    title: "Security & Architecture — NASend",
    description: "Technical security architecture, DPAPI/Keystore Ed25519 protection, and FileProto specification for NASend.",
    path: "/security",
  });

  return (
    <div className="mx-auto max-w-4xl px-6 py-16 space-y-12 bg-[#F4F1EA] text-[#161A22]">
      <Breadcrumbs trail={[{ label: "Security" }]} />

      <div className="space-y-4">
        <div className="font-mono text-[11px] uppercase tracking-wider text-[#6A7078]">
          Security &amp; Protocol Model
        </div>
        <h1 className="font-display text-3xl sm:text-4xl font-semibold tracking-tight text-[#161A22]">
          Security Architecture
        </h1>
        <p className="text-base text-[#6A7078] leading-relaxed max-w-2xl font-sans">
          NASend is built on the core principle that files move directly between sovereign devices without leaving copies on intermediate servers. Every transaction is authenticated cryptographically using hardware-protected keys.
        </p>
      </div>

      <div className="space-y-10 text-sm leading-relaxed text-[#6A7078]">
        {/* Section 1: The FileProto Protocol */}
        <section className="space-y-3 border-t border-[#DDD6C6] pt-8">
          <h2 className="font-display text-xl font-semibold text-[#161A22]">
            1. The FileProto Protocol
          </h2>
          <p className="font-sans">
            All file exchange is governed by the <strong className="text-[#161A22]">FileProto</strong> specification. FileProto operates symmetrically across two transports:
          </p>
          <ul className="list-disc pl-5 space-y-1.5 font-mono text-xs">
            <li>
              <span className="text-[#161A22]">LAN Transport:</span> HTTP/1.1 REST-style endpoints over direct TCP sockets on port <code className="code-inline">8743</code> with challenge-response bearer token authentication.
            </li>
            <li>
              <span className="text-[#161A22]">WAN Transport:</span> WebRTC DataChannels using DTLS frame streaming negotiated through ephemeral Cloudflare signaling.
            </li>
          </ul>
          <p className="text-xs pt-1 font-sans">
            Specification source:{" "}
            <a
              href={`https://github.com/${GITHUB_REPO}/blob/master/packages/protocol/protocol.md`}
              target="_blank"
              rel="noopener noreferrer"
              className="text-[#1E4FD8] hover:underline"
            >
              packages/protocol/protocol.md on GitHub ↗
            </a>
          </p>
        </section>

        {/* Section 2: Identity & Hardware Key Protection */}
        <section className="space-y-3 border-t border-[#DDD6C6] pt-8">
          <h2 className="font-display text-xl font-semibold text-[#161A22]">
            2. Platform-Protected Ed25519 Identities &amp; Pairing Transcripts
          </h2>
          <p className="font-sans">
            On first startup, each device generates a real Ed25519 keypair consisting of a 32-byte public key and private key. Private key material is never stored in plaintext, never logged, and never transmitted:
          </p>
          <ul className="list-disc pl-5 space-y-1.5 font-mono text-xs">
            <li>
              <span className="text-[#161A22]">Windows:</span> Encrypted using Windows Data Protection API (<code className="code-inline">DPAPI</code> via <code className="code-inline">CryptProtectData</code>).
            </li>
            <li>
              <span className="text-[#161A22]">Android:</span> Encrypted using Android Keystore with hardware-backed AES-256-GCM master keys.
            </li>
          </ul>
          <p className="font-sans">
            When pairing, devices exchange an 8-character Crockford Base32 token (e.g. <code className="code-inline">K7M2-Q9XD</code>). Both devices assemble and cryptographically sign a mutual <strong className="text-[#161A22]">Pairing Transcript</strong> binding the pairing code, device IDs, public keys, roles, random 32-byte nonces, and 5-minute expiration timestamps. Codes are burned immediately upon use or cancellation.
          </p>
        </section>

        {/* Section 3: LAN Authentication & Instant Revocation */}
        <section className="space-y-3 border-t border-[#DDD6C6] pt-8">
          <h2 className="font-display text-xl font-semibold text-[#161A22]">
            3. Authenticated LAN Endpoints &amp; Instant Session Revocation
          </h2>
          <p className="font-sans">
            All protected LAN endpoints (<code className="code-inline">/api/list</code>, <code className="code-inline">/api/stat</code>, <code className="code-inline">/api/read</code>, <code className="code-inline">/api/write</code>, <code className="code-inline">/api/thumb</code>, <code className="code-inline">/api/sync_manifest</code>) require an authenticated bearer session token.
          </p>
          <p className="font-sans">
            Sessions are established via an Ed25519 challenge-response handshake (<code className="code-inline">/api/auth/challenge</code> and <code className="code-inline">/api/auth/verify</code>) with a 60-second replay-protected challenge window. When a user revokes trust for a device, all active session tokens bound to that device ID are invalidated immediately in memory.
          </p>
        </section>

        {/* Section 4: Sharded Cloudflare Presence (Zero File Transit) */}
        <section className="space-y-3 border-t border-[#DDD6C6] pt-8">
          <h2 className="font-display text-xl font-semibold text-[#161A22]">
            4. Sharded Cloudflare Signaling &amp; Zero File Payload Transit
          </h2>
          <p className="font-sans">
            To establish WebRTC connections across NAT boundaries without centralized data exposure, an ephemeral Cloudflare Worker orchestrates signaling:
          </p>
          <div className="p-5 rounded-xl border border-[#DDD6C6] bg-[#FFFFFF] space-y-2.5 text-xs font-mono">
            <span className="text-[#1E4FD8] font-medium block">
              Strict Signaling Boundary Guarantees:
            </span>
            <ul className="space-y-1.5 text-[#6A7078]">
              <li>✓ Presence state sharded across 16 Durable Object shards based on device ID hashes</li>
              <li>✓ Presence connections authenticate via Ed25519 challenge-response signatures</li>
              <li>✓ Scoped discovery returns presence only for authorized paired devices (no global device lists)</li>
              <li>✓ Signaling rooms strictly capped at 2 authenticated participants with 5-minute room TTLs</li>
            </ul>
            <span className="text-[#161A22] font-medium block pt-2">
              Absolute Invariant: Zero File Data Through Cloudflare:
            </span>
            <ul className="space-y-1.5 text-[#6A7078]">
              <li>✗ No file contents, file chunks, or binary streams ever pass through Cloudflare</li>
              <li>✗ No filenames, folder paths, or directory manifests are ever transmitted to Cloudflare</li>
              <li>✗ All remote file operations take place exclusively over DTLS-encrypted WebRTC DataChannels</li>
            </ul>
          </div>
        </section>

        {/* Section 5: Filesystem Sandboxing */}
        <section className="space-y-3 border-t border-[#DDD6C6] pt-8">
          <h2 className="font-display text-xl font-semibold text-[#161A22]">
            5. Canonical Filesystem Sandbox Hardening
          </h2>
          <p className="font-sans">
            Both Windows (Rust) and Android (Kotlin) servers enforce component-wise canonical path resolution:
          </p>
          <ul className="list-disc pl-5 space-y-1.5 font-mono text-xs">
            <li>Rejection of path traversal (<code className="code-inline">..</code>), drive letters, UNC prefixes, and NUL bytes.</li>
            <li>Rejection of Windows reserved device names (<code className="code-inline">CON</code>, <code className="code-inline">PRN</code>, <code className="code-inline">AUX</code>, <code className="code-inline">NUL</code>, <code className="code-inline">COM1-9</code>, <code className="code-inline">LPT1-9</code>).</li>
            <li>Nearest existing ancestor validation for non-existent upload targets to guarantee confinement before writes occur.</li>
          </ul>
        </section>

        {/* Section 6: Resumable Transfers & Integrity */}
        <section className="space-y-3 border-t border-[#DDD6C6] pt-8">
          <h2 className="font-display text-xl font-semibold text-[#161A22]">
            6. Resumable Chunked Transfers &amp; SHA-256 Integrity Verification
          </h2>
          <p className="font-sans">
            Transfers stream in 16 KB to 64 KB chunks. Incomplete uploads are written to unique <code className="code-inline">.part</code> files with persistent <code className="code-inline">.meta.json</code> records. Chunk offsets, gaps, and overlaps are validated strictly. Upon completion, the entire file is verified against its declared SHA-256 digest before atomic replacement of the destination file.
          </p>
        </section>

        {/* Section 7: Three-Way Sync & Conflict Preservation */}
        <section className="space-y-3 border-t border-[#DDD6C6] pt-8">
          <h2 className="font-display text-xl font-semibold text-[#161A22]">
            7. Three-Way Hash Synchronization &amp; Tombstone Deletion
          </h2>
          <p className="font-sans">
            Folder sync tracks base, local, and remote SHA-256 hashes in a SQLite <code className="code-inline">sync_history</code> table, avoiding reliance on system clock timestamps. File deletions propagate via persistent tombstones to prevent resurrection. Concurrent modifications preserve both versions under a Keep-Both policy (<code className="code-inline">&lt;filename&gt;.conflict-&lt;device-id&gt;-&lt;timestamp&gt;.&lt;ext&gt;</code>).
          </p>
        </section>

        {/* Section 8: Decompression-Bomb Safe Thumbnails */}
        <section className="space-y-3 border-t border-[#DDD6C6] pt-8">
          <h2 className="font-display text-xl font-semibold text-[#161A22]">
            8. Decompression-Bomb Safe Image Thumbnails
          </h2>
          <p className="font-sans">
            Image thumbnail requests (<code className="code-inline">/api/thumb</code>) inspect image dimensions before allocating memory. Any image exceeding 8,192 x 8,192 pixels is safely rejected. Valid images are downscaled to 200x200 preserving aspect ratios and cached in a dedicated 50 MB LRU disk cache directory.
          </p>
        </section>

        <div className="border-t border-[#DDD6C6] pt-6 flex items-center justify-between text-xs font-mono">
          <Link to="/" className="text-[#1E4FD8] hover:underline">
            ← Return to Home
          </Link>
          <Link to="/docs" className="text-[#1E4FD8] hover:underline">
            View setup documentation →
          </Link>
        </div>
      </div>
    </div>
  );
}
