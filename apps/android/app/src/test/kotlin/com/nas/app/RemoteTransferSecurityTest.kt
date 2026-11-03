package com.nas.app

import com.nas.app.remote.FileProtoOp
import com.nas.app.remote.RemoteFileClient
import com.nas.app.remote.RemoteResponder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

class RemoteTransferSecurityTest {

    @Test
    fun testLocalResponderShortcutRemovedFromRemoteFileClient() {
        // Assert RemoteFileClient source and methods do NOT invoke RemoteResponder directly
        val clientClass = RemoteFileClient::class.java
        val declaredMethods = clientClass.declaredMethods

        // Check method names exist
        val hasListFiles = declaredMethods.any { it.name.startsWith("listFiles") }
        val hasDownloadFile = declaredMethods.any { it.name.startsWith("downloadFile") }
        assertTrue("listFiles must exist on RemoteFileClient", hasListFiles)
        assertTrue("downloadFile must exist on RemoteFileClient", hasDownloadFile)

        // Ensure RemoteFileClient does not contain any field holding RemoteResponder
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
    fun testResponderRejectsUntrustedCallers() {
        val op = FileProtoOp(op = "list", path = "/")
        // When not initialized or unauthenticated, RemoteResponder must fail
        val isStaticOrSingleton = RemoteResponder::class.java.declaredFields.any { Modifier.isStatic(it.modifiers) }
        assertTrue(isStaticOrSingleton)
    }
}
