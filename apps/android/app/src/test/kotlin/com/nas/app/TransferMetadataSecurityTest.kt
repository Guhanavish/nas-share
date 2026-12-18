package com.nas.app

import com.nas.app.transfer.TransferManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Regression tests for the transfer_id / metadata destination write escape. */
class TransferMetadataSecurityTest {

    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("nasend-transfer").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun rejectsTransferIdWithPathSeparators() {
        val manager = TransferManager()
        val destination = File(dir, "note.txt")
        for (bad in listOf("../escape", "..\\escape", "a/b", "a\\b", "", "x".repeat(65))) {
            try {
                manager.initOrResume(bad, destination, "dev-1", 5L, null)
                fail("accepted transfer id: $bad")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun forgedMetadataDestinationIsNotTrusted() {
        val manager = TransferManager()
        val destination = File(dir, "note.txt")
        manager.initOrResume("abc123", destination, "dev-1", 5L, null)

        val metaFile = File(dir, ".note.txt.nas-abc123.meta.json")
        val victim = File(dir, "victim.txt").canonicalPath
        metaFile.writeText(metaFile.readText().replace(destination.canonicalPath, victim))

        val resumed = manager.initOrResume("abc123", destination, "dev-1", 5L, null)
        // The forged destination is discarded; the server-resolved path wins.
        assertEquals(destination.canonicalPath, resumed.destination)
    }
}
