package com.nas.app.remote

import com.nas.app.NasApplication
import com.nas.app.security.PathSecurity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/**
 * Direct P2P FileProto responder over authenticated WebRTC DataChannels.
 * Product Invariant: File contents, filenames, and file paths never pass through Cloudflare.
 */
object RemoteResponder {
    const val MAX_CHUNK_SIZE = 65536 // 64KB bounded chunk

    fun attach() {}
    fun detach() {}

    suspend fun handleFileProtoOp(
        fromDeviceId: String,
        op: FileProtoOp
    ): FileProtoResp = withContext(Dispatchers.IO) {
        val db = NasApplication.instance.database
        val trusted = db.trustedDeviceDao().getById(fromDeviceId)
            ?: return@withContext FileProtoResp(ok = false, error = "Untrusted device")

        if (trusted.isRevoked) {
            return@withContext FileProtoResp(ok = false, error = "Device is revoked")
        }

        val sharedFolders = db.sharedFolderDao().getEnabled()
        if (sharedFolders.isEmpty()) {
            return@withContext FileProtoResp(ok = false, error = "No shared folders enabled")
        }

        when (op.op) {
            "list" -> {
                val cleaned = op.path.trim().removePrefix("/").removePrefix("\\")
                if (cleaned.isEmpty()) {
                    val entries = mutableListOf<RelayFileEntry>()
                    for (folder in sharedFolders) {
                        val f = File(folder.path)
                        if (f.exists() && f.isDirectory) {
                            f.listFiles()?.filterNot { isInternalFile(it.name) }?.forEach { file ->
                                entries.add(
                                    RelayFileEntry(
                                        name = "${folder.label}/${file.name}",
                                        entry_type = if (file.isDirectory) "dir" else "file",
                                        size = if (file.isDirectory) 0L else file.length(),
                                        mtime = file.lastModified()
                                    )
                                )
                            }
                        }
                    }
                    FileProtoResp(ok = true, entries = entries)
                } else {
                    val safeDir = PathSecurity.resolveSafePath(sharedFolders, op.path, requireWrite = false)
                    if (safeDir == null || !safeDir.exists() || !safeDir.isDirectory) {
                        FileProtoResp(ok = false, error = "Directory not found or access denied")
                    } else {
                        val entries = mutableListOf<RelayFileEntry>()
                        safeDir.listFiles()?.filterNot { isInternalFile(it.name) }?.forEach { file ->
                            entries.add(
                                RelayFileEntry(
                                    name = file.name,
                                    entry_type = if (file.isDirectory) "dir" else "file",
                                    size = if (file.isDirectory) 0L else file.length(),
                                    mtime = file.lastModified()
                                )
                            )
                        }
                        FileProtoResp(ok = true, entries = entries)
                    }
                }
            }
            "stat" -> {
                val file = PathSecurity.resolveSafePath(sharedFolders, op.path, requireWrite = false)
                if (file == null || !file.exists()) {
                    FileProtoResp(ok = false, error = "File not found or access denied")
                } else {
                    val hash = if (!file.isDirectory) calculateSha256(file) else null
                    FileProtoResp(
                        ok = true,
                        total = file.length(),
                        size = file.length(),
                        hash = hash
                    )
                }
            }
            "read" -> {
                val file = PathSecurity.resolveSafePath(sharedFolders, op.path, requireWrite = false)
                if (file == null || !file.exists() || file.isDirectory) {
                    FileProtoResp(ok = false, error = "File not found or access denied")
                } else {
                    val total = file.length()
                    val offset = op.offset.coerceAtLeast(0)
                    if (offset >= total) {
                        FileProtoResp(ok = false, error = "Offset out of range")
                    } else {
                        val toRead = op.len.coerceIn(1, MAX_CHUNK_SIZE.toLong()).toInt()
                        val bytes = ByteArray(toRead)
                        val actualRead = RandomAccessFile(file, "r").use { raf ->
                            raf.seek(offset)
                            raf.read(bytes, 0, toRead)
                        }
                        if (actualRead <= 0) {
                            FileProtoResp(ok = true, data_b64 = "", total = total, size = total, bytes_read = 0)
                        } else {
                            val chunk = if (actualRead == toRead) bytes else bytes.copyOf(actualRead)
                            val b64 = Base64.getEncoder().encodeToString(chunk)
                            FileProtoResp(ok = true, data_b64 = b64, total = total, size = total, bytes_read = actualRead)
                        }
                    }
                }
            }
            "write" -> {
                val file = PathSecurity.resolveSafePath(sharedFolders, op.path, requireWrite = true)
                if (file == null) {
                    FileProtoResp(ok = false, error = "Access denied: destination outside shared folder or folder is read-only")
                } else {
                    val b64 = op.data_b64 ?: ""
                    val bytes = if (b64.isNotEmpty()) Base64.getDecoder().decode(b64) else ByteArray(0)
                    // A write must be verifiable, and the hash identifies the
                    // transfer so concurrent uploads never share a part file.
                    val expectedHash = op.hash
                    if (expectedHash.isNullOrBlank()) {
                        return@withContext FileProtoResp(ok = false, error = "Checksum required for write")
                    }
                    val partFile = File(file.parentFile, "${file.name}.${expectedHash.take(16)}.part-upload")
                    partFile.parentFile?.mkdirs()
                    RandomAccessFile(partFile, "rw").use { raf ->
                        raf.seek(op.offset.coerceAtLeast(0))
                        raf.write(bytes)
                    }
                    val totalSize = op.total_size ?: (op.offset + bytes.size)
                    if (partFile.length() >= totalSize) {
                        val actualHash = calculateSha256(partFile)
                        if (!actualHash.equals(expectedHash, ignoreCase = true)) {
                            partFile.delete()
                            return@withContext FileProtoResp(ok = false, error = "Checksum mismatch: expected $expectedHash, calculated $actualHash")
                        }
                        if (file.exists()) {
                            val bak = File(file.parentFile, "${file.name}.bak-${UUID.randomUUID()}")
                            if (!file.renameTo(bak)) {
                                partFile.delete()
                                return@withContext FileProtoResp(ok = false, error = "Failed to backup destination file")
                            }
                            if (!partFile.renameTo(file)) {
                                bak.renameTo(file)
                                partFile.delete()
                                return@withContext FileProtoResp(ok = false, error = "Failed to finalize destination file")
                            }
                            bak.delete()
                        } else {
                            if (!partFile.renameTo(file)) {
                                partFile.delete()
                                return@withContext FileProtoResp(ok = false, error = "Failed to finalize destination file")
                            }
                        }
                    }
                    FileProtoResp(ok = true, bytes_written = bytes.size)
                }
            }
            else -> FileProtoResp(ok = false, error = "Unsupported op: ${op.op}")
        }
    }

    /** Partial and rollback files must never be listed as real content. */
    private fun isInternalFile(name: String): Boolean =
        listOf(".part-upload", ".part", ".tmp", ".nas-part", ".pool-part", ".pool-bak")
            .any { name.endsWith(it, ignoreCase = true) } ||
            Regex("\\.(bak|part-sync)-[0-9a-fA-F-]{8,}$").containsMatchIn(name)

    private fun calculateSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(65536)
            var n: Int
            while (input.read(buf).also { n = it } != -1) {
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
