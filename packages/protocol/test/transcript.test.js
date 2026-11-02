import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import {
  normalizePairingCode,
  isValidPairingCode,
  canonicalPairingBytes,
} from "../dist/types.js";

const __dirname = path.dirname(fileURLToPath(import.meta.url));

test("Pairing Code Normalization & Validation", () => {
  // Valid codes with various formatting
  assert.equal(normalizePairingCode("k7m2q9xd"), "K7M2-Q9XD");
  assert.equal(normalizePairingCode("K7M2-Q9XD"), "K7M2-Q9XD");
  assert.equal(normalizePairingCode("  k7m2_q9xd  "), "K7M2-Q9XD");
  assert.equal(normalizePairingCode("k7m2-q9xd"), "K7M2-Q9XD");

  // Invalid lengths
  assert.throws(() => normalizePairingCode("ABC"), /length/);
  assert.throws(() => normalizePairingCode("ABCDEFGHI"), /length/);

  // Excluded characters (0, 1, I, L, O, U)
  assert.throws(() => normalizePairingCode("K7M0-Q9XD"), /Invalid Crockford character/);
  assert.throws(() => normalizePairingCode("K7M1-Q9XD"), /Invalid Crockford character/);
  assert.throws(() => normalizePairingCode("K7MO-Q9XD"), /Invalid Crockford character/);
  assert.throws(() => normalizePairingCode("K7ML-Q9XD"), /Invalid Crockford character/);
  assert.throws(() => normalizePairingCode("ABCD-EFGU"), /Invalid Crockford character/);

  // Helper isValidPairingCode
  assert.equal(isValidPairingCode("K7M2-Q9XD"), true);
  assert.equal(isValidPairingCode("K7MO-Q9XD"), false);
  assert.equal(isValidPairingCode("invalid!"), false);
});

test("Cross-Language Canonical Pairing Transcript Fixtures", () => {
  const fixturesPath = path.join(__dirname, "fixtures.json");
  const data = JSON.parse(fs.readFileSync(fixturesPath, "utf-8"));
  for (const item of data.fixtures) {
    const actualBytes = canonicalPairingBytes(item.transcript);
    assert.equal(actualBytes, item.canonical_string, `Failed on fixture: ${item.name}`);
  }
});
