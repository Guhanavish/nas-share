package com.nas.app.server

import com.nas.app.NasApplication
import com.nas.app.data.SharedFolderEntity
import com.nas.app.data.TrustedDeviceEntity
import com.nas.app.pairing.DeviceIdentity
import com.nas.app.pairing.PairingManager
import com.nas.app.pool.PoolHost
import com.nas.app.pool.PoolMembership
import com.nas.app.pool.PoolResult
import com.nas.app.security.PathSecurity
import com.nas.app.thumbnail.ThumbnailManager
import com.nas.app.transfer.TransferException
import com.nas.app.transfer.TransferManager
import com.nas.app.transfer.WriteChunkResult
import com.nas.protocol.PairingTranscript
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

@Serializable
data class DeviceInfoResponse(
    val ok: Boolean = true,
    val device_id: String,
    val device_name: String,
    val version: String = "0.1.0"
)

@Serializable
data class DriveCredentialsResponse(
    val ok: Boolean = true,
    val username: String,
    val password: String,
    val url: String,
    val device_name: String
)

@Serializable
data class PoolNodeDto(
    val device_id: String,
    val display_name: String,
    val status: String,
)

@Serializable
data class PoolNodesResponse(
    val ok: Boolean = true,
    val nodes: List<PoolNodeDto>,
)

@Serializable
data class PoolEntryDto(
    val name: String,
    val entry_type: String,
    val size: Long,
    val mtime: Long,
    val source_device_id: String,
    val source_path: String,
    val transport: String,
)

@Serializable
data class PoolListResponse(
    val ok: Boolean = true,
    val entries: List<PoolEntryDto> = emptyList(),
    val error_code: String? = null,
    val error_message: String? = null,
)

@Serializable
data class PoolStatResponse(
    val ok: Boolean = true,
    val entry_type: String = "file",
    val size: Long = 0L,
    val mtime: Long = 0L,
    val source_device_id: String = "",
    val source_path: String = "",
    val error_code: String? = null,
    val error_message: String? = null,
)

@Serializable
data class FileEntryResponse(
    val name: String,
    val entry_type: String, // "file" or "dir"
    val size: Long,
    val mtime: Long,
    val hash: String? = null
)

@Serializable
data class SyncManifestItem(
    val path: String,
    val size: Long,
    val mtime: Long,
    val sha256: String
)

@Serializable
data class ListResponse(val ok: Boolean = true, val entries: List<FileEntryResponse>)

@Serializable
data class StatResponse(val ok: Boolean = true, val meta: FileEntryResponse)

@Serializable
data class WriteAckResponse(val type: String = "write_ack", val ok: Boolean = true, val bytes_written: Long = 0L)

@Serializable
data class SyncManifestResponse(val ok: Boolean = true, val entries: List<SyncManifestItem>)

@Serializable
data class ErrorJson(val ok: Boolean = false, val code: String, val message: String? = null)

@Serializable
data class ChallengeRequest(
    val device_id: String
)

@Serializable
data class ChallengeResponse(
    val ok: Boolean = true,
    val challenge: String,
    val server_id: String,
    val expires_at: Long
)

@Serializable
data class VerifyRequest(
    val device_id: String,
    val timestamp: Long,
    val signature: String
)

@Serializable
data class VerifyResponse(
    val ok: Boolean = true,
    val session_token: String,
    val expires_at: Long
)

@Serializable
data class LanPairTranscript(
    val version: Int = 1,
    val pairing_code: String,
    val initiator_device_id: String,
    val joiner_device_id: String,
    val initiator_pubkey: String,
    val joiner_pubkey: String,
    val initiator_role: String,
    val joiner_role: String,
    val initiator_nonce: String,
    val joiner_nonce: String,
    val created_at: Long,
    val expires_at: Long
)

@Serializable
data class LanPairRequest(
    val transcript: LanPairTranscript,
    val signature: String,
    val device_name: String? = null
)

@Serializable
data class LanPairResponse(
    val ok: Boolean = true,
    val device_id: String,
    val device_name: String,
    val pubkey: String,
    val signature: String
)

data class ActiveChallenge(val nonce: String, val expiresAt: Long)
data class ActiveSession(val deviceId: String, val expiresAt: Long)
data class ActivePairingSession(val code: String, val expiresAt: Long)

class SessionManager {
    private val challenges = ConcurrentHashMap<String, ActiveChallenge>()
    private val sessions = ConcurrentHashMap<String, ActiveSession>()
    private val activePairing = AtomicReference<ActivePairingSession?>(null)

    fun setActivePairing(code: String, ttlMs: Long = 300_000): String {
        val norm = PairingManager.normalizePairingCode(code)
        activePairing.set(ActivePairingSession(norm, System.currentTimeMillis() + ttlMs))
        return norm
    }

