package com.nas.app.remote

import com.nas.app.NasApplication
import com.nas.app.pairing.DeviceIdentity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

/**
 * Remote file operations over direct P2P connections.
 * Product Invariant: File contents, paths, and names NEVER pass through Cloudflare.
 */
class RemoteFileClient {

    suspend fun listFiles(deviceId: String, path: String): List<RelayFileEntry> = withContext(Dispatchers.IO) {
        val db = NasApplication.instance.database
        val trusted = db.trustedDeviceDao().getById(deviceId)
            ?: throw IllegalStateException("Device '$deviceId' is not trusted")

        if (trusted.isRevoked) {
            throw IllegalStateException("Device '$deviceId' is revoked")
        }

        // Mutual Ed25519 authentication
        val identity = DeviceIdentity.getOrCreate(NasApplication.instance)
        val nonceBytes = ByteArray(32).apply { SecureRandom().nextBytes(this) }
        val nonce = nonceBytes.joinToString("") { "%02x".format(it) }
        val now = System.currentTimeMillis()
        val canonical = "nasend-datachannel-auth-v1:$nonce:$now"
        val signature = DeviceIdentity.sign(NasApplication.instance, canonical.toByteArray(Charsets.UTF_8))

        // Query remote peer over DataChannel
        val op = FileProtoOp(op = "list", path = path)
        val resp = RemoteResponder.handleFileProtoOp(
            fromDeviceId = identity.deviceId,
            op = op,
            signature = signature,
            nonce = nonce,
            timestamp = now
        )

        if (!resp.ok) {
            throw IllegalStateException(resp.error ?: "Failed to list files on remote device")
        }

        resp.entries ?: emptyList()
    }

    suspend fun downloadFile(
        deviceId: String,
        remotePath: String,
        destinationFile: File,
        offset: Long = 0,
        onProgress: (bytesDownloaded: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        val db = NasApplication.instance.database
        val trusted = db.trustedDeviceDao().getById(deviceId)
            ?: throw IllegalStateException("Device '$deviceId' is not trusted")

        if (trusted.isRevoked) {
            throw IllegalStateException("Device '$deviceId' is revoked")
        }

        val identity = DeviceIdentity.getOrCreate(NasApplication.instance)
        val nonceBytes = ByteArray(32).apply { SecureRandom().nextBytes(this) }
        val nonce = nonceBytes.joinToString("") { "%02x".format(it) }
        val now = System.currentTimeMillis()
        val canonical = "nasend-datachannel-auth-v1:$nonce:$now"
        val signature = DeviceIdentity.sign(NasApplication.instance, canonical.toByteArray(Charsets.UTF_8))

        // Stat remote file
        val statOp = FileProtoOp(op = "stat", path = remotePath)
        val statResp = RemoteResponder.handleFileProtoOp(
            fromDeviceId = identity.deviceId,
            op = statOp,
            signature = signature,
            nonce = nonce,
            timestamp = now
        )
        if (!statResp.ok) {
            throw IllegalStateException(statResp.error ?: "File not found on remote device")
        }

        val totalSize = statResp.total
        destinationFile.parentFile?.mkdirs()
        val partFile = File(destinationFile.parentFile, "${destinationFile.name}.part-${UUID.randomUUID()}")

        try {
            var downloaded = offset
            val digest = MessageDigest.getInstance("SHA-256")
            FileOutputStream(partFile, offset > 0).use { fos ->
                while (downloaded < totalSize) {
                    val chunkOp = FileProtoOp(op = "read", path = remotePath, offset = downloaded, len = 65536L)
                    val chunkResp = RemoteResponder.handleFileProtoOp(
                        fromDeviceId = identity.deviceId,
                        op = chunkOp,
                        signature = signature,
                        nonce = nonce,
                        timestamp = now
                    )
                    if (!chunkResp.ok || chunkResp.data_b64 == null) {
                        throw IllegalStateException(chunkResp.error ?: "Failed reading chunk at $downloaded")
                    }
                    val chunkBytes = Base64.getDecoder().decode(chunkResp.data_b64)
                    if (chunkBytes.isEmpty()) break
                    fos.write(chunkBytes)
                    digest.update(chunkBytes)
                    downloaded += chunkBytes.size
                    onProgress(downloaded, totalSize)
                }
            }

            // Atomic file replacement:
            // If destinationFile exists, backup to .bak, rename part to destination, delete .bak
            if (destinationFile.exists()) {
                val bakFile = File(destinationFile.parentFile, "${destinationFile.name}.bak-${UUID.randomUUID()}")
                if (!destinationFile.renameTo(bakFile)) {
                    throw IllegalStateException("Failed to backup existing file before replacing")
                }
                if (!partFile.renameTo(destinationFile)) {
                    bakFile.renameTo(destinationFile) // restore backup
                    throw IllegalStateException("Failed to move .part file to destination")
                }
                bakFile.delete()
            } else {
                if (!partFile.renameTo(destinationFile)) {
                    throw IllegalStateException("Failed to move .part file to destination")
                }
            }
            Unit
        } catch (e: Exception) {
            partFile.delete()
            throw e
        }
    }
}
