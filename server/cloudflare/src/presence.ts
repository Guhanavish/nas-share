// =============================================================================
// NAS Presence + WebRTC Signaling — Durable Object (Sharded)
// =============================================================================
// Responsibilities:
//  1. Presence with mandatory Ed25519 challenge-response authentication.
//  2. Device-scoped presence query (never exposes public global device list).
//  3. WebRTC signaling forwarding (offer/answer/ice only; ZERO file contents).
//  4. Cross-shard signaling routing across shards (shard_0..shard_15) with ACKs.
//  5. Fully implements Cloudflare WebSocket Hibernation API.
// =============================================================================

export interface Env {
  ROOM: DurableObjectNamespace;
  PRESENCE: DurableObjectNamespace;
  STUN_URL?: string;
  TURN_URL?: string;
  TURN_KEY?: string;
}

export interface PresenceAttachment {
  stage: "awaiting_auth" | "authenticated";
  deviceId: string;
  deviceName?: string;
  pubkey?: string;
  challengeNonce: string;
  challengeTimestamp: number;
  lastPing: number;
  rateCount?: number;
  rateWindowStart?: number;
}

const PING_TIMEOUT_MS = 90_000;
const AUTH_TIMEOUT_MS = 15_000;
const MAX_SIGNAL_BYTES = 64 * 1024; // 64KB max for WebRTC signaling (zero file payload)

export function getPresenceShardName(deviceId: string): string {
  let hash = 0;
  for (let i = 0; i < deviceId.length; i++) {
    hash = (hash * 31 + deviceId.charCodeAt(i)) >>> 0;
  }
  return `shard_${hash % 16}`;
}

function hexToBytes(hex: string): Uint8Array {
  const clean = hex.trim().toLowerCase();
  const bytes = new Uint8Array(clean.length / 2);
  for (let i = 0; i < clean.length; i += 2) {
    bytes[i / 2] = parseInt(clean.substring(i, i + 2), 16);
  }
  return bytes;
}

export async function verifyEd25519(pubkeyHex: string, message: Uint8Array, sigHex: string): Promise<boolean> {
  try {
    const pubkeyBytes = hexToBytes(pubkeyHex);
    if (pubkeyBytes.length !== 32) return false;
    const sigBytes = hexToBytes(sigHex);
    if (sigBytes.length !== 64) return false;

    let cryptoKey: CryptoKey;
    try {
      cryptoKey = await crypto.subtle.importKey(
        "raw",
        pubkeyBytes,
        { name: "NODE-ED25519", namedCurve: "NODE-ED25519" },
        false,
        ["verify"]
      );
    } catch {
      cryptoKey = await crypto.subtle.importKey(
        "raw",
        pubkeyBytes,
        { name: "Ed25519" },
        false,
        ["verify"]
      );
    }

    return await crypto.subtle.verify(
      cryptoKey.algorithm.name,
      cryptoKey,
      sigBytes,
      message
    );
  } catch {
    return false;
  }
}

export function isValidSignalPayload(signal: unknown): boolean {
  if (!signal || typeof signal !== "object" || Array.isArray(signal)) return false;
  const s = signal as Record<string, unknown>;
  const type = s.type;

  // Strict allowlist: unknown fields are rejected, so no file metadata or
  // arbitrary data can ride along with signaling.
  const only = (allowed: string[]): boolean =>
    Object.keys(s).every((k) => allowed.includes(k));

  if (type === "offer" || type === "answer") {
    if (!only(["type", "sdp"])) return false;
    if (typeof s.sdp !== "string") return false;
    const sdp = s.sdp as string;
    return sdp.length > 0 && sdp.length <= 64 * 1024;
  }
  if (type === "ice") {
    if (!only(["type", "candidate", "sdpMid", "sdpMLineIndex", "sdp_mid", "sdp_m_line_index"])) {
      return false;
    }
    if (typeof s.candidate !== "string") return false;
    return (s.candidate as string).length <= 4096;
  }
  return false;
}

