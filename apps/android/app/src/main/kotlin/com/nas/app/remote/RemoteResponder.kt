package com.nas.app.remote

import com.nas.app.NasApplication
import com.nas.app.pairing.DeviceIdentity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.util.Base64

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
        op: FileProtoOp,
        signature: String,
        nonce: String,
        timestamp: Long
    ): FileProtoResp = withContext(Dispatchers.IO) {
        val db = NasApplication.instance.database
        val trusted = db.trustedDeviceDao().getById(fromDeviceId)
            ?: return@withContext FileProtoResp(ok = false, error = "Untrusted device")

        if (trusted.isRevoked) {
            return@withContext FileProtoResp(ok = false, error = "Device is revoked")
        }

        // Mutual Ed25519 authentication
        val canonical = "nasend-datachannel-auth-v1:$nonce:$timestamp"
        val verified = DeviceIdentity.verifySignature(
            pubkeyHex = trusted.pubkey,
            message = canonical.toByteArray(Charsets.UTF_8),
            signatureHex = signature
        )
        if (!verified) {
            return@withContext FileProtoResp(ok = false, error = "Signature verification failed")
        }

        when (op.op) {
            "list" -> {
                val sharedFolders = db.sharedFolderDao().getEnabled()
                val entries = mutableListOf<RelayFileEntry>()
                for (folder in sharedFolders) {
                    val f = File(folder.path)
                    if (f.exists() && f.isDirectory) {
                        f.listFiles()?.forEach { file ->
                            entries.add(
                                RelayFileEntry(
                                    name = file.name,
                                    entry_type = if (file.isDirectory) "dir" else "file",
                                    size = if (file.isDirectory) 0L else file.length(),
                                    mtime = file.lastModified()
                                )
                            )
                        }
                    }
                }
                FileProtoResp(ok = true, entries = entries)
            }
            "stat" -> {
                val file = resolveFile(op.path)
                if (file == null || !file.exists()) {
                    FileProtoResp(ok = false, error = "File not found")
                } else {
                    FileProtoResp(
                        ok = true,
                        total = file.length()
                    )
                }
            }
            "read" -> {
                val file = resolveFile(op.path)
                if (file == null || !file.exists() || file.isDirectory) {
                    FileProtoResp(ok = false, error = "File not found")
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
                            FileProtoResp(ok = true, data_b64 = "", total = total)
                        } else {
                            val chunk = if (actualRead == toRead) bytes else bytes.copyOf(actualRead)
                            val b64 = Base64.getEncoder().encodeToString(chunk)
                            FileProtoResp(ok = true, data_b64 = b64, total = total)
                        }
                    }
                }
            }
            else -> FileProtoResp(ok = false, error = "Unsupported op: ${op.op}")
        }
    }

    private suspend fun resolveFile(path: String): File? {
        val clean = path.trim().removePrefix("/").removePrefix("\\")
        val db = NasApplication.instance.database
        val folders = db.sharedFolderDao().getEnabled()
        for (folder in folders) {
            val base = File(folder.path)
            val candidate = if (clean.isEmpty()) base else File(base, clean)
            try {
                if (candidate.canonicalPath.startsWith(base.canonicalPath)) {
                    if (candidate.exists()) return candidate
                }
            } catch (_: Exception) {}
        }
        return null
    }
}
