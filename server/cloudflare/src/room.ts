// =============================================================================
// NAS Signaling — Durable Object Room
// =============================================================================
// Holds max 2 WebSocket peers (initiator + joiner).
// Relays signaling JSON (offer/answer/ice/join/leave/ping/pairing messages).
// 5-min TTL via alarm. Never logs SDP content.
// Fully implements Cloudflare WebSocket Hibernation API.
// =============================================================================

export interface SocketAttachment {
  role: "initiator" | "joiner";
  joinedAt: number;
}

interface SignalingMessage {
  type: string;
  payload?: unknown;
}

const MAX_PAYLOAD_BYTES = 64 * 1024; // 64KB max for signaling/SDP
const ROOM_TTL_MS = 5 * 60 * 1000; // 5 minutes
const MAX_JOINS_PER_MIN = 5;

// Keys that carry file content or file-system metadata. "payload" is the
// envelope's own field, so it is only recursed into, never rejected by name.
const FILE_BEARING_KEYS = new Set([
  "file",
  "files",
  "data",
  "bytes",
  "chunk",
  "content",
  "contents",
  "path",
  "paths",
  "filename",
  "filenames",
  "entries",
  "listing",
  "base64",
  "b64",
  "blob",
  "body",
]);

export function containsFileMetadata(value: unknown, depth = 0, isRoot = true): boolean {
  if (depth > 8) return true; // pathological nesting: reject
  if (Array.isArray(value)) {
    return value.some((v) => containsFileMetadata(v, depth + 1, false));
  }
  if (value && typeof value === "object") {
    for (const [key, nested] of Object.entries(value as Record<string, unknown>)) {
      const lower = key.toLowerCase();
      if (!(isRoot && lower === "payload") && FILE_BEARING_KEYS.has(lower)) {
        return true;
      }
      if (containsFileMetadata(nested, depth + 1, false)) return true;
    }
  }
  return false;
}

const ALLOWED_SIGNALING_TYPES = new Set([
  "offer",
  "answer",
  "ice",
  "join",
  "leave",
  "ping",
  "pairing_hello",
  "pairing_sign",
  "pairing_complete",
]);

export class Room implements DurableObject {
  private state: DurableObjectState;

  constructor(state: DurableObjectState, _env: unknown) {
    this.state = state;
  }

  async fetch(request: Request): Promise<Response> {
    const url = new URL(request.url);

    if (request.headers.get("Upgrade") !== "websocket") {
      return new Response(JSON.stringify({ error: "Expected WebSocket" }), {
        status: 426,
        headers: { "Content-Type": "application/json" },
      });
    }

    // 1. Check if room is expired in storage (prevents reopening an expired room code)
    const isExpired = (await this.state.storage.get<boolean>("is_expired")) ?? false;
    if (isExpired) {
      return new Response(
        JSON.stringify({
          type: "error",
          payload: { code: "ROOM_EXPIRED", message: "This pairing room has expired" },
        }),
        { status: 410, headers: { "Content-Type": "application/json" } }
      );
    }

    // 2. Storage-backed rate limit: max 5 joins per minute (survives eviction)
    const now = Date.now();
    let joinTimestamps = (await this.state.storage.get<number[]>("join_timestamps")) ?? [];
    joinTimestamps = joinTimestamps.filter((t) => now - t < 60_000);
    if (joinTimestamps.length >= MAX_JOINS_PER_MIN) {
      return new Response(
        JSON.stringify({
          type: "error",
          payload: { code: "RATE_LIMITED", message: "Rate limit exceeded: max 5 joins per minute" },
        }),
        { status: 429, headers: { "Content-Type": "application/json" } }
      );
    }
    joinTimestamps.push(now);
    await this.state.storage.put("join_timestamps", joinTimestamps);

    // 3. Check capacity using getWebSockets() (survives hibernation)
    const activeSockets = this.state.getWebSockets();
    if (activeSockets.length >= 2) {
      return new Response(
        JSON.stringify({
          type: "error",
          payload: { code: "ROOM_FULL", message: "Room already has 2 peers" },
        }),
        { status: 403, headers: { "Content-Type": "application/json" } }
      );
    }

    // Determine role: if no sockets active, role is initiator; else joiner
    let role: "initiator" | "joiner" = "initiator";
    if (activeSockets.length === 1) {
      const existingAttachment = activeSockets[0].deserializeAttachment() as SocketAttachment | null;
      role = existingAttachment?.role === "initiator" ? "joiner" : "initiator";
    }

    const pair = new WebSocketPair();
    const [client, server] = [pair[0], pair[1]];

    // 4. Set 5-min TTL alarm on first connection (persisted in Cloudflare storage)
    const createdAt = (await this.state.storage.get<number>("created_at")) ?? null;
    if (!createdAt) {
      await this.state.storage.put("created_at", now);
      await this.state.storage.setAlarm(now + ROOM_TTL_MS);
    }

    // Accept WebSocket with tag and attachment
    const attachment: SocketAttachment = { role, joinedAt: now };
    server.serializeAttachment(attachment);
    this.state.acceptWebSocket(server, [role]);

    // Structured logging: zero SDP, zero pairing codes, zero secret data
    console.log(JSON.stringify({ event: "peer_joined", role, timestamp: now }));

    // Send join confirmation to the new peer
    const joinMsg = {
      type: "join",
      payload: { role },
    };
    server.send(JSON.stringify(joinMsg));

    // Notify other peer if present
    for (const other of activeSockets) {
      if (other !== server) {
        try {
          other.send(JSON.stringify(joinMsg));
        } catch {
          // Socket may be closing
        }
      }
    }

    return new Response(null, { status: 101, webSocket: client });
  }

