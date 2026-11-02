package com.nas.app

import com.nas.app.pairing.DeviceIdentity
import com.nas.protocol.CrockfordBase32
import com.nas.protocol.PairingTranscript
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class PairingProtocolTest {

    @Test
    fun testCrockfordNormalization() {
        assertEquals("ABCD-EFGH", CrockfordBase32.normalize("abcd-efgh"))
        assertEquals("ABCD-EFGH", CrockfordBase32.normalize("abcdefgh"))
        assertEquals("ABCD-EFGH", CrockfordBase32.normalize("  abcd efgh  "))
        assertEquals("2345-6789", CrockfordBase32.normalize("2345-6789"))

        // Excluded characters (0, 1, I, L, O, U)
        assertThrows(IllegalArgumentException::class.java) { CrockfordBase32.normalize("ABCD-EFG0") }
        assertThrows(IllegalArgumentException::class.java) { CrockfordBase32.normalize("ABCD-EFG1") }
        assertThrows(IllegalArgumentException::class.java) { CrockfordBase32.normalize("ABCD-EFGI") }
        assertThrows(IllegalArgumentException::class.java) { CrockfordBase32.normalize("ABCD-EFGL") }
        assertThrows(IllegalArgumentException::class.java) { CrockfordBase32.normalize("ABCD-EFGO") }
        assertThrows(IllegalArgumentException::class.java) { CrockfordBase32.normalize("ABCD-EFGU") }

        // Invalid lengths
        assertThrows(IllegalArgumentException::class.java) { CrockfordBase32.normalize("") }
        assertThrows(IllegalArgumentException::class.java) { CrockfordBase32.normalize("short") }
        assertThrows(IllegalArgumentException::class.java) { CrockfordBase32.normalize("toolongcode") }
    }

    @Test
    fun testCanonicalPairingTranscriptBytes() {
        val transcript = PairingTranscript(
            version = 1,
            pairingCode = "ABCD-EFGH",
            initiatorDeviceId = "init-id-1",
            joinerDeviceId = "join-id-2",
            initiatorPubkey = "aa".repeat(32),
            joinerPubkey = "bb".repeat(32),
            initiatorRole = "initiator",
            joinerRole = "joiner",
            initiatorNonce = "11".repeat(32),
            joinerNonce = "22".repeat(32),
            createdAt = 1700000000000L,
            expiresAt = 1700000300000L
        )

        val strRep = String(transcript.canonicalBytes(), Charsets.UTF_8)
        assertTrue(strRep.startsWith("nasend-pairing-v1:ABCD-EFGH:init-id-1:join-id-2:"))
        assertTrue(strRep.endsWith(":1700000000000:1700000300000"))
    }

    @Test
    fun testEd25519SigningAndVerification() {
        val kpg = Ed25519KeyPairGenerator()
        kpg.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val keyPair = kpg.generateKeyPair()

        val privParams = keyPair.private as Ed25519PrivateKeyParameters
        val pubParams = keyPair.public as Ed25519PublicKeyParameters

        val pubkeyHex = pubParams.encoded.joinToString("") { "%02x".format(it) }
        val message = "nasend-pairing-transcript-android-test".toByteArray(Charsets.UTF_8)

        val signer = Ed25519Signer()
        signer.init(true, privParams)
        signer.update(message, 0, message.size)
        val sigBytes = signer.generateSignature()
        val sigHex = sigBytes.joinToString("") { "%02x".format(it) }

        // Verify valid signature
        assertTrue(DeviceIdentity.verifySignature(pubkeyHex, message, sigHex))

        // Verify tampered message fails
        val tamperedMessage = "tampered-android-message".toByteArray(Charsets.UTF_8)
        assertFalse(DeviceIdentity.verifySignature(pubkeyHex, tamperedMessage, sigHex))

        // Verify tampered signature fails
        val tamperedSigBytes = sigBytes.clone()
        tamperedSigBytes[0] = (tamperedSigBytes[0].toInt() xor 0xFF).toByte()
        val tamperedSigHex = tamperedSigBytes.joinToString("") { "%02x".format(it) }
        assertFalse(DeviceIdentity.verifySignature(pubkeyHex, message, tamperedSigHex))
    }

    @Test
    fun testValidatePublicKey() {
        val kpg = Ed25519KeyPairGenerator()
        kpg.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val keyPair = kpg.generateKeyPair()
        val pubParams = keyPair.public as Ed25519PublicKeyParameters
        val validHex = pubParams.encoded.joinToString("") { "%02x".format(it) }

        // Valid key
        val validatedBytes = DeviceIdentity.validatePublicKey(validHex)
        assertEquals(32, validatedBytes.size)

        // Invalid length
        assertThrows(IllegalArgumentException::class.java) {
            DeviceIdentity.validatePublicKey("abcd")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DeviceIdentity.validatePublicKey(validHex + "00")
        }

        // Invalid hex
        assertThrows(IllegalArgumentException::class.java) {
            DeviceIdentity.validatePublicKey(validHex.substring(0, 62) + "zz")
        }
    }

    @Test
    fun testLanAuthSignatureVerification() {
        val kpg = Ed25519KeyPairGenerator()
        kpg.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val keyPair = kpg.generateKeyPair()
        val privParams = keyPair.private as Ed25519PrivateKeyParameters
        val pubParams = keyPair.public as Ed25519PublicKeyParameters
        val pubkeyHex = pubParams.encoded.joinToString("") { "%02x".format(it) }

        val serverId = "server-id-123"
        val deviceId = "client-id-456"
        val nonce = "11".repeat(32)
        val timestamp = 1700000000000L

        val canonical = "nasend-lan-auth-v1:$serverId:$deviceId:$nonce:$timestamp"
        val message = canonical.toByteArray(Charsets.UTF_8)

        val signer = Ed25519Signer()
        signer.init(true, privParams)
        signer.update(message, 0, message.size)
        val sigHex = signer.generateSignature().joinToString("") { "%02x".format(it) }

        // Valid signature matches
        assertTrue(DeviceIdentity.verifySignature(pubkeyHex, message, sigHex))

        // Tampered timestamp
        val tamperedCanonical = "nasend-lan-auth-v1:$serverId:$deviceId:$nonce:${timestamp + 1000}"
        assertFalse(DeviceIdentity.verifySignature(pubkeyHex, tamperedCanonical.toByteArray(Charsets.UTF_8), sigHex))

        // Tampered nonce
        val tamperedNonce = "nasend-lan-auth-v1:$serverId:$deviceId:badnonce:$timestamp"
        assertFalse(DeviceIdentity.verifySignature(pubkeyHex, tamperedNonce.toByteArray(Charsets.UTF_8), sigHex))
    }
}
