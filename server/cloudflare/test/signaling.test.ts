import { describe, it, expect } from "vitest";
import app from "../src/index";
import {
  Presence,
  getPresenceShardName,
  isValidSignalPayload,
  verifyEd25519,
  deriveDeviceId,
  verifyAuthorizationGrant,
  AuthorizationGrant,
} from "../src/presence";

function bytesToHex(bytes: Uint8Array): string {
  return Array.from(bytes)
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

async function generateEd25519Key() {
  let keyPair: CryptoKeyPair;
  try {
    keyPair = (await crypto.subtle.generateKey(
      { name: "NODE-ED25519", namedCurve: "NODE-ED25519" } as unknown as AlgorithmIdentifier,
      true,
      ["sign", "verify"]
    )) as CryptoKeyPair;
  } catch {
    keyPair = (await crypto.subtle.generateKey(
      { name: "Ed25519" },
      true,
      ["sign", "verify"]
    )) as CryptoKeyPair;
  }
  const pubkeyRaw = await crypto.subtle.exportKey("raw", keyPair.publicKey);
  const pubkeyHex = bytesToHex(new Uint8Array(pubkeyRaw));
  return { keyPair, pubkeyHex };
}

async function signMessage(keyPair: CryptoKeyPair, msgStr: string): Promise<string> {
  const sigRaw = await crypto.subtle.sign(
    keyPair.privateKey.algorithm.name,
    keyPair.privateKey,
    new TextEncoder().encode(msgStr)
  );
  return bytesToHex(new Uint8Array(sigRaw));
}

class MockStorage {
  private map = new Map<string, unknown>();
  async get<T>(key: string): Promise<T | undefined> {
    return this.map.get(key) as T;
  }
  async put(key: string, val: unknown): Promise<void> {
    this.map.set(key, val);
  }
  async getAlarm(): Promise<number | null> {
    return null;
  }
  async setAlarm(_ts: number): Promise<void> {}
}

class MockWebSocket {
  attachment: any = null;
  sent: string[] = [];
  closed = false;
  closeCode: number | null = null;
  closeReason: string | null = null;

  serializeAttachment(att: any) {
    this.attachment = structuredClone(att);
  }
  deserializeAttachment() {
    return this.attachment;
  }
  send(data: string) {
    this.sent.push(data);
  }
  close(code?: number, reason?: string) {
    this.closed = true;
    this.closeCode = code ?? 1000;
    this.closeReason = reason ?? "";
  }
}

class MockDurableObjectState {
  storage = new MockStorage();
  sockets: MockWebSocket[] = [];

  getWebSockets(): WebSocket[] {
    return this.sockets as unknown as WebSocket[];
  }
  acceptWebSocket(ws: WebSocket, _tags?: string[]) {
    this.sockets.push(ws as unknown as MockWebSocket);
  }
}

describe("Signaling & Presence Unit Tests", () => {
  it("getPresenceShardName deterministically shards devices into shard_0..shard_15", () => {
    const shard1 = getPresenceShardName("device-abc-123");
    const shard2 = getPresenceShardName("device-xyz-789");
    expect(shard1).toMatch(/^shard_(1[0-5]|[0-9])$/);
    expect(shard2).toMatch(/^shard_(1[0-5]|[0-9])$/);
    expect(getPresenceShardName("device-abc-123")).toBe(shard1);
  });

  it("isValidSignalPayload strictly enforces SDP/ICE and rejects file payloads", () => {
    // Valid WebRTC offer
    expect(
      isValidSignalPayload({
        type: "offer",
        sdp: "v=0\r\no=- 12345 2 IN IP4 127.0.0.1...",
      })
    ).toBe(true);

    // Valid WebRTC answer
    expect(
      isValidSignalPayload({
        type: "answer",
        sdp: "v=0\r\no=- 54321 2 IN IP4 127.0.0.1...",
      })
    ).toBe(true);

    // Valid WebRTC ICE candidate
    expect(
      isValidSignalPayload({
        type: "ice",
        candidate: "candidate:1 1 UDP 2130706431 192.168.1.1 5000 typ host",
      })
    ).toBe(true);

    // REJECT: file contents or binary data disguised as signal
    expect(
      isValidSignalPayload({
        type: "offer",
        sdp: "v=0",
        file: "malicious.exe",
        bytes: "AAECAwQFBgcICQ==",
      })
    ).toBe(false);

    expect(
      isValidSignalPayload({
        type: "ice",
        candidate: "candidate:1",
        chunk: [1, 2, 3],
      })
    ).toBe(false);

    expect(
      isValidSignalPayload({
        type: "read_response",
        data: "file-bytes-here",
      })
    ).toBe(false);

    expect(isValidSignalPayload(null)).toBe(false);
    expect(isValidSignalPayload("plain-string")).toBe(false);
  });

  it("Ed25519 signature verification works and rejects tampered messages", async () => {
    const { keyPair, pubkeyHex } = await generateEd25519Key();
    expect(pubkeyHex.length).toBe(64);

    const message = new TextEncoder().encode("nasend-test-presence-challenge-12345");
    const sigHex = await signMessage(keyPair, "nasend-test-presence-challenge-12345");
    expect(sigHex.length).toBe(128);

    // Valid signature verifies
    const verified = await verifyEd25519(pubkeyHex, message, sigHex);
    expect(verified).toBe(true);

    // Tampered message fails
    const tamperedMsg = new TextEncoder().encode("tampered-message");
    const tamperedVer = await verifyEd25519(pubkeyHex, tamperedMsg, sigHex);
    expect(tamperedVer).toBe(false);

    // Tampered signature fails
    const badSig = "00".repeat(64);
    const badSigVer = await verifyEd25519(pubkeyHex, message, badSig);
    expect(badSigVer).toBe(false);
  });

  it("deriveDeviceId creates a deterministic UUID from public key", async () => {
    const { pubkeyHex } = await generateEd25519Key();
    const id1 = await deriveDeviceId(pubkeyHex);
    const id2 = await deriveDeviceId(pubkeyHex);
    expect(id1).toBe(id2);
    expect(id1).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/);
  });

  it("Presence authenticates cryptographically bound device IDs", async () => {
    const state = new MockDurableObjectState();
    const presence = new Presence(state as any, {});

    const { keyPair, pubkeyHex } = await generateEd25519Key();
    const boundId = await deriveDeviceId(pubkeyHex);

    const ws = new MockWebSocket();
    const now = Date.now();
    ws.serializeAttachment({
      stage: "awaiting_auth",
      deviceId: boundId,
      challengeNonce: "test-nonce-123",
      challengeTimestamp: now,
      lastPing: now,
    });
    state.sockets.push(ws);

    const canonical = `nasend-presence-auth-v1:${boundId}:test-nonce-123:${now}`;
    const sig = await signMessage(keyPair, canonical);

    await presence.webSocketMessage(ws as any, JSON.stringify({
      type: "auth_response",
      device_id: boundId,
      pubkey: pubkeyHex,
      signature: sig,
      device_name: "Test Laptop",
    }));

    const lastMsg = JSON.parse(ws.sent[ws.sent.length - 1] || "{}");
    expect(lastMsg.type).toBe("auth_ok");
    expect(ws.attachment.stage).toBe("authenticated");
  });

  it("Rejects impersonation and migrates already-paired device IDs safely", async () => {
    const state = new MockDurableObjectState();
    const presence = new Presence(state as any, {});

    const legitimateKey = await generateEd25519Key();
    const attackerKey = await generateEd25519Key();
    const legacyDeviceId = "legacy-paired-uuid-001";

    // 1. Legitimate already-paired device authenticates for first time
    const ws1 = new MockWebSocket();
    const now = Date.now();
    ws1.serializeAttachment({
      stage: "awaiting_auth",
      deviceId: legacyDeviceId,
      challengeNonce: "nonce-legit",
      challengeTimestamp: now,
      lastPing: now,
    });
    state.sockets.push(ws1);

    const sigLegit = await signMessage(legitimateKey.keyPair, `nasend-presence-auth-v1:${legacyDeviceId}:nonce-legit:${now}`);
    await presence.webSocketMessage(ws1 as any, JSON.stringify({
      type: "auth_response",
      device_id: legacyDeviceId,
      pubkey: legitimateKey.pubkeyHex,
      signature: sigLegit,
    }));

    expect(JSON.parse(ws1.sent[ws1.sent.length - 1]).type).toBe("auth_ok");
    // Public key is pinned in storage
    const pinnedKey = await state.storage.get(`pinned_pubkey:${legacyDeviceId}`);
    expect(pinnedKey).toBe(legitimateKey.pubkeyHex.toLowerCase());

    // 2. Legitimate device disconnects, attacker attempts to claim the same device ID with a different key
    state.sockets = [];
    const ws2 = new MockWebSocket();
    ws2.serializeAttachment({
      stage: "awaiting_auth",
      deviceId: legacyDeviceId,
      challengeNonce: "nonce-attacker",
      challengeTimestamp: now,
      lastPing: now,
    });
    state.sockets.push(ws2);

    const sigAttacker = await signMessage(attackerKey.keyPair, `nasend-presence-auth-v1:${legacyDeviceId}:nonce-attacker:${now}`);
    await presence.webSocketMessage(ws2 as any, JSON.stringify({
      type: "auth_response",
      device_id: legacyDeviceId,
      pubkey: attackerKey.pubkeyHex,
      signature: sigAttacker,
    }));

    // Impersonation MUST be rejected
    const attackerResp = JSON.parse(ws2.sent[ws2.sent.length - 1] || "{}");
    expect(attackerResp.type).toBe("error");
    expect(attackerResp.payload.code).toBe("DEVICE_ID_MISMATCH");
    expect(ws2.closed).toBe(true);
  });

  it("Enforces authorization grants and filters out unauthorized targets from query", async () => {
    const caller = await generateEd25519Key();
    const callerId = "caller-device-1";

    const targetAuthorized = await generateEd25519Key();
    const targetAuthId = "target-authorized-1";

    const targetUnauthorized = await generateEd25519Key();
    const targetUnauthId = "target-unauthorized-2";

    const now = Date.now();
    const expiresAt = now + 600_000;

    // Target signs authorization grant for caller
    const grantCanonical = `nasend-auth-grant-v1:${targetAuthId}:${callerId}:${caller.pubkeyHex.toLowerCase()}:${expiresAt}`;
    const grantSig = await signMessage(targetAuthorized.keyPair, grantCanonical);

    const grant: AuthorizationGrant = {
      target_device_id: targetAuthId,
      caller_device_id: callerId,
      target_pubkey: targetAuthorized.pubkeyHex,
      expires_at: expiresAt,
      signature: grantSig,
    };

    // Caller queries for both targets, but only provides grant for targetAuthorized
    const sortedTargets = [targetAuthId, targetUnauthId].sort().join(",");
    const queryCanonical = `nasend-presence-query-v1:${callerId}:${caller.pubkeyHex.toLowerCase()}:${now}:${sortedTargets}`;
    const querySig = await signMessage(caller.keyPair, queryCanonical);

    // Target shard state with both targets connected
    const targetShardState = new MockDurableObjectState();
    const targetPresence = new Presence(targetShardState as any, {});

    // Target 1 connected
    const targetWs = new MockWebSocket();
    targetWs.serializeAttachment({
      stage: "authenticated",
      deviceId: targetAuthId,
      deviceName: "Authorized Peer",
      pubkey: targetAuthorized.pubkeyHex,
      lastPing: now,
    });
    targetShardState.sockets.push(targetWs);

    // Call /status with authorization check
    const statusResp = await targetPresence.fetch(new Request("https://presence/status", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        caller_device_id: callerId,
        caller_pubkey: caller.pubkeyHex,
        device_ids: [targetAuthId], // only authorized was forwarded
        authorization_grants: { [targetAuthId]: grant },
      }),
    }));

    const statusData = await statusResp.json() as any;
    expect(statusData.devices.length).toBe(1);
    expect(statusData.devices[0].device_id).toBe(targetAuthId);
  });

  it("Rejects a grant whose target_pubkey is not the target's real key", async () => {
    const caller = await generateEd25519Key();
    const callerId = "caller-forged-grant";
    const target = await generateEd25519Key();
    const targetId = "target-real-key";
    const attacker = await generateEd25519Key();

    const expiresAt = Date.now() + 600_000;
    const grantCanonical = `nasend-auth-grant-v1:${targetId}:${callerId}:${caller.pubkeyHex.toLowerCase()}:${expiresAt}`;
    // Signed by the attacker over a grant that names the attacker's own key
    // as the target key.
    const grantSig = await signMessage(attacker.keyPair, grantCanonical);
    const forgedGrant: AuthorizationGrant = {
      target_device_id: targetId,
      caller_device_id: callerId,
      target_pubkey: attacker.pubkeyHex,
      expires_at: expiresAt,
      signature: grantSig,
    };

    const targetShardState = new MockDurableObjectState();
    const targetPresence = new Presence(targetShardState as any, {});
    const targetWs = new MockWebSocket();
    targetWs.serializeAttachment({
      stage: "authenticated",
      deviceId: targetId,
      deviceName: "Real Target",
      pubkey: target.pubkeyHex,
      lastPing: Date.now(),
    });
    targetShardState.sockets.push(targetWs);

    const statusResp = await targetPresence.fetch(new Request("https://presence/status", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        caller_device_id: callerId,
        caller_pubkey: caller.pubkeyHex,
        device_ids: [targetId],
        authorization_grants: { [targetId]: forgedGrant },
      }),
    }));

    const statusData = await statusResp.json() as any;
    expect(statusData.devices.length).toBe(0);
  });

  it("Enforces revocation: revoked caller cannot query presence or send signals to target", async () => {
    const caller = await generateEd25519Key();
    const callerId = "caller-device-revoked";

    const target = await generateEd25519Key();
    const targetId = "target-device-owner";

    const now = Date.now();
    const state = new MockDurableObjectState();
    const presence = new Presence(state as any, {});

    // The revoker connected before revoking, so its key is pinned on its shard.
    await state.storage.put(`pinned_pubkey:${targetId}`, target.pubkeyHex.toLowerCase());

    // 1. Target revokes caller
    const revokeCanonical = `nasend-presence-revoke-v1:${targetId}:${callerId}:${now}`;
    const revokeSig = await signMessage(target.keyPair, revokeCanonical);

    const revokeResp = await presence.fetch(new Request("https://presence/revoke", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        revoker_device_id: targetId,
        revoker_pubkey: target.pubkeyHex,
        revoked_device_id: callerId,
        timestamp: now,
        signature: revokeSig,
      }),
    }));
    expect(revokeResp.status).toBe(200);

    // 2. Target is connected
    const targetWs = new MockWebSocket();
    targetWs.serializeAttachment({
      stage: "authenticated",
      deviceId: targetId,
      deviceName: "Target Phone",
      pubkey: target.pubkeyHex,
      lastPing: now,
    });
    state.sockets.push(targetWs);

    // 3. Caller tries to query target status -> should be filtered out because revoked
    const statusResp = await presence.fetch(new Request("https://presence/status", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        caller_device_id: callerId,
        device_ids: [targetId],
      }),
    }));
    const statusData = await statusResp.json() as any;
    expect(statusData.devices.length).toBe(0);

    // 4. Caller attempts to forward a signal -> should fail because revoked
    const grantCanonical = `nasend-auth-grant-v1:${targetId}:${callerId}:${caller.pubkeyHex.toLowerCase()}:${now + 300_000}`;
    const grantSig = await signMessage(target.keyPair, grantCanonical);
    const grant: AuthorizationGrant = {
      target_device_id: targetId,
      caller_device_id: callerId,
      target_pubkey: target.pubkeyHex,
      expires_at: now + 300_000,
      signature: grantSig,
    };

    const forwardResp = await presence.fetch(new Request("https://presence/forward_signal", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        from: callerId,
        from_pubkey: caller.pubkeyHex,
        to: targetId,
        signal: { type: "offer", sdp: "v=0..." },
        grant,
      }),
    }));
    const forwardData = await forwardResp.json() as any;
    expect(forwardData.delivered).toBe(false);
  });

  it("Delivers signaling within same shard and across shards when authorized", async () => {
    const caller = await generateEd25519Key();
    const callerId = "device-sender-1";

    const targetSameShard = await generateEd25519Key();
    const targetSameShardId = "device-recipient-same";

    const targetOtherShard = await generateEd25519Key();
    const targetOtherShardId = "device-recipient-other";

    const now = Date.now();
    const expiresAt = now + 600_000;

    // Grant for same shard
    const grantSameCanonical = `nasend-auth-grant-v1:${targetSameShardId}:${callerId}:${caller.pubkeyHex.toLowerCase()}:${expiresAt}`;
    const grantSameSig = await signMessage(targetSameShard.keyPair, grantSameCanonical);
    const grantSame: AuthorizationGrant = {
      target_device_id: targetSameShardId,
      caller_device_id: callerId,
      target_pubkey: targetSameShard.pubkeyHex,
      expires_at: expiresAt,
      signature: grantSameSig,
    };

    // Grant for other shard
    const grantOtherCanonical = `nasend-auth-grant-v1:${targetOtherShardId}:${callerId}:${caller.pubkeyHex.toLowerCase()}:${expiresAt}`;
    const grantOtherSig = await signMessage(targetOtherShard.keyPair, grantOtherCanonical);
    const grantOther: AuthorizationGrant = {
      target_device_id: targetOtherShardId,
      caller_device_id: callerId,
      target_pubkey: targetOtherShard.pubkeyHex,
      expires_at: expiresAt,
      signature: grantOtherSig,
    };

    // 1. Same-shard delivery
    const shard1State = new MockDurableObjectState();
    const shard1 = new Presence(shard1State as any, {});

    const senderWs = new MockWebSocket();
    senderWs.serializeAttachment({
      stage: "authenticated",
      deviceId: callerId,
      pubkey: caller.pubkeyHex,
      lastPing: now,
    });
    shard1State.sockets.push(senderWs);

    const recipientWs = new MockWebSocket();
    recipientWs.serializeAttachment({
      stage: "authenticated",
      deviceId: targetSameShardId,
      pubkey: targetSameShard.pubkeyHex,
      lastPing: now,
    });
    shard1State.sockets.push(recipientWs);

    // Send signal
    await shard1.webSocketMessage(senderWs as any, JSON.stringify({
      type: "signal",
      to: targetSameShardId,
      signal: { type: "offer", sdp: "v=0..." },
      grant: grantSame,
    }));

    // Sender gets signal_ack
    const senderAck = JSON.parse(senderWs.sent[senderWs.sent.length - 1] || "{}");
    expect(senderAck.type).toBe("signal_ack");
    expect(senderAck.delivered).toBe(true);

    // Recipient receives the signal
    const receivedSignal = JSON.parse(recipientWs.sent[recipientWs.sent.length - 1] || "{}");
    expect(receivedSignal.type).toBe("signal");
    expect(receivedSignal.from).toBe(callerId);

    // 2. Cross-shard delivery via /forward_signal
    const shard2State = new MockDurableObjectState();
    const shard2 = new Presence(shard2State as any, {});

    const recipientOtherWs = new MockWebSocket();
    recipientOtherWs.serializeAttachment({
      stage: "authenticated",
      deviceId: targetOtherShardId,
      pubkey: targetOtherShard.pubkeyHex,
      lastPing: now,
    });
    shard2State.sockets.push(recipientOtherWs);

    const forwardResp = await shard2.fetch(new Request("https://presence/forward_signal", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        from: callerId,
        from_pubkey: caller.pubkeyHex,
        to: targetOtherShardId,
        signal: { type: "ice", candidate: "candidate:1..." },
        grant: grantOther,
      }),
    }));
    const forwardData = await forwardResp.json() as any;
    expect(forwardData.delivered).toBe(true);

    const receivedOther = JSON.parse(recipientOtherWs.sent[recipientOtherWs.sent.length - 1] || "{}");
    expect(receivedOther.type).toBe("signal");
    expect(receivedOther.from).toBe(callerId);
  });

  it("GET / returns 200 health check", async () => {
    const res = await app.request("/");
    expect(res.status).toBe(200);
    const data = await res.json() as Record<string, unknown>;
    expect(data.service).toBe("nas-signaling");
    expect(data.status).toBe("ok");
  });

  it("GET /ws rejects missing or invalid Crockford room codes", async () => {
    // Missing room
    const res1 = await app.request("/ws", {
      headers: { Upgrade: "websocket" },
    });
    expect(res1.status).toBe(400);

    // Invalid Crockford code (contains 0 and 1)
    const res2 = await app.request("/ws?room=ABCD-0123", {
      headers: { Upgrade: "websocket" },
    });
    expect(res2.status).toBe(400);
  });

  it("POST /api/presence/query rejects unauthenticated requests and requires valid Ed25519 capability", async () => {
    // 1. Missing authentication capability
    const resUnauth = await app.request("/api/presence/query", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        target_device_ids: ["device-1", "device-2"],
      }),
    });
    expect(resUnauth.status).toBe(401);

    // 2. Expired capability timestamp
    const resExpired = await app.request("/api/presence/query", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        caller_device_id: "caller-1",
        caller_pubkey: "a".repeat(64),
        target_device_ids: ["device-1"],
        timestamp: Date.now() - 120_000,
        signature: "b".repeat(128),
      }),
    });
    expect(resExpired.status).toBe(401);

    // 3. Forged signature
    const resForged = await app.request("/api/presence/query", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        caller_device_id: "caller-1",
        caller_pubkey: "a".repeat(64),
        target_device_ids: ["device-1"],
        timestamp: Date.now(),
        signature: "c".repeat(128),
      }),
    });
    expect(resForged.status).toBe(401);
  });

  it("WebSocket query_presence requires valid authorization grants and respects revocation", async () => {
    const caller = await generateEd25519Key();
    const callerId = await deriveDeviceId(caller.pubkeyHex);

    const authorizedTarget = await generateEd25519Key();
    const authorizedTargetId = await deriveDeviceId(authorizedTarget.pubkeyHex);

    const unauthorizedTarget = await generateEd25519Key();
    const unauthorizedTargetId = await deriveDeviceId(unauthorizedTarget.pubkeyHex);

    const state = new MockDurableObjectState();
    const presence = new Presence(state as any, {} as any);

    // Target sockets connected
    const targetWs1 = new MockWebSocket();
    targetWs1.serializeAttachment({
      stage: "authenticated",
      deviceId: authorizedTargetId,
      deviceName: "Authorized Node",
      pubkey: authorizedTarget.pubkeyHex,
      lastPing: Date.now(),
    });
    state.sockets.push(targetWs1);

    const targetWs2 = new MockWebSocket();
    targetWs2.serializeAttachment({
      stage: "authenticated",
      deviceId: unauthorizedTargetId,
      deviceName: "Unauthorized Node",
      pubkey: unauthorizedTarget.pubkeyHex,
      lastPing: Date.now(),
    });
    state.sockets.push(targetWs2);

    // Caller socket connected
    const callerWs = new MockWebSocket();
    callerWs.serializeAttachment({
      stage: "authenticated",
      deviceId: callerId,
      pubkey: caller.pubkeyHex,
      lastPing: Date.now(),
    });
    state.sockets.push(callerWs);

    // Valid grant from authorizedTarget to caller
    const expiresAt = Date.now() + 300_000;
    const grantCanonical = `nasend-auth-grant-v1:${authorizedTargetId}:${callerId}:${caller.pubkeyHex.toLowerCase()}:${expiresAt}`;
    const grantSig = await signMessage(authorizedTarget.keyPair, grantCanonical);
    const validGrant: AuthorizationGrant = {
      target_device_id: authorizedTargetId,
      caller_device_id: callerId,
      target_pubkey: authorizedTarget.pubkeyHex,
      expires_at: expiresAt,
      signature: grantSig,
    };

    // Query both targets with grant for authorizedTarget only
    await presence.webSocketMessage(callerWs as any, JSON.stringify({
      type: "query_presence",
      target_device_ids: [authorizedTargetId, unauthorizedTargetId],
      authorization_grants: [validGrant],
    }));

    const response = JSON.parse(callerWs.sent[callerWs.sent.length - 1]);
    expect(response.type).toBe("presence_status");
    expect(response.devices.length).toBe(1);
    expect(response.devices[0].device_id).toBe(authorizedTargetId);

    // Now test revocation
    await state.storage.put(`revoked:${authorizedTargetId}:${callerId}`, true);
    await presence.webSocketMessage(callerWs as any, JSON.stringify({
      type: "query_presence",
      target_device_ids: [authorizedTargetId],
      authorization_grants: [validGrant],
    }));

    const responseAfterRevoke = JSON.parse(callerWs.sent[callerWs.sent.length - 1]);
    expect(responseAfterRevoke.type).toBe("presence_status");
    expect(responseAfterRevoke.devices.length).toBe(0);
  });

  it("rejects Pool file metadata in signaling payloads", () => {
    const attacks = [
      { type: "offer", sdp: "v=0", path: "Phone/Downloads/report.pdf" },
      { type: "ice", candidate: "candidate:1", entries: [{ name: "report.pdf" }] },
      { type: "answer", sdp: "v=0", filename: "report.pdf" },
      { type: "offer", sdp: "v=0", base64: "aGVsbG8=" },
    ];
    for (const payload of attacks) {
      expect(isValidSignalPayload(payload)).toBe(false);
    }
    // Legitimate signaling remains accepted.
    expect(isValidSignalPayload({ type: "offer", sdp: "v=0" })).toBe(true);
    expect(isValidSignalPayload({ type: "ice", candidate: "candidate:1" })).toBe(true);
  });
});
