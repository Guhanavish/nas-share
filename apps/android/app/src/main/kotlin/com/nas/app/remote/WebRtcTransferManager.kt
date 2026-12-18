package com.nas.app.remote

import android.content.Context
import android.util.Log
import com.nas.app.NasApplication
import com.nas.app.data.TrustedDeviceEntity
import com.nas.app.pairing.DeviceIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import com.nas.protocol.DataChannelAuth
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * WebRTC DataChannel transfer manager for Android.
 * Invariant: File contents, names, paths, listings, and bytes NEVER pass through Cloudflare.
 */
object WebRtcTransferManager {

    private const val TAG = "WebRtcTransferManager"
    private const val MAX_CHUNK_SIZE = 65536 // 64KB bounded frame
    private const val MAX_BUFFERED_AMOUNT = 1024 * 1024L // 1MB backpressure limit

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    private var factory: PeerConnectionFactory? = null

    private val peers = ConcurrentHashMap<String, PeerSession>()

    data class OutstandingChallenge(
        val nonce: String,
        val sessionId: String,
        val timestamp: Long
    )

    class PeerSession(
        val peerDeviceId: String,
        val peerPubkey: String,
        val pc: PeerConnection,
        @Volatile var dc: DataChannel? = null,
        val sessionId: String = UUID.randomUUID().toString(),
        val outstandingChallenge: AtomicReference<OutstandingChallenge?> = AtomicReference(null),
        val authenticated: AtomicBoolean = AtomicBoolean(false),
        val pending: ConcurrentHashMap<String, CompletableDeferred<String>> = ConcurrentHashMap()
    )

