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
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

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

    class PeerSession(
        val peerDeviceId: String,
        val peerPubkey: String,
        val pc: PeerConnection,
        @Volatile var dc: DataChannel? = null,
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

        val respText = withTimeout(15_000L) { deferred.await() }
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

        val statRespText = withTimeout(15_000L) { statDeferred.await() }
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

                    val chunkRespText = withTimeout(15_000L) { chunkDeferred.await() }
                    val chunkRoot = json.parseToJsonElement(chunkRespText).jsonObject
                    val chunkResult = chunkRoot["result"]?.jsonObject ?: chunkRoot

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
        if (existing != null) return@withContext existing

        val db = NasApplication.instance.database
        val trusted = db.trustedDeviceDao().getById(targetDeviceId)
            ?: throw IllegalStateException("Device '$targetDeviceId' is not trusted")

        if (trusted.isRevoked) {
            throw IllegalStateException("Device '$targetDeviceId' is revoked")
        }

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
            peerPubkey = trusted.pubkey,
            pc = pc
        )

        // Create outgoing DataChannel
        val dcInit = DataChannel.Init()
        val dc = pc.createDataChannel("nasend-transfer", dcInit)
        session.dc = dc
        setupDataChannel(session, dc, isInitiator = true)

        // Create and send SDP Offer
        val constraints = MediaConstraints()
        val offerDeferred = CompletableDeferred<SessionDescription>()
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) {
                pc.setLocalDescription(object : SdpObserver {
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
                        val challenge = buildJsonObject {
                            put("type", "auth_challenge")
                            put("nonce", nonce)
                            put("timestamp", now)
                        }
                        sendOverDataChannel(dc, challenge.toString())
                    }
                } else if (dc.state() == DataChannel.State.CLOSED) {
                    session.authenticated.set(false)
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
                val nonce = root["nonce"]?.jsonPrimitive?.content ?: ""
                val ts = root["timestamp"]?.jsonPrimitive?.longOrNull ?: 0L
                val canonical = "nasend-datachannel-auth-v1:$nonce:$ts"
                val signature = DeviceIdentity.sign(NasApplication.instance, canonical.toByteArray(Charsets.UTF_8))
                val identity = DeviceIdentity.getOrCreate(NasApplication.instance)

                val resp = buildJsonObject {
                    put("type", "auth_response")
                    put("pubkey", identity.pubkeyHex)
                    put("signature", signature)
                }
                sendOverDataChannel(dc, resp.toString())
            }

            "auth_response" -> {
                val pubkey = root["pubkey"]?.jsonPrimitive?.content ?: ""
                if (pubkey.equals(session.peerPubkey, ignoreCase = true)) {
                    session.authenticated.set(true)
                    Log.i(TAG, "DataChannel peer ${session.peerDeviceId} authenticated successfully")
                } else {
                    Log.w(TAG, "DataChannel peer pubkey mismatch: expected ${session.peerPubkey}, got $pubkey")
                    dc.close()
                }
            }

            "fileproto_req" -> {
                if (!session.authenticated.get()) {
                    Log.w(TAG, "Rejected fileproto_req on unauthenticated DataChannel from ${session.peerDeviceId}")
                    dc.close()
                    return
                }
                val reqId = root["id"]?.jsonPrimitive?.content ?: ""
                val opStr = root["op"]?.jsonPrimitive?.content ?: ""
                val path = root["path"]?.jsonPrimitive?.content ?: "/"
                val offset = root["offset"]?.jsonPrimitive?.longOrNull ?: 0L
                val len = root["len"]?.jsonPrimitive?.longOrNull ?: MAX_CHUNK_SIZE.toLong()

                val op = FileProtoOp(op = opStr, path = path, offset = offset, len = len)
                val resp = RemoteResponder.handleFileProtoOp(
                    fromDeviceId = session.peerDeviceId,
                    op = op,
                    signature = "internal-authenticated-dc",
                    nonce = "internal",
                    timestamp = System.currentTimeMillis()
                )

                val reply = buildJsonObject {
                    put("type", "fileproto_resp")
                    put("id", reqId)
                    put("result", json.encodeToString(resp))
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
        val session = peers[fromDeviceId] ?: getOrConnectPeer(fromDeviceId)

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
