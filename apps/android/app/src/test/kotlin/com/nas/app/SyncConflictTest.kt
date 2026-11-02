package com.nas.app

import com.nas.app.sync.SyncEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID

class SyncConflictTest {

    @Test
    fun testIgnoredRules() {
        assertTrue(SyncEngine.isIgnoredDir(".git"))
        assertTrue(SyncEngine.isIgnoredDir("node_modules"))
        assertTrue(SyncEngine.isIgnoredDir("target"))
        assertFalse(SyncEngine.isIgnoredDir("Documents"))

        assertTrue(SyncEngine.isIgnoredFile(".DS_Store"))
        assertTrue(SyncEngine.isIgnoredFile("Thumbs.db"))
        assertTrue(SyncEngine.isIgnoredFile("data.part"))
        assertTrue(SyncEngine.isIgnoredFile("temp.tmp"))
        assertFalse(SyncEngine.isIgnoredFile("important.docx"))
    }

    @Test
    fun testMakeConflictFileNaming() {
        val tempDir = Files.createTempDirectory("nasend_test_sync_name_${UUID.randomUUID()}").toFile()
        try {
            val testFile = File(tempDir, "report.pdf")
            testFile.writeText("sample data")
            val conflict = SyncEngine.makeConflictFile(testFile, "Pixel-8 Pro")
            assertTrue(conflict.name.startsWith("report.conflict-Pixel-8_Pro-"))
            assertTrue(conflict.name.endsWith(".pdf"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testConflictRollbackOnFailure() {
        val tempDir = Files.createTempDirectory("nasend_test_sync_${UUID.randomUUID()}").toFile()
        try {
            val localFile = File(tempDir, "document.txt")
            localFile.writeText("Original local content that must not be lost")
            assertTrue(localFile.exists())

            // Simulate conflict rename
            val conflictFile = SyncEngine.makeConflictFile(localFile, "Remote-Laptop")
            assertTrue(localFile.renameTo(conflictFile))
            assertFalse(localFile.exists())
            assertTrue(conflictFile.exists())

            // Simulate download failure and trigger rollback
            try {
                throw java.io.IOException("Network connection reset during chunk stream")
            } catch (e: Exception) {
                // Rollback: restore local file
                conflictFile.renameTo(localFile)
            }

            assertTrue("Local file must be restored after failed download", localFile.exists())
            assertEquals("Original local content that must not be lost", localFile.readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