    fun initialize(context: Context) {
        if (factory != null) return
        synchronized(this) {
            if (factory != null) return
            try {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions()
                )
                factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
            } catch (e: Exception) {
                Log.w(TAG, "WebRTC PeerConnectionFactory init: ${e.message}")
            }
        }
    }

    private fun getFactory(): PeerConnectionFactory {
        val f = factory
        if (f != null) return f
        initialize(NasApplication.instance)
        return factory ?: throw IllegalStateException("PeerConnectionFactory not initialized")
    }

    fun getSessionState(peerDeviceId: String): String {
        val s = peers[peerDeviceId] ?: return "offline"
        return if (s.authenticated.get() && s.dc?.state() == DataChannel.State.OPEN) "open"
        else if (s.dc?.state() == DataChannel.State.CONNECTING) "connecting"
        else "available"
    }

    suspend fun listFiles(deviceId: String, path: String): List<RelayFileEntry> = withContext(Dispatchers.IO) {
        val session = getOrConnectPeer(deviceId)
        val dc = ensureDataChannelReady(session)

        val reqId = UUID.randomUUID().toString()
        val reqMsg = buildJsonObject {
            put("type", "fileproto_req")
            put("id", reqId)
            put("op", "list")
            put("path", path)
        }

        val deferred = CompletableDeferred<String>()
        session.pending[reqId] = deferred

        sendOverDataChannel(dc, reqMsg.toString())

        val respText = try {
            withTimeout(15_000L) { deferred.await() }
        } finally {
            session.pending.remove(reqId)
        }
        val root = json.parseToJsonElement(respText).jsonObject
        val result = root["result"]?.jsonObject ?: root

        val ok = result["ok"]?.jsonPrimitive?.content?.toBoolean() ?: false
        if (!ok) {
            val err = result["error"]?.jsonPrimitive?.content ?: "Failed to list files on remote peer"
            throw IllegalStateException(err)
        }

        val entries = result["entries"]?.toString()
        if (entries != null) {
            json.decodeFromString<List<RelayFileEntry>>(entries)
        } else {
            emptyList()
        }
    }

    /** Pool stat over the authenticated DataChannel. Bytes never touch Cloudflare. */
    suspend fun statFile(deviceId: String, path: String): Long? = withContext(Dispatchers.IO) {
        val session = getOrConnectPeer(deviceId)
        val dc = ensureDataChannelReady(session)
        val reqId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<String>()
        session.pending[reqId] = deferred
        sendOverDataChannel(
            dc,
            buildJsonObject {
                put("type", "fileproto_req")
                put("id", reqId)
                put("op", "stat")
                put("path", path)
            }.toString()
        )
        val respText = try {
            withTimeout(15_000L) { deferred.await() }
        } finally {
            session.pending.remove(reqId)
        }
        val root = json.parseToJsonElement(respText).jsonObject
        val result = root["result"]?.jsonObject ?: root
        if (result["ok"]?.jsonPrimitive?.content?.toBoolean() != true) return@withContext null
        result["size"]?.jsonPrimitive?.longOrNull
    }

    /** Bounded Pool read over the authenticated DataChannel. */
    suspend fun readChunk(deviceId: String, path: String, offset: Long, len: Int): ByteArray = withContext(Dispatchers.IO) {
        val session = getOrConnectPeer(deviceId)
        val dc = ensureDataChannelReady(session)
        val reqId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<String>()
        session.pending[reqId] = deferred
        sendOverDataChannel(
            dc,
            buildJsonObject {
                put("type", "fileproto_req")
                put("id", reqId)
                put("op", "read")
                put("path", path)
                put("offset", offset)
                put("len", minOf(len, MAX_CHUNK_SIZE))
            }.toString()
        )
        val respText = try {
            withTimeout(15_000L) { deferred.await() }
        } finally {
            session.pending.remove(reqId)
        }
        val root = json.parseToJsonElement(respText).jsonObject
        val result = root["result"]?.jsonObject ?: root
        if (result["ok"]?.jsonPrimitive?.content?.toBoolean() != true) {
            throw IllegalStateException(result["error"]?.jsonPrimitive?.content ?: "Remote read failed")
        }
        Base64.getDecoder().decode(result["data_b64"]?.jsonPrimitive?.content.orEmpty())
    }

    suspend fun downloadFile(
        deviceId: String,
        remotePath: String,
        destinationFile: File,
        offset: Long = 0,
        onProgress: (bytesDownloaded: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        val session = getOrConnectPeer(deviceId)
        val dc = ensureDataChannelReady(session)

        // 1. Stat remote file
        val statId = UUID.randomUUID().toString()
        val statReq = buildJsonObject {
            put("type", "fileproto_req")
            put("id", statId)
            put("op", "stat")
            put("path", remotePath)
        }
        val statDeferred = CompletableDeferred<String>()
        session.pending[statId] = statDeferred
        sendOverDataChannel(dc, statReq.toString())

        val statRespText = try {
            withTimeout(15_000L) { statDeferred.await() }
        } finally {
            session.pending.remove(statId)
        }
        val statRoot = json.parseToJsonElement(statRespText).jsonObject
        val statResult = statRoot["result"]?.jsonObject ?: statRoot

        val statOk = statResult["ok"]?.jsonPrimitive?.content?.toBoolean() ?: false
        if (!statOk) {
            throw IllegalStateException(statResult["error"]?.jsonPrimitive?.content ?: "Remote file not found")
        }

        val totalSize = statResult["size"]?.jsonPrimitive?.longOrNull
            ?: statResult["total"]?.jsonPrimitive?.longOrNull ?: 0L
        val expectedHash = statResult["hash"]?.jsonPrimitive?.content

        // 2. Prepare part file for atomic writing
        destinationFile.parentFile?.mkdirs()
        val partFile = File(destinationFile.parentFile, "${destinationFile.name}.part-${UUID.randomUUID()}")

        try {
            var downloaded = offset
            val digest = MessageDigest.getInstance("SHA-256")
            // The expected hash covers the whole file: on resume, hash the
            // already-downloaded prefix before appending new bytes.
            if (offset > 0 && partFile.exists()) {
                partFile.inputStream().use { input ->
                    var remaining = offset
                    val buf = ByteArray(65536)
                    while (remaining > 0) {
                        val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                        if (n <= 0) break
                        digest.update(buf, 0, n)
                        remaining -= n
                    }
                }
            }
            FileOutputStream(partFile, offset > 0).use { fos ->
                while (downloaded < totalSize) {
                    val chunkId = UUID.randomUUID().toString()
                    val chunkReq = buildJsonObject {
                        put("type", "fileproto_req")
                        put("id", chunkId)
                        put("op", "read")
                        put("path", remotePath)
                        put("offset", downloaded)
                        put("len", MAX_CHUNK_SIZE.toLong())
                    }
                    val chunkDeferred = CompletableDeferred<String>()
                    session.pending[chunkId] = chunkDeferred
                    sendOverDataChannel(dc, chunkReq.toString())

                    val chunkRespText = try {
                        withTimeout(15_000L) { chunkDeferred.await() }
                    } finally {
                        session.pending.remove(chunkId)
                    }
                    val chunkRoot = json.parseToJsonElement(chunkRespText).jsonObject
                    val chunkResult = chunkRoot["result"]?.jsonObject ?: chunkRoot

                    // An error response is not end-of-file: surface it.
                    if (chunkResult["ok"]?.jsonPrimitive?.content?.toBoolean() == false) {
                        throw IllegalStateException(
                            chunkResult["error"]?.jsonPrimitive?.content ?: "Remote read failed"
                        )
                    }

                    val b64 = chunkResult["data_b64"]?.jsonPrimitive?.content ?: ""
                    if (b64.isEmpty()) break

                    val bytes = Base64.getDecoder().decode(b64)
                    if (bytes.isEmpty()) break

                    fos.write(bytes)
                    digest.update(bytes)
                    downloaded += bytes.size
                    onProgress(downloaded, totalSize)
                }
            }

            // 3. Verify SHA-256 hash if provided
            if (!expectedHash.isNullOrBlank()) {
                val calculatedHash = digest.digest().joinToString("") { "%02x".format(it) }
                if (!calculatedHash.equals(expectedHash, ignoreCase = true)) {
                    partFile.delete()
                    throw IllegalStateException("Checksum mismatch: expected $expectedHash, got $calculatedHash")
                }
            }

            // 4. Atomic file replacement with rollback backup
            if (destinationFile.exists()) {
                val bakFile = File(destinationFile.parentFile, "${destinationFile.name}.bak-${UUID.randomUUID()}")
                if (!destinationFile.renameTo(bakFile)) {
                    partFile.delete()
                    throw IllegalStateException("Failed to backup existing file before replacing")
                }
                if (!partFile.renameTo(destinationFile)) {
                    bakFile.renameTo(destinationFile) // restore backup
                    partFile.delete()
                    throw IllegalStateException("Failed to rename .part file to destination")
                }
                bakFile.delete()
            } else {
                if (!partFile.renameTo(destinationFile)) {
                    partFile.delete()
                    throw IllegalStateException("Failed to rename .part file to destination")
                }
            }
            Unit
        } catch (e: Exception) {
            partFile.delete()
            throw e
        }
    }

    private suspend fun getOrConnectPeer(targetDeviceId: String): PeerSession = withContext(Dispatchers.IO) {
        val existing = peers[targetDeviceId]
        if (existing != null) {
            // Revocation must invalidate an already-established session.
            val revoked = NasApplication.instance.database
                .trustedDeviceDao().getById(targetDeviceId)?.isRevoked == true
            if (revoked) {
                existing.pc.close()
                peers.remove(targetDeviceId)
                throw IllegalStateException("Device '$targetDeviceId' is revoked")
            }
            return@withContext existing
        }

        val db = NasApplication.instance.database
        val trusted = db.trustedDeviceDao().getById(targetDeviceId)
            ?: throw IllegalStateException("Device '$targetDeviceId' is not trusted")

        if (trusted.isRevoked) {
            throw IllegalStateException("Device '$targetDeviceId' is revoked")
        }

        val session = newPeerSession(targetDeviceId, trusted.pubkey)

        // Create outgoing DataChannel
        val dcInit = DataChannel.Init()
        val dc = session.pc.createDataChannel("nasend-transfer", dcInit)
        session.dc = dc
        setupDataChannel(session, dc, isInitiator = true)

        // Create and send SDP Offer
        val constraints = MediaConstraints()
        val offerDeferred = CompletableDeferred<SessionDescription>()
        session.pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) {
                session.pc.setLocalDescription(object : SdpObserver {
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onSetSuccess() { offerDeferred.complete(sdp) }
                    override fun onCreateFailure(p0: String?) {}
                    override fun onSetFailure(err: String?) { offerDeferred.completeExceptionally(IllegalStateException(err)) }
                }, sdp)
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(err: String?) { offerDeferred.completeExceptionally(IllegalStateException(err)) }
            override fun onSetFailure(p0: String?) {}
        }, constraints)

        val offer = withTimeout(15_000L) { offerDeferred.await() }
        val offerSignal = buildJsonObject {
            put("type", "offer")
            put("sdp", offer.description)
        }
        RemoteMesh.sendSignal(targetDeviceId, offerSignal)

        peers[targetDeviceId] = session
        session
    }

    /**
     * Creates a PeerConnection without offering. Used when an offer arrives:
     * the receiver must answer, never emit a competing offer (glare).
     */
    private suspend fun getOrAcceptPeer(fromDeviceId: String): PeerSession = withContext(Dispatchers.IO) {
        val trusted = NasApplication.instance.database
            .trustedDeviceDao().getById(fromDeviceId)
            ?: throw IllegalStateException("Device '$fromDeviceId' is not trusted")
        if (trusted.isRevoked) {
            throw IllegalStateException("Device '$fromDeviceId' is revoked")
        }
        val session = newPeerSession(fromDeviceId, trusted.pubkey)
        // Store before processing the offer so ICE candidates can route.
        peers[fromDeviceId] = session
        session
    }

    private fun newPeerSession(targetDeviceId: String, peerPubkey: String): PeerSession {
        val pcFactory = getFactory()
        val iceServers = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
        )
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }

        lateinit var session: PeerSession
        val observer = object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                scope.launch {
                    val sig = buildJsonObject {
                        put("type", "ice")
                        put("candidate", candidate.sdp)
                    }
                    RemoteMesh.sendSignal(targetDeviceId, sig)
                }
            }

            override fun onDataChannel(dataChannel: DataChannel) {
                Log.i(TAG, "Incoming WebRTC DataChannel from $targetDeviceId")
                session.dc = dataChannel
                setupDataChannel(session, dataChannel, isInitiator = false)
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
        }

        val pc = pcFactory.createPeerConnection(rtcConfig, observer)
            ?: throw IllegalStateException("Failed to create PeerConnection")

        session = PeerSession(
            peerDeviceId = targetDeviceId,
            peerPubkey = peerPubkey,
            pc = pc
        )
        return session
    }

    private fun setupDataChannel(session: PeerSession, dc: DataChannel, isInitiator: Boolean) {
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}

            override fun onStateChange() {
                if (dc.state() == DataChannel.State.OPEN) {
                    Log.i(TAG, "DataChannel open to ${session.peerDeviceId}")
                    if (isInitiator) {
                        // Send Ed25519 authentication challenge
                        val nonceBytes = ByteArray(32).apply { SecureRandom().nextBytes(this) }
                        val nonce = nonceBytes.joinToString("") { "%02x".format(it) }
                        val now = System.currentTimeMillis()
                        session.outstandingChallenge.set(OutstandingChallenge(nonce, session.sessionId, now))
                        val challenge = buildJsonObject {
                            put("type", "auth_challenge")
                            put("session_id", session.sessionId)
                            put("nonce", nonce)
                            put("timestamp", now)
                        }
                        sendOverDataChannel(dc, challenge.toString())
                    }
                } else if (dc.state() == DataChannel.State.CLOSED) {
                    session.authenticated.set(false)
                    session.outstandingChallenge.set(null)
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                val data = ByteArray(buffer.data.remaining())
                buffer.data.get(data)
                val text = String(data, StandardCharsets.UTF_8)
                scope.launch { handleDataChannelMessage(session, dc, text) }
            }
        })
    }

    private suspend fun handleDataChannelMessage(session: PeerSession, dc: DataChannel, text: String) {
        val root = try { json.parseToJsonElement(text).jsonObject } catch (_: Exception) { return }
        val type = root["type"]?.jsonPrimitive?.content ?: ""

        when (type) {
            "auth_challenge" -> {
                val sessId = root["session_id"]?.jsonPrimitive?.content ?: session.sessionId
                val nonce = root["nonce"]?.jsonPrimitive?.content ?: ""
                val ts = root["timestamp"]?.jsonPrimitive?.longOrNull ?: 0L
                val now = System.currentTimeMillis()
                if (Math.abs(now - ts) > 60_000L || nonce.isEmpty()) {
                    Log.w(TAG, "Rejected invalid/expired auth_challenge from ${session.peerDeviceId}")
                    dc.close()
                    return
                }

                val identity = DeviceIdentity.getOrCreate(NasApplication.instance)
                val canonical = DataChannelAuth.canonicalBytes(
                    sessionId = sessId,
                    challengerDeviceId = session.peerDeviceId,
                    responderDeviceId = identity.deviceId,
                    nonce = nonce,
                    timestamp = ts
                )
                val signature = DeviceIdentity.sign(NasApplication.instance, canonical)

                val resp = buildJsonObject {
                    put("type", "auth_response")
                    put("pubkey", identity.pubkeyHex)
                    put("signature", signature)
                    put("nonce", nonce)
                }
                sendOverDataChannel(dc, resp.toString())

                // If this peer has not yet sent an auth challenge, send one for mutual authentication
                if (session.outstandingChallenge.get() == null) {
                    val myNonceBytes = ByteArray(32).apply { SecureRandom().nextBytes(this) }
                    val myNonce = myNonceBytes.joinToString("") { "%02x".format(it) }
                    session.outstandingChallenge.set(OutstandingChallenge(myNonce, sessId, now))
                    val challenge = buildJsonObject {
                        put("type", "auth_challenge")
                        put("session_id", sessId)
                        put("nonce", myNonce)
                        put("timestamp", now)
                    }
                    sendOverDataChannel(dc, challenge.toString())
                }
            }

            "auth_response" -> {
                val respPubkey = root["pubkey"]?.jsonPrimitive?.content ?: ""
                val respSig = root["signature"]?.jsonPrimitive?.content ?: ""
                val respNonce = root["nonce"]?.jsonPrimitive?.content ?: ""

                // Consume-once check
                val challenge = session.outstandingChallenge.getAndSet(null)
                if (challenge == null) {
                    Log.w(TAG, "Rejected unexpected or replayed auth_response from ${session.peerDeviceId}")
                    dc.close()
                    return
                }

                val now = System.currentTimeMillis()
                if (Math.abs(now - challenge.timestamp) > 60_000L || challenge.nonce != respNonce) {
                    Log.w(TAG, "Rejected expired or mismatched auth_response from ${session.peerDeviceId}")
                    dc.close()
                    return
                }

                // Verify public key matches pinned peer public key
                if (!respPubkey.equals(session.peerPubkey, ignoreCase = true)) {
                    Log.w(TAG, "DataChannel peer pubkey mismatch: expected ${session.peerPubkey}, got $respPubkey")
                    dc.close()
                    return
                }

                // Verify peer is still trusted & not revoked in database
                val db = NasApplication.instance.database
                val trusted = db.trustedDeviceDao().getById(session.peerDeviceId)
                if (trusted == null || trusted.isRevoked) {
                    Log.w(TAG, "Peer ${session.peerDeviceId} is revoked or untrusted in local database")
                    dc.close()
                    return
                }

                val identity = DeviceIdentity.getOrCreate(NasApplication.instance)
                val canonical = DataChannelAuth.canonicalBytes(
                    sessionId = challenge.sessionId,
                    challengerDeviceId = identity.deviceId,
                    responderDeviceId = session.peerDeviceId,
                    nonce = challenge.nonce,
                    timestamp = challenge.timestamp
                )

                val verified = DeviceIdentity.verifySignature(
                    pubkeyHex = session.peerPubkey,
                    message = canonical,
                    signatureHex = respSig
                )

                if (verified) {
                    session.authenticated.set(true)
                    Log.i(TAG, "WebRTC DataChannel peer ${session.peerDeviceId} mutually authenticated successfully")
                } else {
                    Log.w(TAG, "WebRTC DataChannel authentication failed for ${session.peerDeviceId}")
                    session.authenticated.set(false)
                    dc.close()
                }
            }

            "fileproto_req" -> {
                if (!session.authenticated.get()) {
                    Log.w(TAG, "Rejected fileproto_req on unauthenticated DataChannel from ${session.peerDeviceId}")
                    dc.close()
                    return
                }

                val db = NasApplication.instance.database
                val trusted = db.trustedDeviceDao().getById(session.peerDeviceId)
                if (trusted == null || trusted.isRevoked) {
                    Log.w(TAG, "Peer ${session.peerDeviceId} revoked; closing DataChannel")
                    session.authenticated.set(false)
                    dc.close()
                    return
                }

                val reqId = root["id"]?.jsonPrimitive?.content ?: ""
                val opStr = root["op"]?.jsonPrimitive?.content ?: ""
                val path = root["path"]?.jsonPrimitive?.content ?: "/"
                val offset = root["offset"]?.jsonPrimitive?.longOrNull ?: 0L
                val len = root["len"]?.jsonPrimitive?.longOrNull ?: MAX_CHUNK_SIZE.toLong()
                val dataB64 = root["data_b64"]?.jsonPrimitive?.content
                val totalSize = root["total_size"]?.jsonPrimitive?.longOrNull
                val hash = root["hash"]?.jsonPrimitive?.content

                val op = FileProtoOp(
                    op = opStr,
                    path = path,
                    offset = offset,
                    len = len,
                    data_b64 = dataB64,
                    total_size = totalSize,
                    hash = hash
                )
                val resp = RemoteResponder.handleFileProtoOp(
                    fromDeviceId = session.peerDeviceId,
                    op = op
                )

                val reply = buildJsonObject {
                    put("type", "fileproto_resp")
                    put("id", reqId)
                    put("result", json.encodeToJsonElement(FileProtoResp.serializer(), resp))
                }
                sendOverDataChannel(dc, reply.toString())
            }

            "fileproto_resp" -> {
                val id = root["id"]?.jsonPrimitive?.content ?: ""
                val deferred = session.pending.remove(id)
                deferred?.complete(text)
            }
        }
    }

    suspend fun uploadFile(
        deviceId: String,
        localFile: File,
        remotePath: String,
        onProgress: (bytesUploaded: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        if (!localFile.exists()) {
            throw IllegalArgumentException("Local file does not exist")
        }
        val totalSize = localFile.length()
        val hash = calculateSha256(localFile)

        val session = getOrConnectPeer(deviceId)
        val dc = ensureDataChannelReady(session)

        var uploaded = 0L
        RandomAccessFile(localFile, "r").use { raf ->
            val buf = ByteArray(MAX_CHUNK_SIZE)
            while (uploaded < totalSize) {
                val toRead = ((totalSize - uploaded).coerceAtMost(MAX_CHUNK_SIZE.toLong())).toInt()
                raf.seek(uploaded)
                val read = raf.read(buf, 0, toRead)
                if (read <= 0) break

                val chunk = if (read == buf.size) buf else buf.copyOf(read)
                val b64 = Base64.getEncoder().encodeToString(chunk)
                val chunkId = UUID.randomUUID().toString()

                val chunkReq = buildJsonObject {
                    put("type", "fileproto_req")
                    put("id", chunkId)
                    put("op", "write")
                    put("path", remotePath)
                    put("offset", uploaded)
                    put("data_b64", b64)
                    put("total_size", totalSize)
                    put("hash", hash)
                }

                val chunkDeferred = CompletableDeferred<String>()
                session.pending[chunkId] = chunkDeferred
                sendOverDataChannel(dc, chunkReq.toString())

                val chunkRespText = withTimeout(15_000L) { chunkDeferred.await() }
                val chunkRoot = json.parseToJsonElement(chunkRespText).jsonObject
                val chunkResult = chunkRoot["result"]?.jsonObject ?: chunkRoot

                val ok = chunkResult["ok"]?.jsonPrimitive?.content?.toBoolean() ?: false
                if (!ok) {
                    val err = chunkResult["error"]?.jsonPrimitive?.content ?: "Failed writing chunk"
                    throw IllegalStateException(err)
                }

                uploaded += read
                onProgress(uploaded, totalSize)
            }
        }
    }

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

    private fun sendOverDataChannel(dc: DataChannel, message: String) {
        // Enforce backpressure limit
        var waited = 0
        while (dc.bufferedAmount() > MAX_BUFFERED_AMOUNT && waited < 5000) {
            Thread.sleep(10)
            waited += 10
        }
        val bytes = message.toByteArray(StandardCharsets.UTF_8)
        val buffer = DataChannel.Buffer(ByteBuffer.wrap(bytes), false)
        dc.send(buffer)
    }

    private suspend fun ensureDataChannelReady(session: PeerSession): DataChannel {
        val deadline = System.currentTimeMillis() + 15_000L
        while (System.currentTimeMillis() < deadline) {
            val dc = session.dc
            if (dc != null && dc.state() == DataChannel.State.OPEN && session.authenticated.get()) {
                return dc
            }
            delay(100)
        }
        throw IllegalStateException("WebRTC DataChannel connection to '${session.peerDeviceId}' timed out")
    }

    /**
     * Handle incoming WebRTC signaling from peer
     */
    suspend fun handleSignal(fromDeviceId: String, signal: kotlinx.serialization.json.JsonObject) {
        val type = signal["type"]?.jsonPrimitive?.content ?: return
        val existing = peers[fromDeviceId]
        val session = when {
            existing != null -> existing
            // An offer is answered passively; never emit a competing offer.
            type == "offer" -> getOrAcceptPeer(fromDeviceId)
            // Answer/ICE without a session has nothing to match.
            else -> return
        }

        when (type) {
            "offer" -> {
                val sdp = signal["sdp"]?.jsonPrimitive?.content ?: return
                val desc = SessionDescription(SessionDescription.Type.OFFER, sdp)
                session.pc.setRemoteDescription(object : SdpObserver {
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onSetSuccess() {
                        session.pc.createAnswer(object : SdpObserver {
                            override fun onCreateSuccess(answer: SessionDescription) {
                                session.pc.setLocalDescription(object : SdpObserver {
                                    override fun onCreateSuccess(p0: SessionDescription?) {}
                                    override fun onSetSuccess() {
                                        scope.launch {
                                            val ansSignal = buildJsonObject {
                                                put("type", "answer")
                                                put("sdp", answer.description)
                                            }
                                            RemoteMesh.sendSignal(fromDeviceId, ansSignal)
                                        }
                                    }
                                    override fun onCreateFailure(p0: String?) {}
                                    override fun onSetFailure(p0: String?) {}
                                }, answer)
                            }
                            override fun onSetSuccess() {}
                            override fun onCreateFailure(p0: String?) {}
                            override fun onSetFailure(p0: String?) {}
                        }, MediaConstraints())
                    }
                    override fun onCreateFailure(p0: String?) {}
                    override fun onSetFailure(p0: String?) {}
                }, desc)
            }
            "answer" -> {
                val sdp = signal["sdp"]?.jsonPrimitive?.content ?: return
                val desc = SessionDescription(SessionDescription.Type.ANSWER, sdp)
                session.pc.setRemoteDescription(object : SdpObserver {
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onSetSuccess() {}
                    override fun onCreateFailure(p0: String?) {}
                    override fun onSetFailure(p0: String?) {}
                }, desc)
            }
            "ice" -> {
                val candidate = signal["candidate"]?.jsonPrimitive?.content ?: return
                val ice = IceCandidate("0", 0, candidate)
                session.pc.addIceCandidate(ice)
            }
        }
    }
}
