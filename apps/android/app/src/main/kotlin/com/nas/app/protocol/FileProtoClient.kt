package com.nas.app.protocol

import com.nas.app.NasApplication
import com.nas.app.pairing.DeviceIdentity
import com.nas.app.server.ChallengeRequest
import com.nas.app.server.ChallengeResponse
import com.nas.app.server.VerifyRequest
import com.nas.app.server.VerifyResponse
import com.nas.protocol.FileEntry
import com.nas.protocol.FileMeta
import com.nas.protocol.ListResponse
import com.nas.protocol.StatResponse
import com.nas.protocol.SyncManifestEntry
import com.nas.protocol.SyncManifestResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class FileProtoClient {

    private val json = Json { ignoreUnknownKeys = true }
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    companion object {
        private val sessionCache = ConcurrentHashMap<String, Pair<String, Long>>()

        fun invalidateSession(peerAddress: String) {
            sessionCache.remove(peerAddress)
        }
    }

    private suspend fun getSessionToken(peerAddress: String): String = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cached = sessionCache[peerAddress]
        if (cached != null && cached.second > now + 30_000) {
            return@withContext cached.first
        }

        val myIdentity = DeviceIdentity.getOrCreate(NasApplication.instance)

        // 1. Request Challenge
        val challengeUrl = "http://$peerAddress/api/auth/challenge"
        val chReqBody = json.encodeToString(ChallengeRequest.serializer(), ChallengeRequest(myIdentity.deviceId))
        val chRequest = Request.Builder()
            .url(challengeUrl)
            .post(chReqBody.toRequestBody("application/json".toMediaType()))
            .build()

        val chData = client.newCall(chRequest).execute().use { response ->
            if (!response.isSuccessful) {
                throw Exception("Challenge failed: HTTP ${response.code}")
            }
            val body = response.body?.string() ?: throw Exception("Empty challenge response")
            json.decodeFromString<ChallengeResponse>(body)
        }

        // 2. Sign canonical challenge: nasend-lan-auth-v1:{server_id}:{client_device_id}:{nonce}:{timestamp}
        val timestamp = System.currentTimeMillis()
        val canonical = "nasend-lan-auth-v1:${chData.server_id}:${myIdentity.deviceId}:${chData.challenge}:$timestamp"
        val signature = DeviceIdentity.sign(NasApplication.instance, canonical.toByteArray(Charsets.UTF_8))

        // 3. Verify
        val verifyUrl = "http://$peerAddress/api/auth/verify"
        val vReqBody = json.encodeToString(
            VerifyRequest.serializer(),
            VerifyRequest(device_id = myIdentity.deviceId, timestamp = timestamp, signature = signature)
        )
        val vRequest = Request.Builder()
            .url(verifyUrl)
            .post(vReqBody.toRequestBody("application/json".toMediaType()))
            .build()

        val vData = client.newCall(vRequest).execute().use { response ->
            if (!response.isSuccessful) {
                throw Exception("Verify failed: HTTP ${response.code}")
            }
            val body = response.body?.string() ?: throw Exception("Empty verify response")
            json.decodeFromString<VerifyResponse>(body)
        }

        sessionCache[peerAddress] = Pair(vData.session_token, vData.expires_at)
        vData.session_token
    }

    suspend fun listFiles(peerAddress: String, path: String): List<FileEntry> = withContext(Dispatchers.IO) {
        val encoded = java.net.URLEncoder.encode(path, "UTF-8")
        val url = "http://$peerAddress/api/list?path=$encoded"
        var token = getSessionToken(peerAddress)

        var request = Request.Builder().url(url).addHeader("Authorization", "Bearer $token").build()
        var response = client.newCall(request).execute()

        if (response.code == 401) {
            response.close()
            invalidateSession(peerAddress)
            token = getSessionToken(peerAddress)
            request = Request.Builder().url(url).addHeader("Authorization", "Bearer $token").build()
            response = client.newCall(request).execute()
        }

        response.use { resp ->
            if (!resp.isSuccessful) throw Exception("Failed to list files: HTTP ${resp.code}")
            val bodyString = resp.body?.string() ?: throw Exception("Empty response")
            val listResp = json.decodeFromString<ListResponse>(bodyString)
            listResp.entries
        }
    }

    suspend fun statFile(peerAddress: String, path: String): FileMeta = withContext(Dispatchers.IO) {
        val encoded = java.net.URLEncoder.encode(path, "UTF-8")
        val url = "http://$peerAddress/api/stat?path=$encoded"
        var token = getSessionToken(peerAddress)

        var request = Request.Builder().url(url).addHeader("Authorization", "Bearer $token").build()
        var response = client.newCall(request).execute()

        if (response.code == 401) {
            response.close()
            invalidateSession(peerAddress)
            token = getSessionToken(peerAddress)
            request = Request.Builder().url(url).addHeader("Authorization", "Bearer $token").build()
            response = client.newCall(request).execute()
        }

        response.use { resp ->
            if (!resp.isSuccessful) throw Exception("Failed to stat file: HTTP ${resp.code}")
            val bodyString = resp.body?.string() ?: throw Exception("Empty response")
            val statResp = json.decodeFromString<StatResponse>(bodyString)
            statResp.meta
        }
    }

    /** Bounded read used by the Pool host proxy. Never buffers more than len bytes. */
    suspend fun readChunk(
        peerAddress: String,
        path: String,
        offset: Long,
        len: Int,
    ): ByteArray = withContext(Dispatchers.IO) {
        val bounded = len.coerceIn(1, 64 * 1024)
        val encoded = java.net.URLEncoder.encode(path, "UTF-8")
        val url = "http://$peerAddress/api/read?path=$encoded&offset=$offset&len=$bounded"
        var token = getSessionToken(peerAddress)
        var request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .addHeader("Range", "bytes=$offset-${offset + bounded - 1}")
            .build()
        var response = client.newCall(request).execute()
        if (response.code == 401) {
            response.close()
            invalidateSession(peerAddress)
            token = getSessionToken(peerAddress)
            request = Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer $token")
                .addHeader("Range", "bytes=$offset-${offset + bounded - 1}")
                .build()
            response = client.newCall(request).execute()
        }
        response.use { resp ->
            if (!resp.isSuccessful) throw Exception("Pool read failed: HTTP ${resp.code}")
            val bytes = resp.body?.byteStream()?.readBytes() ?: throw Exception("Empty Pool read")
            if (bytes.size > bounded) throw Exception("Pool read exceeded bound")
            bytes
        }
    }

    suspend fun downloadFile(
        peerAddress: String,
        remotePath: String,
        destinationFile: File,
        offset: Long = 0,
        expectedSha256: String? = null,
        expectedSize: Long? = null,
        onProgress: (bytesDownloaded: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        destinationFile.parentFile?.mkdirs()
        val partFile = File(destinationFile.parentFile, ".${destinationFile.name}.nas-part")

        var initialOffset = if (offset > 0) offset else if (partFile.exists()) partFile.length() else 0L
        // A part longer than the expected file cannot be resumed: start over.
        if (expectedSize != null && initialOffset > expectedSize) initialOffset = 0L
        val encoded = java.net.URLEncoder.encode(remotePath, "UTF-8")
        val url = "http://$peerAddress/api/read?path=$encoded&offset=$initialOffset"
        var token = getSessionToken(peerAddress)

        var request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .addHeader("Range", "bytes=$initialOffset-")
            .build()
        var response = client.newCall(request).execute()

        if (response.code == 401) {
            response.close()
            invalidateSession(peerAddress)
            token = getSessionToken(peerAddress)
            request = Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer $token")
                .addHeader("Range", "bytes=$initialOffset-")
                .build()
            response = client.newCall(request).execute()
        }

        response.use { resp ->
            if (!resp.isSuccessful && resp.code != 206) {
                throw Exception("Failed to download: HTTP ${resp.code}")
            }

            val responseBody = resp.body ?: throw Exception("Missing body")
            val contentLength = responseBody.contentLength()
            val totalBytes = if (contentLength > 0) initialOffset + contentLength else -1L

            val isPartial = resp.code == 206
            RandomAccessFile(partFile, "rw").use { raf ->
                if (isPartial && initialOffset > 0) {
                    raf.seek(initialOffset)
                } else {
                    raf.setLength(0)
                    raf.seek(0)
                }

                val buffer = ByteArray(64 * 1024) // 64KB chunk
                val inputStream = responseBody.byteStream()
                var bytesRead: Int
                var downloaded = if (isPartial) initialOffset else 0L

                while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                    raf.write(buffer, 0, bytesRead)
                    downloaded += bytesRead
                    onProgress(downloaded, totalBytes)
                }
            }

            // Never present unverified or truncated content as a complete file.
            if (expectedSize != null && partFile.length() != expectedSize) {
                throw java.io.IOException(
                    "Incomplete download: ${partFile.length()} of $expectedSize bytes"
                )
            }
            if (!expectedSha256.isNullOrBlank()) {
                val digest = MessageDigest.getInstance("SHA-256")
                partFile.inputStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    var n: Int
                    while (input.read(buf).also { n = it } != -1) {
                        digest.update(buf, 0, n)
                    }
                }
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actual.equals(expectedSha256, ignoreCase = true)) {
                    // Corrupt content cannot be resumed: keep nothing misleading.
                    partFile.delete()
                    throw java.io.IOException("Checksum mismatch: expected $expectedSha256, got $actual")
                }
            }

            // Atomic rename to final destination
            if (destinationFile.exists()) {
                destinationFile.delete()
            }
            if (!partFile.renameTo(destinationFile)) {
                throw java.io.IOException("Failed to finalize downloaded file")
            }
        }
    }

    suspend fun uploadFile(
        peerAddress: String,
        localFile: File,
        remotePath: String,
        offset: Long = 0,
        onProgress: (bytesUploaded: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        val totalBytes = localFile.length()
        val chunkSize = 64 * 1024 // 64KB chunks
        var currentOffset = offset
        var token = getSessionToken(peerAddress)

        val sha256 = com.nas.app.transfer.TransferManager.calculateSha256(localFile)
        val transferId = "tx-${java.util.UUID.randomUUID()}"
        val encoded = java.net.URLEncoder.encode(remotePath, "UTF-8")

        // Handle zero-byte files
        if (totalBytes == 0L) {
            val url = "http://$peerAddress/api/write?path=$encoded&offset=0&transfer_id=$transferId&total_size=0&sha256=$sha256"
            val body = ByteArray(0).toRequestBody("application/octet-stream".toMediaType())
            var request = Request.Builder().url(url).addHeader("Authorization", "Bearer $token").post(body).build()
            var response = client.newCall(request).execute()

            if (response.code == 401) {
                response.close()
                invalidateSession(peerAddress)
                token = getSessionToken(peerAddress)
                request = Request.Builder().url(url).addHeader("Authorization", "Bearer $token").post(body).build()
                response = client.newCall(request).execute()
            }

            response.use { resp ->
                if (!resp.isSuccessful) {
                    throw Exception("Failed to upload zero-byte file: HTTP ${resp.code}")
                }
            }
            onProgress(0, 0)
            return@withContext
        }

        RandomAccessFile(localFile, "r").use { raf ->
            val buffer = ByteArray(chunkSize)
            raf.seek(currentOffset)

            while (currentOffset < totalBytes) {
                val toRead = minOf(chunkSize.toLong(), totalBytes - currentOffset).toInt()
                val read = raf.read(buffer, 0, toRead)
                if (read <= 0) break

                val chunk = buffer.copyOf(read)
                val url = "http://$peerAddress/api/write?path=$encoded&offset=$currentOffset&transfer_id=$transferId&total_size=$totalBytes&sha256=$sha256"
                val body = chunk.toRequestBody("application/octet-stream".toMediaType())

                var request = Request.Builder()
                    .url(url)
                    .addHeader("Authorization", "Bearer $token")
                    .post(body)
                    .build()
                var response = client.newCall(request).execute()

                if (response.code == 401) {
                    response.close()
                    invalidateSession(peerAddress)
                    token = getSessionToken(peerAddress)
                    request = Request.Builder()
                        .url(url)
                        .addHeader("Authorization", "Bearer $token")
                        .post(body)
                        .build()
                    response = client.newCall(request).execute()
                }

                response.use { resp ->
                    if (!resp.isSuccessful) {
                        throw Exception("Failed to upload chunk at offset $currentOffset: HTTP ${resp.code}")
                    }
                }

                currentOffset += read
                onProgress(currentOffset, totalBytes)
            }
        }
    }

    suspend fun getSyncManifest(peerAddress: String, path: String = "/"): List<SyncManifestEntry> = withContext(Dispatchers.IO) {
        val encoded = java.net.URLEncoder.encode(path, "UTF-8")
        val url = "http://$peerAddress/api/sync_manifest?path=$encoded"
        var token = getSessionToken(peerAddress)

        var request = Request.Builder().url(url).addHeader("Authorization", "Bearer $token").build()
        var response = client.newCall(request).execute()

        if (response.code == 401) {
            response.close()
            invalidateSession(peerAddress)
            token = getSessionToken(peerAddress)
            request = Request.Builder().url(url).addHeader("Authorization", "Bearer $token").build()
            response = client.newCall(request).execute()
        }

        response.use { resp ->
            if (!resp.isSuccessful) throw Exception("Failed to get sync manifest: HTTP ${resp.code}")
            val bodyString = resp.body?.string() ?: throw Exception("Empty response")
            val manifestResp = json.decodeFromString<SyncManifestApiResult>(bodyString)
            // An error response must never be mistaken for an empty manifest:
            // the sync engine treats absence as a remote deletion.
            if (!manifestResp.ok) throw Exception("Sync manifest request was rejected")
            manifestResp.entries
        }
    }

    fun getStreamUrl(peerAddress: String, path: String): String {
        return "http://$peerAddress/api/read?path=${java.net.URLEncoder.encode(path, "UTF-8")}"
    }

    fun getThumbnailUrl(peerAddress: String, path: String): String {
        return "http://$peerAddress/api/thumb?path=${java.net.URLEncoder.encode(path, "UTF-8")}"
    }
}

@kotlinx.serialization.Serializable
data class SyncManifestApiResult(
    val ok: Boolean = true,
    val entries: List<SyncManifestEntry> = emptyList()
)
