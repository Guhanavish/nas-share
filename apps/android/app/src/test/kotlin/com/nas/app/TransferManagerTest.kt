package com.nas.app

import com.nas.app.transfer.TransferException
import com.nas.app.transfer.TransferManager
import com.nas.app.transfer.WriteChunkResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID

class TransferManagerTest {

    @Test
    fun testTransferLifecycleAndVerification() {
        val tempDir = Files.createTempDirectory("nasend_test_transfer_${UUID.randomUUID()}").toFile()
        try {
            val mgr = TransferManager()
            val dest = File(tempDir, "test_upload.dat")
            val tid = "test-transfer-123"
            val deviceA = "device-a"

            val sampleData = "Hello, resilient world! 1234567890".toByteArray(Charsets.UTF_8)
            val totalSize = sampleData.size.toLong()

            val md = MessageDigest.getInstance("SHA-256")
            val expectedHash = md.digest(sampleData).joinToString("") { "%02x".format(it) }

            // 1. Init transfer
            val meta = mgr.initOrResume(tid, dest, deviceA, totalSize, expectedHash)
            assertEquals(totalSize, meta.expected_size)

            // 2. Concurrent transfer to same destination by different device blocked
            assertThrows(TransferException.DestinationLocked::class.java) {
                mgr.initOrResume("transfer-456", dest, "device-b", totalSize, null)
            }

            // 3. Offset gap blocked
            assertThrows(TransferException.OffsetGap::class.java) {
                mgr.writeChunk(tid, 10L, sampleData.copyOfRange(10, sampleData.size), deviceA)
            }

            // 4. First chunk write (0..10)
            val chunk1 = sampleData.copyOfRange(0, 10)
            val chunk1Res = mgr.writeChunk(tid, 0L, chunk1, deviceA)
            assertTrue(chunk1Res is WriteChunkResult.InProgress)
            assertEquals(10L, (chunk1Res as WriteChunkResult.InProgress).currentSize)

            // 5. Idempotent duplicate retry
            val dupRes = mgr.writeChunk(tid, 0L, chunk1, deviceA)
            assertTrue(dupRes is WriteChunkResult.Duplicate)
            assertEquals(10L, (dupRes as WriteChunkResult.Duplicate).currentSize)

            // 6. Invalid overlap blocked (offset 5, length 10 -> ends at 15)
            val overlap = sampleData.copyOfRange(5, 15)
            assertThrows(TransferException.InvalidOverlap::class.java) {
                mgr.writeChunk(tid, 5L, overlap, deviceA)
            }

            // 7. Complete transfer with chunk 2 (10..end)
            val chunk2 = sampleData.copyOfRange(10, sampleData.size)
            val chunk2Res = mgr.writeChunk(tid, 10L, chunk2, deviceA)
            assertTrue(chunk2Res is WriteChunkResult.Completed)
            assertEquals(totalSize, (chunk2Res as WriteChunkResult.Completed).currentSize)

            // 8. Verify final destination file exists and matches sample data
            assertTrue(dest.exists())
            assertEquals(String(sampleData), dest.readText(Charsets.UTF_8))

            // 9. Destination unlocked after completion
            val nextTransfer = mgr.initOrResume("transfer-new", dest, deviceA, 10L, null)
            assertNotNull(nextTransfer)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testZeroByteTransfer() {
        val tempDir = Files.createTempDirectory("nasend_test_zero_${UUID.randomUUID()}").toFile()
        try {
            val mgr = TransferManager()
            val dest = File(tempDir, "empty.txt")
            val tid = "zero-byte-transfer"
            val deviceA = "device-a"

            val emptyHash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

            mgr.initOrResume(tid, dest, deviceA, 0L, emptyHash)
            val res = mgr.completeZeroByte(tid, deviceA)

            assertTrue(res is WriteChunkResult.Completed)
            assertEquals(0L, (res as WriteChunkResult.Completed).currentSize)
            assertTrue(dest.exists())
            assertEquals(0L, dest.length())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testChecksumMismatchPreservesDestination() {
        val tempDir = Files.createTempDirectory("nasend_test_mismatch_${UUID.randomUUID()}").toFile()
        try {
            val mgr = TransferManager()
            val dest = File(tempDir, "original.txt").apply { writeText("original content") }
            val tid = "mismatch-transfer"
            val deviceA = "device-a"

            val newData = "new tampered content".toByteArray(Charsets.UTF_8)
            val bogusHash = "0000000000000000000000000000000000000000000000000000000000000000"

            mgr.initOrResume(tid, dest, deviceA, newData.size.toLong(), bogusHash)

            assertThrows(TransferException.ChecksumMismatch::class.java) {
                mgr.writeChunk(tid, 0L, newData, deviceA)
            }

            // Original destination must remain completely untouched!
            assertTrue(dest.exists())
            assertEquals("original content", dest.readText(Charsets.UTF_8))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
