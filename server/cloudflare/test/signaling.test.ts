import { describe, it, expect } from "vitest";
import app from "../src/index";
import {
  getPresenceShardName,
  isValidSignalPayload,
  verifyEd25519,
} from "../src/presence";

function bytesToHex(bytes: Uint8Array): string {
  return Array.from(bytes)
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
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
    expect(pubkeyHex.length).toBe(64);

    const message = new TextEncoder().encode("nasend-test-presence-challenge-12345");
    const sigRaw = await crypto.subtle.sign(
      keyPair.privateKey.algorithm.name,
      keyPair.privateKey,
      message
    );
    const sigHex = bytesToHex(new Uint8Array(sigRaw));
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
});