    fun clearActivePairing() {
        activePairing.set(null)
    }

    fun getActivePairing(): String? {
        val s = activePairing.get() ?: return null
        if (System.currentTimeMillis() > s.expiresAt) {
            activePairing.set(null)
            return null
        }
        return s.code
    }

    suspend fun createChallenge(deviceId: String): Pair<String, Long> {
        val cleanId = deviceId.trim()
        if (cleanId.isEmpty()) throw IllegalArgumentException("Missing device_id")

        val now = System.currentTimeMillis()
        val dao = NasApplication.instance.database.trustedDeviceDao()
        val dev = dao.getById(cleanId) ?: throw SecurityException("UNTRUSTED")
        if (dev.isRevoked) throw SecurityException("REVOKED")

        val nonce = PairingManager.generateNonce()
        val expiresAt = now + 60_000
        challenges[cleanId] = ActiveChallenge(nonce, expiresAt)
        return Pair(nonce, expiresAt)
    }

    suspend fun verifyChallenge(
        deviceId: String,
        timestamp: Long,
        signature: String,
        serverId: String
    ): Pair<String, Long> {
        val cleanId = deviceId.trim()
        val cleanSig = signature.trim()
        if (cleanId.isEmpty() || cleanSig.isEmpty()) throw IllegalArgumentException("Invalid fields")

        val now = System.currentTimeMillis()
        if (kotlin.math.abs(now - timestamp) > 60_000) {
            throw SecurityException("REPLAY_DETECTED")
        }

        val challenge = challenges.remove(cleanId) ?: throw SecurityException("NO_CHALLENGE")
        if (now > challenge.expiresAt) {
            throw SecurityException("CHALLENGE_EXPIRED")
        }

        val dao = NasApplication.instance.database.trustedDeviceDao()
        val dev = dao.getById(cleanId) ?: throw SecurityException("UNTRUSTED")
        if (dev.isRevoked) throw SecurityException("REVOKED")

        val canonical = "nasend-lan-auth-v1:$serverId:$cleanId:${challenge.nonce}:$timestamp"
        if (!DeviceIdentity.verifySignature(dev.pubkey, canonical.toByteArray(Charsets.UTF_8), cleanSig)) {
            throw SecurityException("UNAUTHORIZED")
        }

        val token = PairingManager.generateNonce()
        val expiresAt = now + 3_600_000
        sessions[token] = ActiveSession(cleanId, expiresAt)
        dao.updateLastSeen(cleanId, now)
        return Pair(token, expiresAt)
    }

    suspend fun validateSession(token: String): String {
        val cleanToken = token.trim()
        if (cleanToken.isEmpty()) throw SecurityException("UNAUTHORIZED")

        val now = System.currentTimeMillis()
        val session = sessions[cleanToken] ?: throw SecurityException("UNAUTHORIZED")
        if (now > session.expiresAt) {
            sessions.remove(cleanToken)
            throw SecurityException("SESSION_EXPIRED")
        }

        val dao = NasApplication.instance.database.trustedDeviceDao()
        val dev = dao.getById(session.deviceId) ?: throw SecurityException("UNTRUSTED")
        if (dev.isRevoked) {
            revokeDeviceSessions(session.deviceId)
            throw SecurityException("REVOKED")
        }

        dao.updateLastSeen(session.deviceId, now)
        return session.deviceId
    }

    fun revokeDeviceSessions(deviceId: String) {
        val cleanId = deviceId.trim()
        sessions.entries.removeIf { it.value.deviceId == cleanId }
        challenges.remove(cleanId)
    }
}

class EmbeddedServer(private val port: Int = 8743) {

    val sessionManager = SessionManager()
    val transferManager = TransferManager()
    private val webDavHandler = WebDavHandler()
    val thumbnailManager by lazy { ThumbnailManager(File(NasApplication.instance.cacheDir, "thumbnails")) }
    private var server: ApplicationEngine? = null