export async function deriveDeviceId(pubkeyHex: string): Promise<string> {
  const clean = pubkeyHex.trim().toLowerCase();
  const bytes = hexToBytes(clean);
  const hash = await crypto.subtle.digest("SHA-256", bytes);
  const hashBytes = new Uint8Array(hash);
  const hex = Array.from(hashBytes.slice(0, 16))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20, 32)}`;
}

/**
 * A device id is only meaningful if it is derived from its key, or pinned to
 * it during an authenticated connection. Self-asserted ids must not authorize
 * anything (query, revoke, forward).
 */
export async function callerIdMatchesPubkey(
  storage: DurableObjectStorage,
  deviceId: string,
  pubkeyHex: string
): Promise<boolean> {
  const key = (pubkeyHex ?? "").toLowerCase();
  if (!deviceId || !/^[0-9a-f]{64}$/.test(key)) return false;
  const derived = await deriveDeviceId(key);
  if (deviceId.toLowerCase() === derived.toLowerCase()) return true;
  const pinned = await storage.get<string>(`pinned_pubkey:${deviceId}`);
  return !!pinned && pinned.toLowerCase() === key;
}

export interface AuthorizationGrant {
  target_device_id: string;
  caller_device_id: string;
  target_pubkey: string;
  expires_at: number;
  signature: string;
}

export async function verifyAuthorizationGrant(
  grant: AuthorizationGrant,
  callerDeviceId: string,
  callerPubkey: string,
  targetPubkey: string | null
): Promise<boolean> {
  if (
    !grant ||
    typeof grant !== "object" ||
    !grant.target_device_id ||
    !grant.caller_device_id ||
    !grant.target_pubkey ||
    !grant.signature ||
    typeof grant.expires_at !== "number"
  ) {
    return false;
  }
  if (grant.caller_device_id !== callerDeviceId) return false;
  if (Date.now() > grant.expires_at) return false;
  // A grant must be bound to the target's real key. Verifying against the
  // key embedded in the grant itself lets any device forge one.
  if (!targetPubkey) return false;
  if (grant.target_pubkey.toLowerCase() !== targetPubkey.toLowerCase()) return false;

  const canonical = `nasend-auth-grant-v1:${grant.target_device_id}:${grant.caller_device_id}:${callerPubkey.toLowerCase()}:${grant.expires_at}`;
  return await verifyEd25519(
    targetPubkey,
    new TextEncoder().encode(canonical),
    grant.signature
  );
}

export class Presence implements DurableObject {
  private state: DurableObjectState;
  private env: Env;

  constructor(state: DurableObjectState, env: unknown) {
    this.state = state;
    this.env = env as Env;
  }

  async fetch(request: Request): Promise<Response> {
    const url = new URL(request.url);

    // WebSocket attach
    if (url.pathname === "/ws") {
      if (request.headers.get("Upgrade") !== "websocket") {
        return new Response(JSON.stringify({ error: "Expected WebSocket" }), {
          status: 426,
          headers: { "Content-Type": "application/json" },
        });
      }

      const device = url.searchParams.get("device") ?? "";
      if (!device || !/^[A-Za-z0-9_-]{1,64}$/.test(device)) {
        return new Response(JSON.stringify({ error: "Invalid device id" }), {
          status: 400,
          headers: { "Content-Type": "application/json" },
        });
      }

      // Check if this device already has an active, authenticated connection
      const activeSockets = this.state.getWebSockets();
      for (const sock of activeSockets) {
        const att = sock.deserializeAttachment() as PresenceAttachment | null;
        if (att && att.deviceId === device && att.stage === "authenticated") {
          return new Response(
            JSON.stringify({ error: "Device already connected" }),
            { status: 409, headers: { "Content-Type": "application/json" } }
          );
        }
      }

      const now = Date.now();
      const challengeNonce = crypto.randomUUID().replace(/-/g, "") + crypto.randomUUID().replace(/-/g, "");
      const pair = new WebSocketPair();
      const [client, server] = [pair[0], pair[1]];

      const attachment: PresenceAttachment = {
        stage: "awaiting_auth",
        deviceId: device,
        challengeNonce,
        challengeTimestamp: now,
        lastPing: now,
      };

      server.serializeAttachment(attachment);
      this.state.acceptWebSocket(server, [device]);

      // Schedule sweeper alarm if not scheduled
      const alarm = await this.state.storage.getAlarm();
      if (alarm === null) {
        await this.state.storage.setAlarm(now + 30_000);
      }

      // Issue challenge to client immediately
      server.send(
        JSON.stringify({
          type: "auth_challenge",
          nonce: challengeNonce,
          timestamp: now,
        })
      );

      return new Response(null, { status: 101, webSocket: client });
    }

    // Revoke device authorization
    if (url.pathname === "/revoke" && request.method === "POST") {
      const body = (await request.json().catch(() => null)) as {
        revoker_device_id?: string;
        revoker_pubkey?: string;
        revoked_device_id?: string;
        timestamp?: number;
        signature?: string;
      } | null;

      if (!body?.revoker_device_id || !body?.revoker_pubkey || !body?.revoked_device_id || !body?.signature || typeof body?.timestamp !== "number") {
        return new Response(JSON.stringify({ error: "Missing required revocation fields" }), { status: 400 });
      }

      if (Math.abs(Date.now() - body.timestamp) > 60_000) {
        return new Response(JSON.stringify({ error: "Revocation request expired" }), { status: 401 });
      }

      const canonical = `nasend-presence-revoke-v1:${body.revoker_device_id}:${body.revoked_device_id}:${body.timestamp}`;
      const valid = await verifyEd25519(body.revoker_pubkey, new TextEncoder().encode(canonical), body.signature);
      if (!valid) {
        return new Response(JSON.stringify({ error: "Invalid revocation signature" }), { status: 401 });
      }
      // Only the real owner of the revoker id may revoke on its behalf.
      if (!(await callerIdMatchesPubkey(this.state.storage, body.revoker_device_id, body.revoker_pubkey))) {
        return new Response(JSON.stringify({ error: "Revoker id does not match public key" }), { status: 403 });
      }

      await this.state.storage.put(`revoked:${body.revoker_device_id}:${body.revoked_device_id}`, true);
      return new Response(JSON.stringify({ ok: true, revoked: true }), {
        headers: { "Content-Type": "application/json" },
      });
    }

    // Identity lookup: the key bound to a device id on its own shard.
    if (url.pathname === "/identity" && request.method === "POST") {
      const body = (await request.json().catch(() => null)) as { device_id?: string } | null;
      const id = body?.device_id ?? "";
      let pubkey = id ? await this.state.storage.get<string>(`pinned_pubkey:${id}`) : undefined;
      if (!pubkey && id) {
        for (const sock of this.state.getWebSockets()) {
          const att = sock.deserializeAttachment() as PresenceAttachment | null;
          if (att?.stage === "authenticated" && att.deviceId === id && att.pubkey) {
            pubkey = att.pubkey;
            break;
          }
        }
      }
      return new Response(
        JSON.stringify(pubkey ? { ok: true, device_id: id, pubkey } : { ok: false }),
        { headers: { "Content-Type": "application/json" } }
      );
    }

    // Authenticated status check from other shards/workers
    if (url.pathname === "/status" && request.method === "POST") {
      const body = (await request.json().catch(() => null)) as {
        caller_device_id?: string;
        caller_pubkey?: string;
        device_ids?: string[];
        authorization_grants?: Record<string, AuthorizationGrant> | AuthorizationGrant[];
      } | null;
      const callerId = body?.caller_device_id ?? "";
      const callerPubkey = body?.caller_pubkey ?? "";
      const requestedIds = new Set(body?.device_ids ?? []);
      const grants = new Map<string, AuthorizationGrant>();
      if (Array.isArray(body?.authorization_grants)) {
        for (const g of body.authorization_grants) {
          if (g && g.target_device_id) grants.set(g.target_device_id, g);
        }
      } else if (body?.authorization_grants && typeof body.authorization_grants === "object") {
        for (const [tid, g] of Object.entries(body.authorization_grants)) {
          if (g) grants.set(tid, g);
        }
      }
      const onlineDevices: Array<{ device_id: string; device_name: string }> = [];

      for (const sock of this.state.getWebSockets()) {
        const att = sock.deserializeAttachment() as PresenceAttachment | null;
        if (att && att.stage === "authenticated" && requestedIds.has(att.deviceId)) {
          // The grant must be bound to this target's real key.
          const grant = grants.get(att.deviceId);
          if (
            !grant ||
            !callerPubkey ||
            !(await verifyAuthorizationGrant(grant, callerId, callerPubkey, att.pubkey ?? null))
          ) {
            continue;
          }
          // Check if target device has revoked caller
          const isRevoked = callerId
            ? await this.state.storage.get<boolean>(`revoked:${att.deviceId}:${callerId}`)
            : false;
          if (!isRevoked) {
            onlineDevices.push({
              device_id: att.deviceId,
              device_name: att.deviceName ?? att.deviceId,
            });
          }
        }
      }

      return new Response(JSON.stringify({ ok: true, devices: onlineDevices }), {
        headers: { "Content-Type": "application/json" },
      });
    }

    // Inter-shard WebRTC signal forwarding
    if (url.pathname === "/forward_signal" && request.method === "POST") {
      const body = (await request.json().catch(() => null)) as {
        from: string;
        from_pubkey?: string;
        to: string;
        signal: unknown;
        grant?: AuthorizationGrant;
      } | null;
      if (!body?.to || !body?.from || !isValidSignalPayload(body.signal)) {
        return new Response(JSON.stringify({ ok: false, delivered: false, error: "INVALID_FORWARD_SIGNAL" }), {
          status: 400,
          headers: { "Content-Type": "application/json" },
        });
      }

      // Internal endpoint: the caller's identity was authenticated on its own
      // shard; the grant below is what authorizes delivery to this target.
      // Check if target has revoked caller
      const isRevoked = await this.state.storage.get<boolean>(`revoked:${body.to}:${body.from}`);
      if (isRevoked) {
        return new Response(JSON.stringify({ ok: true, delivered: false, error: "REVOKED_ACCESS" }), {
          headers: { "Content-Type": "application/json" },
        });
      }

      for (const sock of this.state.getWebSockets()) {
        const targetAtt = sock.deserializeAttachment() as PresenceAttachment | null;
        if (targetAtt && targetAtt.deviceId === body.to && targetAtt.stage === "authenticated") {
          // Verify the grant against this socket's real key, never a
          // caller-asserted one.
          if (!body.grant || !body.from_pubkey) {
            return new Response(JSON.stringify({ ok: false, delivered: false, error: "UNAUTHORIZED_TARGET" }), {
              status: 403,
              headers: { "Content-Type": "application/json" },
            });
          }
          const grantValid = await verifyAuthorizationGrant(
            body.grant,
            body.from,
            body.from_pubkey,
            targetAtt.pubkey ?? null
          );
          if (!grantValid || body.grant.target_device_id !== body.to) {
            return new Response(JSON.stringify({ ok: false, delivered: false, error: "UNAUTHORIZED_TARGET" }), {
              status: 403,
              headers: { "Content-Type": "application/json" },
            });
          }
          try {
            sock.send(
              JSON.stringify({
                type: "signal",
                from: body.from,
                signal: body.signal,
              })
            );
            return new Response(JSON.stringify({ ok: true, delivered: true }), {
              headers: { "Content-Type": "application/json" },
            });
          } catch {
            // Target socket failed
          }
        }
      }

      return new Response(JSON.stringify({ ok: true, delivered: false }), {
        headers: { "Content-Type": "application/json" },
      });
    }

    return new Response("Not found", { status: 404 });
  }

  async webSocketMessage(ws: WebSocket, data: string | ArrayBuffer): Promise<void> {
    if (typeof data !== "string") return;

    if (data.length > MAX_SIGNAL_BYTES) {
      ws.send(JSON.stringify({ type: "error", payload: { code: "PAYLOAD_TOO_LARGE", message: "Signaling payload exceeds 64KB" } }));
      return;
    }

    let msg: Record<string, unknown>;
    try {
      msg = JSON.parse(data) as Record<string, unknown>;
    } catch {
      ws.send(JSON.stringify({ type: "error", payload: { code: "INVALID_JSON" } }));
      return;
    }

    const att = ws.deserializeAttachment() as PresenceAttachment | null;
    if (!att) {
      ws.close(1008, "Missing session attachment");
      return;
    }

    const now = Date.now();

    // 1. Unauthenticated socket: must respond to auth_challenge
    if (att.stage === "awaiting_auth") {
      if (msg.type !== "auth_response") {
        ws.send(
          JSON.stringify({
            type: "error",
            payload: { code: "UNAUTHORIZED", message: "Authentication required" },
          })
        );
        ws.close(1008, "Auth required");
        return;
      }

      const deviceId = String(msg.device_id ?? "");
      const pubkey = String(msg.pubkey ?? "");
      const signature = String(msg.signature ?? "");
      const deviceName = String(msg.device_name ?? deviceId);

      if (deviceId !== att.deviceId) {
        ws.send(JSON.stringify({ type: "error", payload: { code: "DEVICE_ID_MISMATCH" } }));
        ws.close(1008, "Device ID mismatch");
        return;
      }

      // Replay & expiry check (60 second window)
      if (Math.abs(now - att.challengeTimestamp) > 60_000) {
        ws.send(JSON.stringify({ type: "error", payload: { code: "CHALLENGE_EXPIRED" } }));
        ws.close(1008, "Challenge expired");
        return;
      }

      const canonical = `nasend-presence-auth-v1:${att.deviceId}:${att.challengeNonce}:${att.challengeTimestamp}`;
      const verified = await verifyEd25519(pubkey, new TextEncoder().encode(canonical), signature);

      if (!verified) {
        ws.send(JSON.stringify({ type: "error", payload: { code: "INVALID_SIGNATURE" } }));
        ws.close(1008, "Signature verification failed");
        return;
      }

      // Prevent duplicate device hijack
      for (const sock of this.state.getWebSockets()) {
        if (sock !== ws) {
          const otherAtt = sock.deserializeAttachment() as PresenceAttachment | null;
          if (otherAtt && otherAtt.deviceId === att.deviceId && otherAtt.stage === "authenticated") {
            ws.send(JSON.stringify({ type: "error", payload: { code: "ALREADY_CONNECTED" } }));
            ws.close(4009, "Device already active");
            return;
          }
        }
      }

      // Cryptographic binding & legacy migration check
      const derivedId = await deriveDeviceId(pubkey);
      if (att.deviceId.toLowerCase() !== derivedId.toLowerCase()) {
        // Already-paired device ID: check pinned public key in DO storage
        const pinned = await this.state.storage.get<string>(`pinned_pubkey:${att.deviceId}`);
        if (pinned && pinned.toLowerCase() !== pubkey.toLowerCase()) {
          ws.send(JSON.stringify({ type: "error", payload: { code: "DEVICE_ID_MISMATCH", message: "Device ID is pinned to a different public key" } }));
          ws.close(1008, "Device ID mismatch");
          return;
        }
        if (!pinned) {
          await this.state.storage.put(`pinned_pubkey:${att.deviceId}`, pubkey.toLowerCase());
        }
      }

      // Upgrade socket to authenticated
      att.stage = "authenticated";
      att.pubkey = pubkey.toLowerCase();
      att.deviceName = deviceName.slice(0, 64);
      att.lastPing = now;
      ws.serializeAttachment(att);

      console.log(JSON.stringify({ event: "presence_authenticated", device_id: att.deviceId, timestamp: now }));
      ws.send(JSON.stringify({ type: "auth_ok", ok: true }));
      return;
    }

    // Rate limit check: max 30 msgs / sec
    const windowStart = att.rateWindowStart ?? now;
    let count = att.rateCount ?? 0;
    if (now - windowStart < 1000) {
      count++;
      if (count > 30) {
        ws.send(JSON.stringify({ type: "error", payload: { code: "RATE_LIMITED", message: "Exceeded 30 messages per second limit" } }));
        return;
      }
      att.rateCount = count;
    } else {
      att.rateWindowStart = now;
      att.rateCount = 1;
    }
    ws.serializeAttachment(att);

    // 2. Authenticated operations only
    switch (msg.type) {
      case "ping": {
        att.lastPing = now;
        ws.serializeAttachment(att);
        ws.send(JSON.stringify({ type: "pong", payload: { ts: now } }));
        break;
      }

      // Scoped presence lookup for trusted devices with mandatory target authorization grant
      case "query_presence": {
        const requestedIds = Array.isArray(msg.target_device_ids)
          ? (msg.target_device_ids as string[])
          : [];
        const grantsInput = (msg.authorization_grants ?? msg.grants) as
          | Record<string, AuthorizationGrant>
          | AuthorizationGrant[]
          | undefined;

        const grantsMap = new Map<string, AuthorizationGrant>();
        if (Array.isArray(grantsInput)) {
          for (const g of grantsInput) {
            if (g && g.target_device_id) grantsMap.set(g.target_device_id, g);
          }
        } else if (grantsInput && typeof grantsInput === "object") {
          for (const [tid, g] of Object.entries(grantsInput)) {
            if (g) grantsMap.set(tid, g);
          }
        }

        const online: Array<{ device_id: string; device_name: string }> = [];
        if (att.pubkey) {
          for (const sock of this.state.getWebSockets()) {
            const targetAtt = sock.deserializeAttachment() as PresenceAttachment | null;
            if (targetAtt && targetAtt.stage === "authenticated" && requestedIds.includes(targetAtt.deviceId)) {
              const grant = grantsMap.get(targetAtt.deviceId);
              if (!grant) continue;
              const isGrantValid = await verifyAuthorizationGrant(
                grant,
                att.deviceId,
                att.pubkey,
                targetAtt.pubkey ?? null
              );
              if (!isGrantValid || grant.target_device_id !== targetAtt.deviceId) continue;

              const isRevoked = await this.state.storage.get<boolean>(`revoked:${targetAtt.deviceId}:${att.deviceId}`);
              if (isRevoked) continue;

              online.push({
                device_id: targetAtt.deviceId,
                device_name: targetAtt.deviceName ?? targetAtt.deviceId,
              });
            }
          }
        }

        ws.send(JSON.stringify({ type: "presence_status", devices: online }));
        break;
      }

      // WebRTC Signaling Forwarding (Offer/Answer/ICE)
      case "signal": {
        const to = String(msg.to ?? "");
        if (!to) {
          ws.send(JSON.stringify({ type: "error", payload: { code: "MISSING_RECIPIENT" } }));
          return;
        }

        if (!isValidSignalPayload(msg.signal)) {
          ws.send(JSON.stringify({
            type: "error",
            payload: { code: "INVALID_SIGNAL", message: "Only SDP/ICE signals allowed; file-bearing payloads rejected" }
          }));
          return;
        }

        // Authorization grant required to signal target
        const grant = (msg.grant ?? msg.authorization_grant) as AuthorizationGrant | undefined;
        if (!grant || !att.pubkey) {
          ws.send(JSON.stringify({ type: "error", payload: { code: "UNAUTHORIZED_TARGET", message: "Authorization grant required to signal target" } }));
          return;
        }
        if (grant.target_device_id !== to) {
          ws.send(JSON.stringify({ type: "error", payload: { code: "GRANT_MISMATCH", message: "Grant target device ID mismatch" } }));
          return;
        }
        // Check if recipient has revoked caller (if local)
        const isRevoked = await this.state.storage.get<boolean>(`revoked:${to}:${att.deviceId}`);
        if (isRevoked) {
          ws.send(JSON.stringify({ type: "error", payload: { code: "REVOKED_ACCESS", message: "Target device has revoked access" } }));
          return;
        }

        // Try local shard first
        let delivered = false;
        for (const sock of this.state.getWebSockets()) {
          const targetAtt = sock.deserializeAttachment() as PresenceAttachment | null;
          if (targetAtt && targetAtt.deviceId === to && targetAtt.stage === "authenticated") {
            // Local target: verify the grant against its real key. For a
            // remote target the receiving shard enforces the same check.
            const grantOk = await verifyAuthorizationGrant(
              grant,
              att.deviceId,
              att.pubkey,
              targetAtt.pubkey ?? null
            );
            if (!grantOk) {
              ws.send(JSON.stringify({ type: "error", payload: { code: "UNAUTHORIZED_TARGET", message: "Invalid or expired authorization grant" } }));
              return;
            }
            try {
              sock.send(
                JSON.stringify({
                  type: "signal",
                  from: att.deviceId,
                  signal: msg.signal,
                })
              );
              delivered = true;
            } catch {}
            break;
          }
        }

        if (delivered) {
          ws.send(JSON.stringify({ type: "signal_ack", to, delivered: true }));
          return;
        }

        // Forward to recipient's sharded DO
        if (this.env?.PRESENCE) {
          try {
            const shardName = getPresenceShardName(to);
            const targetId = this.env.PRESENCE.idFromName(shardName);
            const targetStub = this.env.PRESENCE.get(targetId);
            const forwardResp = await targetStub.fetch("https://presence/forward_signal", {
              method: "POST",
              headers: { "Content-Type": "application/json" },
              body: JSON.stringify({ from: att.deviceId, from_pubkey: att.pubkey, to, signal: msg.signal, grant }),
            });
            if (forwardResp.ok) {
              const resData = (await forwardResp.json()) as { ok: boolean; delivered: boolean };
              if (resData.delivered) {
                ws.send(JSON.stringify({ type: "signal_ack", to, delivered: true }));
                return;
              }
            }
          } catch {}
        }

        ws.send(JSON.stringify({ type: "error", payload: { code: "PEER_OFFLINE", target: to } }));
        break;
      }

      default: {
        ws.send(JSON.stringify({ type: "error", payload: { code: "UNKNOWN_TYPE" } }));
      }
    }
  }

  async webSocketClose(ws: WebSocket, code: number, _reason: string, _wasClean: boolean): Promise<void> {
    const att = ws.deserializeAttachment() as PresenceAttachment | null;
    if (att) {
      console.log(JSON.stringify({ event: "presence_closed", device_id: att.deviceId, code, timestamp: Date.now() }));
    }
  }

  async webSocketError(ws: WebSocket, _error: unknown): Promise<void> {
    const att = ws.deserializeAttachment() as PresenceAttachment | null;
    if (att) {
      console.log(JSON.stringify({ event: "presence_error", device_id: att.deviceId, timestamp: Date.now() }));
    }
  }

  async alarm(): Promise<void> {
    const now = Date.now();
    const allSockets = this.state.getWebSockets();

    for (const ws of allSockets) {
      const att = ws.deserializeAttachment() as PresenceAttachment | null;
      if (!att) {
        ws.close(1008, "Missing attachment");
        continue;
      }

      // Close unauthenticated sockets that timed out
      if (att.stage === "awaiting_auth" && now - att.challengeTimestamp > AUTH_TIMEOUT_MS) {
        try {
          ws.close(1008, "Auth timeout");
        } catch {}
        continue;
      }

      // Close stale authenticated sockets
      if (now - att.lastPing > PING_TIMEOUT_MS) {
        try {
          ws.close(1000, "Ping timeout");
        } catch {}
      }
    }

    // Keep alarm loop running while any socket is attached
    if (this.state.getWebSockets().length > 0) {
      await this.state.storage.setAlarm(Date.now() + 30_000);
    }
  }
}
