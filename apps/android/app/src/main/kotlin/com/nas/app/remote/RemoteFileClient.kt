package com.nas.app.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Remote file client using authenticated WebRTC DataChannels.
 * Invariant: File contents, paths, listings, and names NEVER pass through Cloudflare.
 * Local responder shortcut is strictly removed; all operations execute across verified DataChannels.
 */
class RemoteFileClient {

    suspend fun listFiles(deviceId: String, path: String): List<RelayFileEntry> = withContext(Dispatchers.IO) {
        WebRtcTransferManager.listFiles(deviceId, path)
    }

    suspend fun statFile(deviceId: String, path: String): Long? = withContext(Dispatchers.IO) {
        WebRtcTransferManager.statFile(deviceId, path)
    }

    suspend fun readChunk(deviceId: String, path: String, offset: Long, len: Int): ByteArray = withContext(Dispatchers.IO) {
        WebRtcTransferManager.readChunk(deviceId, path, offset, len)
    }

    suspend fun downloadFile(
        deviceId: String,
        remotePath: String,
        destinationFile: File,
        offset: Long = 0,
        onProgress: (bytesDownloaded: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        WebRtcTransferManager.downloadFile(
            deviceId = deviceId,
            remotePath = remotePath,
            destinationFile = destinationFile,
            offset = offset,
            onProgress = onProgress
        )
    }

    suspend fun uploadFile(
        deviceId: String,
        localFile: File,
        remotePath: String,
        onProgress: (bytesUploaded: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        WebRtcTransferManager.uploadFile(
            deviceId = deviceId,
            localFile = localFile,
            remotePath = remotePath,
            onProgress = onProgress
        )
    }
}
