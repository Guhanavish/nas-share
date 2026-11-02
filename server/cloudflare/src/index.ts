// =============================================================================
// NAS Signaling — Hono Worker Entry
// =============================================================================
// Routes:
//   GET  /                       → health check
//   GET  /ws?room=               → WebSocket upgrade → Durable Object Room
//   GET  /api/turn               → ICE server configuration (STUN only / short-lived)
//   GET  /presence/ws?device=    → Persistent authenticated socket → Presence DO (sharded)
//   POST /api/presence/query     → Query online status for specific trusted devices
// =============================================================================

import { Hono } from "hono";
import { Room } from "./room";
import { Presence, getPresenceShardName, verifyEd25519 } from "./presence";

export { Room, Presence };

interface Env {
  ROOM: DurableObjectNamespace;
  PRESENCE: DurableObjectNamespace;
  STUN_URL?: string;
  TURN_URL?: string;
  TURN_KEY?: string;
}

function getPresenceShardId(deviceId: string, env: Env): DurableObjectId {
  const shardName = getPresenceShardName(deviceId);
  return env.PRESENCE.idFromName(shardName);
}

// ---------------------------------------------------------------------------
// Validate room code — Crockford Base32, 8 chars, optional dash
// ---------------------------------------------------------------------------
const CROCKFORD_RE = /^[ABCDEFGHJKMNPQRSTVWXYZ23456789]{4}-?[ABCDEFGHJKMNPQRSTVWXYZ23456789]{4}$/;

function isValidRoomCode(code: string): boolean {
  return CROCKFORD_RE.test(code.toUpperCase());
}

// ---------------------------------------------------------------------------
// App
// ---------------------------------------------------------------------------
const app = new Hono<{ Bindings: Env }>();

// Health check
app.get("/", (c) => {
  return c.json({
    service: "nas-signaling",
    status: "ok",
    version: "0.2.0",
    timestamp: new Date().toISOString(),
  });
});

// WebSocket signaling — upgrade and forward to Room DO
app.get("/ws", async (c) => {
  const upgradeHeader = c.req.header("Upgrade");
  if (!upgradeHeader || upgradeHeader.toLowerCase() !== "websocket") {
    return c.json({ error: "Expected WebSocket upgrade" }, 426);
  }

  const room = c.req.query("room");
  if (!room) {
    return c.json({ error: "Missing room query parameter" }, 400);
  }

  if (!isValidRoomCode(room)) {
    return c.json({ error: "Invalid room code format" }, 400);
  }

  const normalizedRoom = room.toUpperCase().replace("-", "");
  const doId = c.env.ROOM.idFromName(normalizedRoom);
  const stub = c.env.ROOM.get(doId);

  const url = new URL(c.req.url);
  url.pathname = "/ws";
  return stub.fetch(new Request(url.toString(), { headers: c.req.raw.headers }));
});

// Persistent presence socket — sharded across Durable Objects
app.get("/presence/ws", async (c) => {
  const upgradeHeader = c.req.header("Upgrade");
  if (!upgradeHeader || upgradeHeader.toLowerCase() !== "websocket") {
    return c.json({ error: "Expected WebSocket upgrade" }, 426);
  }

  const device = c.req.query("device");
  if (!device || !/^[A-Za-z0-9_-]{1,64}$/.test(device)) {
    return c.json({ error: "Invalid device query parameter" }, 400);
  }

  const doId = getPresenceShardId(device, c.env);
  const stub = c.env.PRESENCE.get(doId);
  const url = new URL(c.req.url);
  url.pathname = "/ws";
  return stub.fetch(new Request(url.toString(), { headers: c.req.raw.headers }));
});

// Scoped presence query: check online status for specific trusted devices only
// Requires cryptographic authentication capability (caller_device_id, caller_pubkey, timestamp, signature)
app.post("/api/presence/query", async (c) => {
  const body = (await c.req.json().catch(() => null)) as {
    caller_device_id?: string;
    caller_pubkey?: string;
    target_device_ids?: string[];
    timestamp?: number;
    signature?: string;
  } | null;

  if (!body) {
    return c.json({ error: "Missing request body" }, 400);
  }

  const { caller_device_id, caller_pubkey, target_device_ids, timestamp, signature } = body;

  if (!caller_device_id || !caller_pubkey || !signature || typeof timestamp !== "number") {
    return c.json(
      { error: "Authentication capability required (caller_device_id, caller_pubkey, timestamp, signature)" },
      401
    );
  }

  // Replay protection: 60-second window
  if (Math.abs(Date.now() - timestamp) > 60_000) {
    return c.json({ error: "Query capability expired" }, 401);
  }

  // Public key format validation (64 hex characters / 32 bytes)
  if (!/^[0-9a-fA-F]{64}$/.test(caller_pubkey)) {
    return c.json({ error: "Invalid caller public key" }, 400);
  }

  const targetIds = Array.isArray(target_device_ids) ? target_device_ids : [];
  if (targetIds.length === 0 || targetIds.length > 100) {
    return c.json({ error: "Invalid target_device_ids list (1-100 devices required)" }, 400);
  }

  // Verify Ed25519 signature over canonical query string
  const sortedTargets = [...targetIds].sort().join(",");
  const canonical = `nasend-presence-query-v1:${caller_device_id}:${caller_pubkey.toLowerCase()}:${timestamp}:${sortedTargets}`;
  const verified = await verifyEd25519(caller_pubkey, new TextEncoder().encode(canonical), signature);

  if (!verified) {
    return c.json({ error: "Invalid presence query signature" }, 401);
  }

  // Group target devices by their respective presence shard
  const shardGroups = new Map<string, string[]>();
  for (const id of targetIds) {
    const shardName = getPresenceShardName(id);
    const group = shardGroups.get(shardName) ?? [];
    group.push(id);
    shardGroups.set(shardName, group);
  }

  const onlineDevices: Array<{ device_id: string; device_name: string }> = [];

  // Query relevant shards in parallel
  const queries = [...shardGroups.entries()].map(async ([shardName, ids]) => {
    try {
      const doId = c.env.PRESENCE.idFromName(shardName);
      const stub = c.env.PRESENCE.get(doId);
      const resp = await stub.fetch("https://presence/status", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ device_ids: ids }),
      });
      if (resp.ok) {
        const data = (await resp.json()) as { ok: boolean; devices: Array<{ device_id: string; device_name: string }> };
        if (Array.isArray(data.devices)) {
          onlineDevices.push(...data.devices);
        }
      }
    } catch {
      // shard query fail-safe
    }
  });

  await Promise.all(queries);

  return c.json({ ok: true, devices: onlineDevices });
});

// ICE server configuration — never expose static permanent TURN credentials
app.get("/api/turn", (c) => {
  const stunUrl = c.env.STUN_URL || "stun:stun.l.google.com:19302";
  const iceServers: Array<{ urls: string[] }> = [{ urls: [stunUrl] }];

  return c.json({ ice_servers: iceServers });
});

// Catch-all 404
app.notFound((c) => {
  return c.json({ error: "Not found" }, 404);
});

// Structured observability error handler: no sensitive internals leaked
app.onError((err, c) => {
  console.log(JSON.stringify({ event: "worker_error", message: err.message, timestamp: Date.now() }));
  return c.json({ error: "Internal server error" }, 500);
});

export default app;
