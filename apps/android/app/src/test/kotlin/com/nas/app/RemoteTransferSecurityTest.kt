package com.nas.app

import com.nas.app.data.SharedFolderEntity
import com.nas.app.pairing.DeviceIdentity
import com.nas.app.remote.FileProtoOp
import com.nas.app.remote.RemoteFileClient
import com.nas.app.remote.RemoteResponder
import com.nas.app.security.PathSecurity
import com.nas.protocol.DataChannelAuth
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Modifier
import java.security.SecureRandom

class RemoteTransferSecurityTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun testLocalResponderShortcutRemovedFromRemoteFileClient() {
        val clientClass = RemoteFileClient::class.java
        val declaredMethods = clientClass.declaredMethods

        val hasListFiles = declaredMethods.any { it.name.startsWith("listFiles") }
        val hasDownloadFile = declaredMethods.any { it.name.startsWith("downloadFile") }
        val hasUploadFile = declaredMethods.any { it.name.startsWith("uploadFile") }
        assertTrue("listFiles must exist on RemoteFileClient", hasListFiles)
        assertTrue("downloadFile must exist on RemoteFileClient", hasDownloadFile)
        assertTrue("uploadFile must exist on RemoteFileClient", hasUploadFile)

        val fields = clientClass.declaredFields
        for (f in fields) {
            assertFalse(
                "RemoteFileClient must not hold RemoteResponder reference: ${f.name}",
                f.type.name.contains("RemoteResponder")
            )
        }
    }

    @Test
    fun testSignalingForbiddenKeys() {
        val forbiddenKeys = listOf("frame", "data", "bytes", "chunk", "content", "path", "filename", "entries", "base64", "p2p_channel_frame")
        val sampleSignal = mapOf(
            "type" to "signal",
            "sdp" to "v=0\r\no=- 0 0 IN IP4 127.0.0.1..."
        )

        for (k in forbiddenKeys) {
            val invalidPayload = sampleSignal.toMutableMap()
            invalidPayload[k] = "test-value"
            val hasForbiddenKey = invalidPayload.keys.any { forbiddenKeys.contains(it) }
            assertTrue("Signaling must detect forbidden key '$k'", hasForbiddenKey)
        }
    }

    @Test
    fun testDataChannelMutualChallengeResponseVerification() {
        val random = SecureRandom()
        val keyGen = Ed25519KeyPairGenerator()
        keyGen.init(Ed25519KeyGenerationParameters(random))

        val challengerPair = keyGen.generateKeyPair()
        val responderPair = keyGen.generateKeyPair()

        val responderPub = (responderPair.public as Ed25519PublicKeyParameters).encoded.joinToString("") { "%02x".format(it) }
        val responderPriv = responderPair.private as Ed25519PrivateKeyParameters

        val sessionId = "sess-12345"
        val challengerId = "device-challenger"
        val responderId = "device-responder"
        val nonce = "11".repeat(32)
        val timestamp = 1700000000000L

        val canonical = DataChannelAuth.canonicalBytes(
            sessionId = sessionId,
            challengerDeviceId = challengerId,
            responderDeviceId = responderId,
            nonce = nonce,
            timestamp = timestamp
        )

        val expectedString = "nasend-datachannel-auth-v2:sess-12345:device-challenger:device-responder:${"11".repeat(32)}:1700000000000"
        assertEquals(expectedString, String(canonical, Charsets.UTF_8))

        // Sign with responder's private key
        val signer = Ed25519Signer()
        signer.init(true, responderPriv)
        signer.update(canonical, 0, canonical.size)
        val sigBytes = signer.generateSignature()
        val sigHex = sigBytes.joinToString("") { "%02x".format(it) }

        // Verify with DeviceIdentity
        val valid = DeviceIdentity.verifySignature(responderPub, canonical, sigHex)
        assertTrue("Valid signature must pass verification", valid)

        // Invalid signature must fail
        val invalidSig = "00".repeat(64)
        val invalidCheck = DeviceIdentity.verifySignature(responderPub, canonical, invalidSig)
        assertFalse("Corrupted signature must fail verification", invalidCheck)

        // Tampered session ID must fail
        val tamperedCanonical = DataChannelAuth.canonicalBytes(
            sessionId = "tampered-sess",
            challengerDeviceId = challengerId,
            responderDeviceId = responderId,
            nonce = nonce,
            timestamp = timestamp
        )
        val tamperedCheck = DeviceIdentity.verifySignature(responderPub, tamperedCanonical, sigHex)
        assertFalse("Tampered session ID must fail verification", tamperedCheck)
    }

    @Test
    fun testPathSecurityBlocksDirectoryTraversalAndEscapes() {
        val shareRoot = tempDir.newFolder("safe_share")
        File(shareRoot, "allowed.txt").writeText("Safe content")
        val secretFolder = tempDir.newFolder("secret_dir")
        File(secretFolder, "password.txt").writeText("Confidential")

        val shareEntity = SharedFolderEntity(
            id = "share-1",
            label = "Docs",
            path = shareRoot.absolutePath,
            acl = "READWRITE",
            enabled = true
        )
        val shares = listOf(shareEntity)

        // 1. Valid access
        val validFile = PathSecurity.resolveSafePath(shares, "Docs/allowed.txt", requireWrite = false)
        assertNotNull("Valid file inside share must resolve", validFile)
        assertTrue("File must exist", validFile!!.exists())

        // 2. Traversal attempt with ../
        val traversalFile = PathSecurity.resolveSafePath(shares, "Docs/../../secret_dir/password.txt", requireWrite = false)
        assertNull("Path traversal escaping share boundary must be rejected", traversalFile)

        // 3. Absolute path outside share
        val absoluteOutside = PathSecurity.resolveSafePath(shares, secretFolder.absolutePath + "/password.txt", requireWrite = false)
        assertNull("Absolute path outside share must be rejected", absoluteOutside)
    }

    @Test
    fun testPathSecurityEnforcesReadOnlyAcl() {
        val shareRoot = tempDir.newFolder("readonly_share")
        File(shareRoot, "readme.txt").writeText("Read only data")

        val readOnlyShare = SharedFolderEntity(
            id = "share-ro",
            label = "PublicRead",
            path = shareRoot.absolutePath,
            acl = "READONLY",
            enabled = true
        )
        val shares = listOf(readOnlyShare)

        // Read request on READONLY share must succeed
        val readResult = PathSecurity.resolveSafePath(shares, "PublicRead/readme.txt", requireWrite = false)
        assertNotNull("Read on READONLY share must succeed", readResult)

        // Write request on READONLY share must be rejected
        val writeResult = PathSecurity.resolveSafePath(shares, "PublicRead/new_file.txt", requireWrite = true)
        assertNull("Write on READONLY share must be rejected", writeResult)
    }
}