  async webSocketMessage(ws: WebSocket, data: string | ArrayBuffer): Promise<void> {
    if (typeof data !== "string") {
      return; // Binary data rejected
    }

    if (data.length > MAX_PAYLOAD_BYTES) {
      ws.send(
        JSON.stringify({
          type: "error",
          payload: { code: "PAYLOAD_TOO_LARGE", message: "Message exceeds 64KB limit" },
        })
      );
      return;
    }

    let msg: SignalingMessage;
    try {
      msg = JSON.parse(data) as SignalingMessage;
    } catch {
      ws.send(
        JSON.stringify({
          type: "error",
          payload: { code: "INVALID_JSON", message: "Failed to parse message" },
        })
      );
      return;
    }

    if (!msg.type || !ALLOWED_SIGNALING_TYPES.has(msg.type)) {
      ws.send(
        JSON.stringify({
          type: "error",
          payload: { code: "INVALID_TYPE", message: `Disallowed message type: ${msg.type}` },
        })
      );
      return;
    }

    // Ping handled locally
    if (msg.type === "ping") {
      ws.send(JSON.stringify({ type: "pong", payload: { ts: Date.now() } }));
      return;
    }

    // File bytes and file-system metadata must never transit the Worker.
    // Reject them at any depth, including renamed or nested fields.
    if (containsFileMetadata(msg)) {
      ws.send(
        JSON.stringify({
          type: "error",
          payload: { code: "FILE_DATA_REJECTED", message: "File data or metadata is not allowed" },
        })
      );
      return;
    }

    // Structured observability: never log SDP or sensitive fields
    console.log(JSON.stringify({ event: "signaling_message", type: msg.type, timestamp: Date.now() }));

    // Relay to other peer
    const allSockets = this.state.getWebSockets();
    for (const target of allSockets) {
      if (target !== ws) {
        try {
          target.send(data);
        } catch {
          // target may have closed
        }
      }
    }
  }

  async webSocketClose(ws: WebSocket, code: number, _reason: string, _wasClean: boolean): Promise<void> {
    console.log(JSON.stringify({ event: "peer_closed", code, timestamp: Date.now() }));
    this.handleDisconnect(ws);
  }

  async webSocketError(ws: WebSocket, _error: unknown): Promise<void> {
    console.log(JSON.stringify({ event: "peer_error", timestamp: Date.now() }));
    this.handleDisconnect(ws);
  }

  private handleDisconnect(ws: WebSocket): void {
    const allSockets = this.state.getWebSockets();
    for (const other of allSockets) {
      if (other !== ws) {
        try {
          other.send(JSON.stringify({ type: "leave" }));
        } catch {
          // ignore
        }
      }
    }
  }

  async alarm(): Promise<void> {
    console.log(JSON.stringify({ event: "room_expired", timestamp: Date.now() }));
    await this.state.storage.put("is_expired", true);

    const expiryMsg = JSON.stringify({
      type: "error",
      payload: { code: "ROOM_EXPIRED", message: "Room TTL expired" },
    });

    const allSockets = this.state.getWebSockets();
    for (const sock of allSockets) {
      try {
        sock.send(expiryMsg);
        sock.close(1000, "Room expired");
      } catch {
        // already closed
      }
    }
  }
}
