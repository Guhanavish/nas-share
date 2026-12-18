package com.nas.app.transfer

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class TransferMeta(
    val transfer_id: String,
    val destination: String,
    val source_device_id: String,
    val expected_size: Long,
    var current_size: Long,
    val sha256: String? = null,
    val created_at: Long,
    var updated_at: Long
)

data class IncompleteTransfer(
    val transfer_id: String,
    val destination: String,
    val source_device_id: String,
    val verified_bytes: Long,
    val total_bytes: Long,
    val last_error: String? = null,
    val is_destination_safe: Boolean = true,
    val part_path: String
)

sealed class WriteChunkResult {
    data class InProgress(val currentSize: Long, val bytesWritten: Int) : WriteChunkResult()
    data class Completed(val currentSize: Long, val bytesWritten: Int) : WriteChunkResult()
    data class Duplicate(val currentSize: Long) : WriteChunkResult()
}

sealed class TransferException(message: String) : Exception(message) {
    class DestinationLocked : TransferException("Destination locked by concurrent transfer")
    class NotFound : TransferException("Transfer not found")
    class DeviceMismatch : TransferException("Transfer owned by another device")
    class OffsetGap(val expected: Long, val got: Long) : TransferException("Offset gap detected: expected $expected, got $got")
    class InvalidOverlap(val current: Long, val offset: Long, val len: Int) : TransferException("Invalid chunk overlap: current size $current, chunk at $offset with length $len")
    class ChecksumMismatch(val expected: String, val calculated: String) : TransferException("SHA-256 checksum mismatch: expected $expected, calculated $calculated")
}

class TransferManager {
    private val transfers = ConcurrentHashMap<String, TransferMeta>()
    private val activeDestinations = ConcurrentHashMap<String, String>() // destination canonicalPath -> transfer_id
    private val json = Json { ignoreUnknownKeys = true }

    fun getTempPaths(destination: File, transferId: String): Pair<File, File> {
        // Never let a caller-supplied id escape the share via path separators.
        require(TRANSFER_ID.matches(transferId)) { "Invalid transfer id" }
        val parent = destination.parentFile ?: File(".")
        val filename = destination.name
        val partFile = File(parent, ".$filename.nas-$transferId.part")
        val metaFile = File(parent, ".$filename.nas-$transferId.meta.json")
        return Pair(partFile, metaFile)
    }

    @Synchronized
    fun initOrResume(
        transferId: String,
        destination: File,
        sourceDeviceId: String,
        expectedSize: Long,
        sha256: String?
    ): TransferMeta {
        val canonDest = destination.canonicalPath
        val lockedBy = activeDestinations[canonDest]
        if (lockedBy != null && lockedBy != transferId) {
            throw TransferException.DestinationLocked()
        }

        val (partFile, metaFile) = getTempPaths(destination, transferId)

        // 1. Check if meta file exists on disk
        if (metaFile.exists()) {
            try {
                val content = metaFile.readText()
                val meta = json.decodeFromString<TransferMeta>(content)
                // The metadata file is just data on disk: never trust its
                // destination. It must match the path resolved by the server.
                if (File(meta.destination).canonicalPath != canonDest) {
                    throw IllegalStateException("Destination mismatch in transfer metadata")
                }
                if (meta.source_device_id != sourceDeviceId) {
                    throw TransferException.DeviceMismatch()
                }
                if (meta.expected_size != expectedSize) {
                    throw IllegalStateException("Expected size mismatch with existing transfer")
                }
                if (partFile.exists()) {
                    meta.current_size = partFile.length()
                }
                activeDestinations[canonDest] = transferId
                transfers[transferId] = meta
                return meta
            } catch (e: Exception) {
                if (e is TransferException) throw e
                // Otherwise re-initialize fresh
            }
        }

        // 2. Fresh transfer
        destination.parentFile?.mkdirs()
        partFile.parentFile?.mkdirs()
        partFile.writeBytes(ByteArray(0))

        val now = System.currentTimeMillis()
        val meta = TransferMeta(
            transfer_id = transferId,
            destination = canonDest,
            source_device_id = sourceDeviceId,
            expected_size = expectedSize,
            current_size = 0L,
            sha256 = sha256,
            created_at = now,
            updated_at = now
        )

        try {
            metaFile.writeText(json.encodeToString(meta))
        } catch (_: Exception) {}

        activeDestinations[canonDest] = transferId
        transfers[transferId] = meta
        return meta
    }

    @Synchronized
    fun writeChunk(
        transferId: String,
        offset: Long,
        data: ByteArray,
        sourceDeviceId: String
    ): WriteChunkResult {
        val meta = transfers[transferId] ?: throw TransferException.NotFound()

        if (meta.source_device_id != sourceDeviceId) {
            throw TransferException.DeviceMismatch()
        }

        val destination = File(meta.destination)
        val (partFile, metaFile) = getTempPaths(destination, transferId)

        // Gap check
        if (offset > meta.current_size) {
            throw TransferException.OffsetGap(expected = meta.current_size, got = offset)
        }

        // Idempotent duplicate chunk check
        val chunkEnd = offset + data.size
        if (chunkEnd <= meta.current_size) {
            return WriteChunkResult.Duplicate(meta.current_size)
        }

        // Invalid overlap check
        if (offset < meta.current_size && chunkEnd > meta.current_size) {
            throw TransferException.InvalidOverlap(current = meta.current_size, offset = offset, len = data.size)
        }

        // Append chunk
        RandomAccessFile(partFile, "rw").use { raf ->
            raf.seek(offset)
            raf.write(data)
        }

        meta.current_size = chunkEnd
        meta.updated_at = System.currentTimeMillis()

        try {
            metaFile.writeText(json.encodeToString(meta))
        } catch (_: Exception) {}

        // Check if upload is complete
        if (meta.current_size >= meta.expected_size) {
            // Truncate to exact expected size
            RandomAccessFile(partFile, "rw").use { raf ->
                raf.setLength(meta.expected_size)
            }

            // Verify final SHA-256 digest
            if (!meta.sha256.isNullOrBlank()) {
                val calculated = calculateSha256(partFile)
                if (!calculated.equals(meta.sha256, ignoreCase = true)) {
                    // Preserve original destination! Do not overwrite destination.
                    throw TransferException.ChecksumMismatch(expected = meta.sha256, calculated = calculated)
                }
            }

            // Verification succeeded -> Atomically replace destination
            atomicReplace(partFile, destination)

            // Clean up metadata & locks
            metaFile.delete()
            activeDestinations.remove(meta.destination)
            transfers.remove(transferId)

            return WriteChunkResult.Completed(currentSize = meta.current_size, bytesWritten = data.size)
        }

        return WriteChunkResult.InProgress(currentSize = meta.current_size, bytesWritten = data.size)
    }

