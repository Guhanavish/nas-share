package com.nas.app

import com.nas.protocol.PairingTranscript
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

class TranscriptFixtureTest {

    @Test
    fun testCrossLanguageTranscriptFixtures() {
        val fixturesFile = File("../../../packages/protocol/test/fixtures.json")
        assertTrue("fixtures.json should exist", fixturesFile.exists())
        val jsonStr = fixturesFile.readText()
        val json = Json { ignoreUnknownKeys = true }
        val root = json.parseToJsonElement(jsonStr).jsonObject
        val fixtures = root["fixtures"]!!.jsonArray

        for (item in fixtures) {
            val obj = item.jsonObject
            val name = obj["name"]!!.jsonPrimitive.content
            val t = obj["transcript"]!!.jsonObject
            val expectedString = obj["canonical_string"]!!.jsonPrimitive.content

            val transcript = PairingTranscript(
                version = t["version"]!!.jsonPrimitive.content.toInt(),
                pairingCode = t["pairing_code"]!!.jsonPrimitive.content,
                initiatorDeviceId = t["initiator_device_id"]!!.jsonPrimitive.content,
                joinerDeviceId = t["joiner_device_id"]!!.jsonPrimitive.content,
                initiatorPubkey = t["initiator_pubkey"]!!.jsonPrimitive.content,
                joinerPubkey = t["joiner_pubkey"]!!.jsonPrimitive.content,
                initiatorRole = t["initiator_role"]!!.jsonPrimitive.content,
                joinerRole = t["joiner_role"]!!.jsonPrimitive.content,
                initiatorNonce = t["initiator_nonce"]!!.jsonPrimitive.content,
                joinerNonce = t["joiner_nonce"]!!.jsonPrimitive.content,
                createdAt = t["created_at"]!!.jsonPrimitive.long,
                expiresAt = t["expires_at"]!!.jsonPrimitive.long
            )

            val actualString = String(transcript.canonicalBytes(), Charsets.UTF_8)
            assertEquals("Fixture $name mismatch", expectedString, actualString)
        }
    }

    @Test
    fun testTranscriptValidationRules() {
        val validPubkey1 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val validPubkey2 = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        val now = 1700000100000L

        val baseTranscript = PairingTranscript(
            version = 1,
            pairingCode = "K7M2-Q9XD",
            initiatorDeviceId = "init-device-uuid",
            joinerDeviceId = "join-device-uuid",
            initiatorPubkey = validPubkey1,
            joinerPubkey = validPubkey2,
            initiatorRole = "initiator",
            joinerRole = "joiner",
            initiatorNonce = "11".repeat(32),
            joinerNonce = "22".repeat(32),
            createdAt = 1700000000000L,
            expiresAt = 1700000300000L
        )

        // 1. Valid Initiator check
        val initRes = baseTranscript.validateForLocalDevice("init-device-uuid", validPubkey1, now)
        assertEquals("joiner", initRes.remoteRole)
        assertEquals("join-device-uuid", initRes.remoteDeviceId)
        assertEquals(validPubkey2, initRes.remotePubkey)

        // 2. Valid Joiner check
        val joinRes = baseTranscript.validateForLocalDevice("join-device-uuid", validPubkey2, now)
        assertEquals("initiator", joinRes.remoteRole)
        assertEquals("init-device-uuid", joinRes.remoteDeviceId)
        assertEquals(validPubkey1, joinRes.remotePubkey)

        // 3. Mismatched local device ID (neither role)
        assertThrows(IllegalArgumentException::class.java) {
            baseTranscript.validateForLocalDevice("unknown-device", validPubkey1, now)
        }

        // 4. Mismatched public key for known device ID
        assertThrows(IllegalArgumentException::class.java) {
            baseTranscript.validateForLocalDevice("init-device-uuid", "33".repeat(32), now)
        }

        // 5. Expired transcript
        val expiredTime = 1700000400000L
        assertThrows(IllegalArgumentException::class.java) {
            baseTranscript.validateForLocalDevice("init-device-uuid", validPubkey1, expiredTime)
        }

        // 6. Future-dated transcript
        val futureTranscript = baseTranscript.copy(
            createdAt = now + 120_000L,
            expiresAt = now + 420_000L
        )
        assertThrows(IllegalArgumentException::class.java) {
            futureTranscript.validateForLocalDevice("init-device-uuid", validPubkey1, now)
        }

        // 7. Identical device IDs
        val sameIdTranscript = baseTranscript.copy(joinerDeviceId = "init-device-uuid")
        assertThrows(IllegalArgumentException::class.java) {
            sameIdTranscript.validateForLocalDevice("init-device-uuid", validPubkey1, now)
        }

        // 8. Identical public keys
        val sameKeyTranscript = baseTranscript.copy(joinerPubkey = validPubkey1)
        assertThrows(IllegalArgumentException::class.java) {
            sameKeyTranscript.validateForLocalDevice("init-device-uuid", validPubkey1, now)
        }
    }
}