    fun start() {
        server = embeddedServer(Netty, port = port, host = "0.0.0.0") {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
            }
            install(CORS) {
                allowHost("localhost:1420")
                allowHost("tauri.localhost")
                allowHeader(HttpHeaders.ContentType)
                allowHeader(HttpHeaders.Authorization)
                allowHeader(HttpHeaders.Range)
                allowHeader(HttpHeaders.AcceptRanges)
                allowHeader("Nasend-Session")
                allowMethod(HttpMethod.Get)
                allowMethod(HttpMethod.Post)
                allowMethod(HttpMethod.Options)
            }
            install(StatusPages) {
                exception<Throwable> { call, cause ->
                    call.respond(
                        HttpStatusCode.InternalServerError,
                        ErrorJson(code = "BUSY", message = "Internal server error")
                    )
                }
            }
            configureRouting()
        }.start(wait = false)
    }

    fun stop() {
        server?.stop(1000, 2000)
        server = null
    }

    val isRunning: Boolean get() = server != null

    private val ignoredDirs = setOf(
        ".git", "node_modules", "build", "target", ".gradle", ".idea", ".vscode",
        "dist", "__pycache__", ".cache", ".thumbnails", ".Trash", "\$RECYCLE.BIN", ".vercel"
    )
    private val ignoredFiles = setOf(".DS_Store", "Thumbs.db", "desktop.ini")
    private val MAX_MANIFEST_ENTRIES = 20_000
    private val MAX_WRITE_BODY = 16L * 1024 * 1024

    private fun isIgnoredDir(name: String): Boolean = ignoredDirs.contains(name.lowercase())
    private fun isIgnoredFile(name: String): Boolean =
        ignoredFiles.contains(name.lowercase()) ||
            name.endsWith(".tmp", true) ||
            name.endsWith(".part", true) ||
            name.endsWith(".part-upload", true) ||
            Regex("\\.(bak|part-sync)-[0-9a-fA-F-]{8,}$").containsMatchIn(name)

    private suspend fun ApplicationCall.authenticateDevice(): String? {
        val authHeader = request.header(HttpHeaders.Authorization) ?: request.header("Nasend-Session")
        val token = when {
            authHeader != null && authHeader.startsWith("Bearer ") -> authHeader.substring(7).trim()
            authHeader != null -> authHeader.trim()
            else -> null
        }

        if (token.isNullOrBlank()) {
            respond(
                HttpStatusCode.Unauthorized,
                ErrorJson(code = "UNAUTHORIZED", message = "Missing authentication credentials")
            )
            return null
        }

        return try {
            sessionManager.validateSession(token)
        } catch (e: SecurityException) {
            val (status, code) = when (e.message) {
                "REVOKED" -> Pair(HttpStatusCode.Forbidden, "REVOKED")
                "SESSION_EXPIRED" -> Pair(HttpStatusCode.Unauthorized, "SESSION_EXPIRED")
                else -> Pair(HttpStatusCode.Unauthorized, "UNAUTHORIZED")
            }
            respond(status, ErrorJson(code = code, message = e.message ?: "Authentication failed"))
            null
        } catch (_: Exception) {
            respond(HttpStatusCode.InternalServerError, ErrorJson(code = "BUSY", message = "Database error"))
            null
        }
    }

    /**
     * Pool requests are proxied with the host's credentials, so the caller
     * must be an active Pool member, not merely a paired device.
     */
    private suspend fun ApplicationCall.authenticatePoolCaller(): String? {
        val callerId = authenticateDevice() ?: return null
        val members = PoolMembership.activeNodes(
            PoolHost.membershipStore(NasApplication.instance),
            PoolHost.trustedSnapshot()
        )
        if (members.none { it.deviceId == callerId }) {
            respond(
                HttpStatusCode.Forbidden,
                ErrorJson(code = "FORBIDDEN", message = "Device is not a Pool member")
            )
            return null
        }
        return callerId
    }

    private fun Application.configureRouting() {
        routing {
            // Discovery Info (Non-sensitive)
            get("/api/info") {
                val identity = DeviceIdentity.getOrCreate(NasApplication.instance)
                call.respond(DeviceInfoResponse(
                    ok = true,
                    device_id = identity.deviceId,
                    device_name = identity.deviceName,
                    version = "0.1.0"
                ))
            }

            // LAN Session Authentication: Challenge
            post("/api/auth/challenge") {
                val req = try {
                    call.receive<ChallengeRequest>()
                } catch (_: Exception) {
                    call.respond(HttpStatusCode.BadRequest, ErrorJson(code = "BAD_REQUEST", message = "Invalid JSON"))
                    return@post
                }

                try {
                    val (nonce, expiresAt) = sessionManager.createChallenge(req.device_id)
                    val identity = DeviceIdentity.getOrCreate(NasApplication.instance)
                    call.respond(ChallengeResponse(
                        ok = true,
                        challenge = nonce,
                        server_id = identity.deviceId,
                        expires_at = expiresAt
                    ))
                } catch (e: SecurityException) {
                    val status = if (e.message == "REVOKED") HttpStatusCode.Forbidden else HttpStatusCode.Unauthorized
                    call.respond(status, ErrorJson(code = e.message ?: "UNAUTHORIZED", message = e.message))
                } catch (e: IllegalArgumentException) {
                    call.respond(HttpStatusCode.BadRequest, ErrorJson(code = "BAD_REQUEST", message = e.message))
                }
            }

            // LAN Session Authentication: Verify
            post("/api/auth/verify") {
                val req = try {
                    call.receive<VerifyRequest>()
                } catch (_: Exception) {
                    call.respond(HttpStatusCode.BadRequest, ErrorJson(code = "BAD_REQUEST", message = "Invalid JSON"))
                    return@post
                }

                try {
                    val identity = DeviceIdentity.getOrCreate(NasApplication.instance)
                    val (token, expiresAt) = sessionManager.verifyChallenge(
                        deviceId = req.device_id,
                        timestamp = req.timestamp,
                        signature = req.signature,
                        serverId = identity.deviceId
                    )
                    call.respond(VerifyResponse(
                        ok = true,
                        session_token = token,
                        expires_at = expiresAt
                    ))
                } catch (e: SecurityException) {
                    val status = if (e.message == "REVOKED") HttpStatusCode.Forbidden else HttpStatusCode.Unauthorized
                    call.respond(status, ErrorJson(code = e.message ?: "UNAUTHORIZED", message = e.message))
                } catch (e: IllegalArgumentException) {
                    call.respond(HttpStatusCode.BadRequest, ErrorJson(code = "BAD_REQUEST", message = e.message))
                }
            }

            // Drive credentials: only a paired, authenticated device may read these.
            get("/api/drive/credentials") {
                if (call.authenticateDevice() == null) return@get
                val context = NasApplication.instance
                val credentials = DriveCredentials(context)
                call.respond(
                    DriveCredentialsResponse(
                        username = credentials.username(),
                        password = credentials.password(),
                        url = LocalIp.webDavUrl(context),
                        device_name = DeviceIdentity.getOrCreate(context).deviceName
                    )
                )
            }

            // Pool host: authenticated virtual namespace over all trusted nodes.
            get("/api/pool/nodes") {
                if (call.authenticatePoolCaller() == null) return@get
                val context = NasApplication.instance
                val nodes = PoolMembership.activeNodes(
                    PoolHost.membershipStore(context),
                    PoolHost.trustedSnapshot()
                ).map { node ->
                    PoolNodeDto(node.deviceId, node.displayName, node.status)
                }
                call.respond(PoolNodesResponse(nodes = nodes))
            }

            get("/api/pool/list") {
                if (call.authenticatePoolCaller() == null) return@get
                val path = call.request.queryParameters["path"] ?: ""
                when (val result = PoolHost.router(NasApplication.instance).list(path)) {
                    is PoolResult.Success -> call.respond(
                        PoolListResponse(
                            entries = result.value.map { entry ->
                                PoolEntryDto(
                                    name = entry.name,
                                    entry_type = entry.entryType,
                                    size = entry.size,
                                    mtime = entry.mtime,
                                    source_device_id = entry.sourceDeviceId,
                                    source_path = entry.sourcePath,
                                    transport = entry.transport,
                                )
                            }
                        )
                    )
                    is PoolResult.Failure -> call.respond(
                        HttpStatusCode.BadRequest,
                        PoolListResponse(ok = false, error_code = result.code, error_message = result.message)
                    )
                }
            }

            get("/api/pool/stat") {
                if (call.authenticatePoolCaller() == null) return@get
                val path = call.request.queryParameters["path"] ?: ""
                when (val result = PoolHost.router(NasApplication.instance).stat(path)) {
                    is PoolResult.Success -> call.respond(
                        PoolStatResponse(
                            entry_type = result.value.entryType,
                            size = result.value.size,
                            mtime = result.value.mtime,
                            source_device_id = result.value.sourceDeviceId,
                            source_path = result.value.sourcePath,
                        )
                    )
                    is PoolResult.Failure -> call.respond(
                        HttpStatusCode.BadRequest,
                        PoolStatResponse(ok = false, error_code = result.code, error_message = result.message)
                    )
                }
            }

            get("/api/pool/read") {
                if (call.authenticatePoolCaller() == null) return@get
                val path = call.request.queryParameters["path"] ?: ""
                val offset = call.request.queryParameters["offset"]?.toLongOrNull() ?: 0L
                val len = (call.request.queryParameters["len"]?.toIntOrNull() ?: 64 * 1024)
                    .coerceIn(1, 64 * 1024)
                when (val result = PoolHost.router(NasApplication.instance).read(path, offset, len)) {
                    is PoolResult.Success -> {
                        call.response.header(HttpHeaders.AcceptRanges, "bytes")
                        call.response.header(
                            HttpHeaders.ContentRange,
                            "bytes $offset-${offset + result.value.size - 1}/*"
                        )
                        call.respondBytes(result.value, ContentType.Application.OctetStream)
                    }
                    is PoolResult.Failure -> call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorJson(code = result.code, message = result.message)
                    )
                }
            }

            // WebDAV: makes this device openable as a network drive in File Explorer.
            route("/dav") {
                handle {
                    webDavHandler.handle(call, "")
                }
                route("/{path...}") {
                    handle {
                        val path = call.parameters.getAll("path")?.joinToString("/") ?: ""
                        webDavHandler.handle(call, path)
                    }
                }
            }

            // Restricted LAN Pairing
            post("/api/pair") {
                val req = try {
                    call.receive<LanPairRequest>()
                } catch (_: Exception) {
                    call.respond(HttpStatusCode.BadRequest, ErrorJson(code = "BAD_REQUEST", message = "Invalid JSON"))
                    return@post
                }

                val activeCode = sessionManager.getActivePairing()
                if (activeCode == null) {
                    call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorJson(code = "NO_ACTIVE_PAIRING", message = "No active local pairing session")
                    )
                    return@post
                }

                val transcript = req.transcript
                val normCode = try {
                    PairingManager.normalizePairingCode(transcript.pairing_code)
                } catch (_: Exception) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorJson(code = "BAD_CODE", message = "Malformed pairing code")
                    )
                    return@post
                }

                if (normCode != activeCode) {
                    call.respond(
                        HttpStatusCode.Forbidden,
                        ErrorJson(code = "CODE_MISMATCH", message = "Pairing code mismatch")
                    )
                    return@post
                }

                val now = System.currentTimeMillis()
                if (now > transcript.expires_at || (now - transcript.created_at) > 300_000) {
                    call.respond(
                        HttpStatusCode.Unauthorized,
                        ErrorJson(code = "EXPIRED", message = "Pairing transcript expired")
                    )
                    return@post
                }

                try {
                    DeviceIdentity.validatePublicKey(transcript.initiator_pubkey)
                    DeviceIdentity.validatePublicKey(transcript.joiner_pubkey)
                } catch (_: Exception) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorJson(code = "INVALID_KEY", message = "Invalid public key in transcript")
                    )
                    return@post
                }

                val protoTranscript = PairingTranscript(
                    version = transcript.version,
                    pairingCode = normCode,
                    initiatorDeviceId = transcript.initiator_device_id,
                    joinerDeviceId = transcript.joiner_device_id,
                    initiatorPubkey = transcript.initiator_pubkey,
                    joinerPubkey = transcript.joiner_pubkey,
                    initiatorRole = transcript.initiator_role,
                    joinerRole = transcript.joiner_role,
                    initiatorNonce = transcript.initiator_nonce,
                    joinerNonce = transcript.joiner_nonce,
                    createdAt = transcript.created_at,
                    expiresAt = transcript.expires_at
                )

                val transcriptBytes = protoTranscript.canonicalBytes()
                if (!DeviceIdentity.verifySignature(transcript.joiner_pubkey, transcriptBytes, req.signature)) {
                    call.respond(
                        HttpStatusCode.Unauthorized,
                        ErrorJson(code = "SIGNATURE_FAILED", message = "Transcript signature verification failed")
                    )
                    return@post
                }

                val dao = NasApplication.instance.database.trustedDeviceDao()
                dao.insert(
                    TrustedDeviceEntity(
                        deviceId = transcript.joiner_device_id,
                        deviceName = req.device_name?.take(64) ?: "Peer Device",
                        pubkey = transcript.joiner_pubkey,
                        pinnedAt = now,
                        lastSeen = now,
                        isRevoked = false
                    )
                )

                // Single use: clear active pairing
                sessionManager.clearActivePairing()

                val identity = DeviceIdentity.getOrCreate(NasApplication.instance)
                val mySig = DeviceIdentity.sign(NasApplication.instance, transcriptBytes)
                call.respond(
                    LanPairResponse(
                        ok = true,
                        device_id = identity.deviceId,
                        device_name = identity.deviceName,
                        pubkey = identity.pubkeyHex,
                        signature = mySig
                    )
                )
            }

            // Authenticated: /api/list
            get("/api/list") {
                call.authenticateDevice() ?: return@get

                val path = call.request.queryParameters["path"] ?: "/"
                val sharedFolders = NasApplication.instance.database.sharedFolderDao().getEnabled()

                val cleaned = path.trimStart('/').replace('\\', '/')
                if (cleaned.isEmpty() || path == "/") {
                    val entries = sharedFolders.map { folder ->
                        val folderFile = File(folder.path)
                        FileEntryResponse(
                            name = folder.label,
                            entry_type = "dir",
                            size = 0,
                            mtime = if (folderFile.exists()) folderFile.lastModified() else System.currentTimeMillis()
                        )
                    }
                    call.respond(ListResponse(ok = true, entries = entries))
                    return@get
                }

                val resolved = resolveSafePath(path) ?: run {
                    call.respond(HttpStatusCode.Forbidden, ErrorJson(code = "DENIED", message = "Access denied"))
                    return@get
                }

                if (!resolved.exists() || !resolved.isDirectory) {
                    call.respond(HttpStatusCode.NotFound, ErrorJson(code = "NOT_FOUND", message = "Directory not found"))
                    return@get
                }

                val entries = withContext(Dispatchers.IO) {
                    resolved.listFiles()?.filterNot { isIgnoredFile(it.name) }?.map { file ->
                        FileEntryResponse(
                            name = file.name,
                            entry_type = if (file.isDirectory) "dir" else "file",
                            size = if (file.isFile) file.length() else 0,
                            mtime = file.lastModified()
                        )
                    }?.sortedWith(compareBy<FileEntryResponse> { it.entry_type == "file" }.thenBy { it.name })
                        ?: emptyList()
                }

                call.respond(ListResponse(ok = true, entries = entries))
            }

            // Authenticated: /api/stat
            get("/api/stat") {
                call.authenticateDevice() ?: return@get

                val path = call.request.queryParameters["path"] ?: run {
                    call.respond(HttpStatusCode.BadRequest, ErrorJson(code = "BAD_REQUEST", message = "Missing path"))
                    return@get
                }
                val resolved = resolveSafePath(path) ?: run {
                    call.respond(HttpStatusCode.Forbidden, ErrorJson(code = "DENIED", message = "Access denied"))
                    return@get
                }

                if (!resolved.exists()) {
                    call.respond(HttpStatusCode.NotFound, ErrorJson(code = "NOT_FOUND", message = "Not found"))
                    return@get
                }

                call.respond(StatResponse(
                    ok = true,
                    meta = FileEntryResponse(
                        name = resolved.name,
                        entry_type = if (resolved.isDirectory) "dir" else "file",
                        size = if (resolved.isFile) resolved.length() else 0,
                        mtime = resolved.lastModified()
                    )
                ))
            }

            // Authenticated: /api/read
            get("/api/read") {
                call.authenticateDevice() ?: return@get

                val path = call.request.queryParameters["path"] ?: run {
                    call.respond(HttpStatusCode.BadRequest, ErrorJson(code = "BAD_REQUEST", message = "Missing path"))
                    return@get
                }
                var offset = call.request.queryParameters["offset"]?.toLongOrNull() ?: 0L
                var len = call.request.queryParameters["len"]?.toLongOrNull() ?: -1L
                var isRange = false

                val resolved = resolveSafePath(path) ?: run {
                    call.respond(HttpStatusCode.Forbidden, ErrorJson(code = "DENIED", message = "Access denied"))
                    return@get
                }

                if (!resolved.exists() || !resolved.isFile) {
                    call.respond(HttpStatusCode.NotFound, ErrorJson(code = "NOT_FOUND", message = "File not found"))
                    return@get
                }

                val fileSize = resolved.length()

                val rangeHeader = call.request.header(HttpHeaders.Range)
                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    isRange = true
                    val stripped = rangeHeader.removePrefix("bytes=")
                    val parts = stripped.split('-')
                    val start = parts[0].toLongOrNull()
                    if (start != null) {
                        offset = start
                        if (parts.size > 1 && parts[1].isNotEmpty()) {
                            val end = parts[1].toLongOrNull()
                            if (end != null) {
                                if (end < start) {
                                    call.response.header(HttpHeaders.ContentRange, "bytes */$fileSize")
                                    call.respond(HttpStatusCode.RequestedRangeNotSatisfiable)
                                    return@get
                                }
                                len = end - start + 1
                            }
                        }
                    }
                }

                // Range validation
                if ((fileSize == 0L && offset > 0L) || (fileSize > 0L && offset >= fileSize)) {
                    call.response.header(HttpHeaders.ContentRange, "bytes */$fileSize")
                    call.respond(HttpStatusCode.RequestedRangeNotSatisfiable)
                    return@get
                }

                val actualLen = if (len < 0) fileSize - offset else minOf(len, fileSize - offset)
                if (actualLen < 0) {
                    call.response.header(HttpHeaders.ContentRange, "bytes */$fileSize")
                    call.respond(HttpStatusCode.RequestedRangeNotSatisfiable)
                    return@get
                }

                call.response.header(HttpHeaders.ContentLength, actualLen.toString())
                call.response.header(HttpHeaders.AcceptRanges, "bytes")
                if (fileSize > 0L && actualLen > 0L) {
                    val end = offset + actualLen - 1
                    call.response.header(HttpHeaders.ContentRange, "bytes $offset-$end/$fileSize")
                } else {
                    call.response.header(HttpHeaders.ContentRange, "bytes 0-0/0")
                }

                val mimeType = when (resolved.extension.lowercase()) {
                    "jpg", "jpeg" -> ContentType.Image.JPEG
                    "png" -> ContentType.Image.PNG
                    "mp4" -> ContentType.Video.MP4
                    "mp3" -> ContentType.Audio.MPEG
                    "pdf" -> ContentType.Application.Pdf
                    "txt" -> ContentType.Text.Plain
                    "json" -> ContentType.Application.Json
                    else -> ContentType.Application.OctetStream
                }

                val status = if (isRange || offset > 0L || actualLen < fileSize) HttpStatusCode.PartialContent else HttpStatusCode.OK

                call.respondOutputStream(mimeType, status) {
                    withContext(Dispatchers.IO) {
                        RandomAccessFile(resolved, "r").use { raf ->
                            if (fileSize > 0L) {
                                raf.seek(offset)
                            }
                            val buffer = ByteArray(65536) // 64KB chunks
                            var remaining = actualLen
                            while (remaining > 0) {
                                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                                val read = raf.read(buffer, 0, toRead)
                                if (read <= 0) break
                                write(buffer, 0, read)
                                remaining -= read
                            }
                        }
                    }
                }
            }

            // Authenticated: /api/write
            post("/api/write") {
                val callerId = call.authenticateDevice() ?: return@post

                val path = call.request.queryParameters["path"] ?: run {
                    call.respond(HttpStatusCode.BadRequest, ErrorJson(code = "BAD_REQUEST", message = "Missing path"))
                    return@post
                }
                val offset = call.request.queryParameters["offset"]?.toLongOrNull() ?: 0L
                val transferId = call.request.queryParameters["transfer_id"] ?: "tx-${java.util.UUID.randomUUID()}"
                val sha256 = call.request.queryParameters["sha256"]

                val resolved = resolveSafePath(path, requireWrite = true) ?: run {
                    call.respond(HttpStatusCode.Forbidden, ErrorJson(code = "DENIED", message = "Write not permitted"))
                    return@post
                }

                if (resolved.isDirectory) {
                    call.respond(HttpStatusCode.BadRequest, ErrorJson(code = "INVALID_TARGET", message = "Destination is a directory"))
                    return@post
                }

                val declared = call.request.contentLength()
                if (declared != null && declared > MAX_WRITE_BODY) {
                    call.respond(HttpStatusCode.PayloadTooLarge, ErrorJson(code = "TOO_LARGE", message = "Write body too large"))
                    return@post
                }
                val bytes = withContext(Dispatchers.IO) { call.receive<ByteArray>() }
                if (bytes.size > MAX_WRITE_BODY) {
                    call.respond(HttpStatusCode.PayloadTooLarge, ErrorJson(code = "TOO_LARGE", message = "Write body too large"))
                    return@post
                }
                val totalSize = call.request.queryParameters["total_size"]?.toLongOrNull() ?: (offset + bytes.size)

                try {
                    transferManager.initOrResume(transferId, resolved, callerId, totalSize, sha256)
                } catch (_: TransferException.DestinationLocked) {
                    call.respond(HttpStatusCode.Conflict, ErrorJson(code = "CONFLICT", message = "Destination locked by concurrent transfer"))
                    return@post
                } catch (_: TransferException.DeviceMismatch) {
                    call.respond(HttpStatusCode.Forbidden, ErrorJson(code = "FORBIDDEN", message = "Transfer owned by another device"))
                    return@post
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.BadRequest, ErrorJson(code = "BAD_REQUEST", message = e.message ?: "Transfer init error"))
                    return@post
                }

                if (totalSize == 0L) {
                    try {
                        transferManager.completeZeroByte(transferId, callerId)
                        call.respond(WriteAckResponse(bytes_written = 0))
                        return@post
                    } catch (e: TransferException.ChecksumMismatch) {
                        call.respond(HttpStatusCode.UnprocessableEntity, ErrorJson(code = "CHECKSUM_MISMATCH", message = e.message ?: "Checksum mismatch"))
                        return@post
                    } catch (e: Exception) {
                        call.respond(HttpStatusCode.InternalServerError, ErrorJson(code = "BUSY", message = e.message ?: "Write error"))
                        return@post
                    }
                }

                try {
                    val result = transferManager.writeChunk(transferId, offset, bytes, callerId)
                    val written = when (result) {
                        is WriteChunkResult.Completed -> result.bytesWritten
                        is WriteChunkResult.InProgress -> result.bytesWritten
                        is WriteChunkResult.Duplicate -> bytes.size
                    }
                    call.respond(WriteAckResponse(bytes_written = written.toLong()))
                } catch (e: TransferException.OffsetGap) {
                    call.respond(HttpStatusCode.BadRequest, ErrorJson(code = "OFFSET_GAP", message = e.message ?: "Gap detected"))
                } catch (e: TransferException.InvalidOverlap) {
                    call.respond(HttpStatusCode.BadRequest, ErrorJson(code = "INVALID_OVERLAP", message = e.message ?: "Invalid overlap"))
                } catch (e: TransferException.ChecksumMismatch) {
                    call.respond(HttpStatusCode.UnprocessableEntity, ErrorJson(code = "CHECKSUM_MISMATCH", message = e.message ?: "Checksum mismatch"))
                } catch (_: TransferException.DeviceMismatch) {
                    call.respond(HttpStatusCode.Forbidden, ErrorJson(code = "FORBIDDEN", message = "Device mismatch"))
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.InternalServerError, ErrorJson(code = "BUSY", message = e.message ?: "Write error"))
                }
            }

            // Authenticated: /api/thumb
            get("/api/thumb") {
                call.authenticateDevice() ?: return@get

                val path = call.request.queryParameters["path"] ?: run {
                    call.respond(HttpStatusCode.BadRequest, ErrorJson(code = "BAD_REQUEST", message = "Missing path"))
                    return@get
                }

                val resolved = resolveSafePath(path) ?: run {
                    call.respond(HttpStatusCode.Forbidden, ErrorJson(code = "DENIED", message = "Access denied"))
                    return@get
                }

                if (!resolved.exists() || !resolved.isFile) {
                    call.respond(HttpStatusCode.NotFound, ErrorJson(code = "NOT_FOUND", message = "Not found"))
                    return@get
                }

                val thumbBytes = withContext(Dispatchers.IO) {
                    thumbnailManager.getOrGenerateThumbnail(resolved)
                }

                if (thumbBytes == null) {
                    call.respond(HttpStatusCode.UnprocessableEntity, ErrorJson(code = "THUMBNAIL_FAILED", message = "Cannot generate thumbnail"))
                    return@get
                }

                call.response.header(HttpHeaders.CacheControl, "private, max-age=86400")
                call.respondBytes(thumbBytes, ContentType.Image.JPEG)
            }

            // Authenticated: /api/sync_manifest
            get("/api/sync_manifest") {
                call.authenticateDevice() ?: return@get

                val path = call.request.queryParameters["path"] ?: "/"
                val sharedFolders = NasApplication.instance.database.sharedFolderDao().getEnabled()

                val entries = withContext(Dispatchers.IO) {
                    val result = mutableListOf<SyncManifestItem>()
                    val cleaned = path.trimStart('/').replace('\\', '/')

                    val targetDirs = mutableListOf<Pair<String, File>>()

                    if (cleaned.isEmpty() || path == "/") {
                        for (f in sharedFolders) {
                            val dir = File(f.path)
                            if (dir.exists() && dir.isDirectory) {
                                targetDirs.add(f.label to dir)
                            }
                        }
                    } else {
                        val resolved = resolveSafePath(path)
                        if (resolved != null && resolved.exists() && resolved.isDirectory) {
                            targetDirs.add(cleaned to resolved)
                        }
                    }

                    fun scanDir(prefix: String, dir: File) {
                        if (result.size >= MAX_MANIFEST_ENTRIES) return
                        val files = dir.listFiles() ?: return
                        for (file in files) {
                            if (result.size >= MAX_MANIFEST_ENTRIES) return
                            val fileName = file.name
                            if (file.isDirectory) {
                                if (isIgnoredDir(fileName)) continue
                                val relPath = if (prefix.isEmpty()) fileName else "$prefix/$fileName"
                                scanDir(relPath, file)
                            } else if (file.isFile) {
                                if (isIgnoredFile(fileName)) continue
                                val relPath = if (prefix.isEmpty()) fileName else "$prefix/$fileName"
                                // Never omit a file: the sync engine treats
                                // absence from the manifest as a deletion.
                                val hash = calculateSha256(file)
                                result.add(
                                    SyncManifestItem(
                                        path = relPath,
                                        size = file.length(),
                                        mtime = file.lastModified(),
                                        sha256 = hash
                                    )
                                )
                            }
                        }
                    }

                    for ((pfx, dir) in targetDirs) {
                        scanDir(pfx, dir)
                    }

                    result
                }

                call.respond(SyncManifestResponse(ok = true, entries = entries))
            }
        }
    }

    private fun calculateSha256(file: File): String {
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

    // =========================================================================
    // Path Traversal & Sandbox Hardening Guard
    // =========================================================================
    private suspend fun resolveSafePath(requestedPath: String, requireWrite: Boolean = false): File? {
        val sharedFolders = NasApplication.instance.database.sharedFolderDao().getEnabled()
        return PathSecurity.resolveSafePath(sharedFolders, requestedPath, requireWrite)
    }
}