    @Synchronized
    fun completeZeroByte(transferId: String, sourceDeviceId: String): WriteChunkResult {
        val meta = transfers[transferId] ?: throw TransferException.NotFound()

        if (meta.source_device_id != sourceDeviceId) {
            throw TransferException.DeviceMismatch()
        }

        val destination = File(meta.destination)
        val (partFile, metaFile) = getTempPaths(destination, transferId)

        partFile.writeBytes(ByteArray(0))

        if (!meta.sha256.isNullOrBlank()) {
            val emptySha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
            if (!emptySha256.equals(meta.sha256, ignoreCase = true)) {
                throw TransferException.ChecksumMismatch(expected = meta.sha256, calculated = emptySha256)
            }
        }

        atomicReplace(partFile, destination)
        metaFile.delete()
        activeDestinations.remove(meta.destination)
        transfers.remove(transferId)

        return WriteChunkResult.Completed(currentSize = 0L, bytesWritten = 0)
    }

    private fun atomicReplace(src: File, dst: File) {
        if (dst.exists()) {
            val backup = File(dst.parentFile, "${dst.name}.bak-${System.currentTimeMillis()}")
            if (dst.renameTo(backup)) {
                if (!src.renameTo(dst)) {
                    backup.renameTo(dst)
                    throw java.io.IOException("Failed to rename part to destination")
                }
                backup.delete()
            } else {
                if (!src.renameTo(dst)) {
                    dst.delete()
                    if (!src.renameTo(dst)) {
                        throw java.io.IOException("Failed to replace destination")
                    }
                }
            }
        } else {
            if (!src.renameTo(dst)) {
                throw java.io.IOException("Failed to rename part to destination")
            }
        }
    }

    fun getActiveTransfers(): List<TransferMeta> = transfers.values.toList()

    @Synchronized
    fun cancelTransfer(transferId: String) {
        val meta = transfers.remove(transferId) ?: return
        activeDestinations.remove(meta.destination)
        val destination = File(meta.destination)
        val (partFile, metaFile) = getTempPaths(destination, transferId)
        partFile.delete()
        metaFile.delete()
    }

    fun discoverIncompleteTransfers(storageDirs: List<File>): List<IncompleteTransfer> {
        val results = mutableListOf<IncompleteTransfer>()
        for (dir in storageDirs) {
            if (!dir.exists() || !dir.isDirectory) continue
            val files = dir.listFiles() ?: continue
            for (file in files) {
                if (file.isFile && file.name.endsWith(".meta.json") && file.name.contains(".nas-")) {
                    try {
                        val meta = json.decodeFromString<TransferMeta>(file.readText())
                        val partName = file.name.replace(".meta.json", ".part")
                        val partFile = File(file.parentFile, partName)
                        val verifiedBytes = if (partFile.exists()) partFile.length() else 0L
                        val isSafe = !File(meta.destination).exists()
                        results.add(
                            IncompleteTransfer(
                                transfer_id = meta.transfer_id,
                                destination = meta.destination,
                                source_device_id = meta.source_device_id,
                                verified_bytes = verifiedBytes,
                                total_bytes = meta.expected_size,
                                is_destination_safe = isSafe,
                                part_path = partFile.absolutePath
                            )
                        )
                    } catch (_: Exception) {}
                }
            }
        }
        return results
    }

    fun discardPartialFile(transferId: String, storageDirs: List<File>): Boolean {
        var deleted = false
        transfers.remove(transferId)
        for (dir in storageDirs) {
            if (!dir.exists() || !dir.isDirectory) continue
            val files = dir.listFiles() ?: continue
            for (file in files) {
                if (file.name.contains(".nas-$transferId.")) {
                    file.delete()
                    deleted = true
                }
            }
        }
        return deleted
    }

    companion object {
        private val TRANSFER_ID = Regex("^[A-Za-z0-9_-]{1,64}$")

        fun calculateSha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(65536)
                var bytesRead: Int
                while (input.read(buffer).also { bytesRead = it } != -1) {
                    digest.update(buffer, 0, bytesRead)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun cleanAbandoned(dir: File, maxAgeMs: Long = 24 * 3600 * 1000L) {
            val now = System.currentTimeMillis()
            val files = dir.listFiles() ?: return
            for (file in files) {
                if (file.isDirectory) {
                    cleanAbandoned(file, maxAgeMs)
                } else if (file.isFile && file.name.endsWith(".meta.json") && file.name.contains(".nas-")) {
                    if (now - file.lastModified() > maxAgeMs) {
                        val partName = file.name.replace(".meta.json", ".part")
                        val partFile = File(file.parentFile, partName)
                        partFile.delete()
                        file.delete()
                    }
                }
            }
        }
    }
}
