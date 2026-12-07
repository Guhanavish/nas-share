package com.nas.app.pairing

import android.content.Context
import android.util.Log
import com.nas.app.NasApplication
import com.nas.app.data.TrustedDeviceEntity
import com.nas.protocol.CrockfordBase32
import com.nas.protocol.PairingTranscript
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

sealed class PairingState {
    object Idle : PairingState()
    data class Generated(val code: String, val expiresAt: Long) : PairingState()
    object Connecting : PairingState()
    object Connected : PairingState()
    data class Success(val deviceName: String) : PairingState()
    data class Error(val reason: String) : PairingState()
}

class PairingManager(
    private val context: Context,
    private val workerUrl: String = "wss://nas-signaling.ssgginfotech.workers.dev"
) {
    companion object {
        private const val TAG = "PairingManager"
        private const val CODE_TTL_MS = 5 * 60 * 1000L

        @Volatile
        var activeCode: String? = null

        fun normalizePairingCode(code: String): String = CrockfordBase32.normalize(code)

        fun generateNonce(): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        fun generateCode(): String {
            val alphabet = CrockfordBase32.ALPHABET
            val random = SecureRandom()
            val chars = CharArray(8)
            for (i in 0 until 8) {
                chars[i] = alphabet[random.nextInt(alphabet.length)]
            }
            val formatted = "${String(chars, 0, 4)}-${String(chars, 4, 4)}"
            activeCode = formatted
            return formatted
        }

        fun createAuthorizationGrant(
            context: Context,
            callerDeviceId: String,
            callerPubkey: String,
            durationMs: Long = 365L * 24 * 3600 * 1000L
        ): JsonObject {
            val identity = DeviceIdentity.getOrCreate(context)
            val now = System.currentTimeMillis()
            val expiresAt = now + durationMs
            val canonical = "nasend-auth-grant-v1:${identity.deviceId}:$callerDeviceId:${callerPubkey.lowercase()}:$expiresAt"
            val sig = DeviceIdentity.sign(context, canonical.toByteArray(Charsets.UTF_8))
            return buildJsonObject {
                put("target_device_id", identity.deviceId)
                put("caller_device_id", callerDeviceId)
                put("target_pubkey", identity.pubkeyHex)
                put("expires_at", expiresAt)
                put("signature", sig)
            }
        }

        fun verifyReceivedAuthorizationGrant(
            context: Context,
            grantObj: JsonObject?,
            expectedTargetId: String,
            expectedTargetPubkey: String
        ): Boolean {
            if (grantObj == null) return false
            val targetId = grantObj["target_device_id"]?.jsonPrimitive?.content ?: return false
            val callerId = grantObj["caller_device_id"]?.jsonPrimitive?.content ?: return false
            val targetPubkey = grantObj["target_pubkey"]?.jsonPrimitive?.content ?: return false
            val expiresAt = grantObj["expires_at"]?.jsonPrimitive?.longOrNull ?: return false
            val signature = grantObj["signature"]?.jsonPrimitive?.content ?: return false

            val identity = DeviceIdentity.getOrCreate(context)
            if (targetId != expectedTargetId) return false
            if (callerId != identity.deviceId) return false
            if (!targetPubkey.equals(expectedTargetPubkey, ignoreCase = true)) return false
            if (System.currentTimeMillis() > expiresAt) return false

            val canonical = "nasend-auth-grant-v1:$targetId:$callerId:${identity.pubkeyHex.lowercase()}:$expiresAt"
            return DeviceIdentity.verifySignature(
                pubkeyHex = targetPubkey,
                message = canonical.toByteArray(Charsets.UTF_8),
                signatureHex = signature
            )
        }
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val client = OkHttpClient.Builder()
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private var activeWebSocket: WebSocket? = null

    /**
     * Initiates pairing session as the Initiator (who generated the code)
     */
    suspend fun startInitiatorSession(
        code: String,
        onStateChange: (PairingState) -> Unit
    ) = withContext(Dispatchers.IO) {
        val normalizedCode = try {
            normalizePairingCode(code)
        } catch (_: Exception) {
            onStateChange(PairingState.Error("Invalid pairing code format"))
            return@withContext
        }

        val identity = DeviceIdentity.getOrCreate(context)
        val roomCode = normalizedCode.replace("-", "")
        val wsUrl = "$workerUrl/ws?room=$roomCode"

        onStateChange(PairingState.Connecting)

        val now = System.currentTimeMillis()
        val expiresAt = now + CODE_TTL_MS
        val initiatorNonce = generateNonce()

        var peerHelloJson: JsonObject? = null
        var currentTranscript: PairingTranscript? = null

        val myHello = buildJsonObject {
            put("type", "pairing_hello")
            put("version", 1)
            put("device_id", identity.deviceId)
            put("device_name", identity.deviceName)
            put("pubkey", identity.pubkeyHex)
            put("role", "initiator")
            put("nonce", initiatorNonce)
            put("created_at", now)
            put("expires_at", expiresAt)
        }

        val request = Request.Builder().url(wsUrl).build()
        activeWebSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.d(TAG, "Signaling WebSocket opened (initiator)")
                onStateChange(PairingState.Connected)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                Log.d(TAG, "WS Message received (initiator): $text")
                try {
                    val root = json.parseToJsonElement(text).jsonObject
                    val type = root["type"]?.jsonPrimitive?.content ?: return

                    when (type) {
                        "join" -> {
                            webSocket.send(myHello.toString())
                        }
                        "pairing_hello" -> {
                            val role = root["role"]?.jsonPrimitive?.content ?: ""
                            if (role != "joiner") return

                            val peerId = root["device_id"]?.jsonPrimitive?.content ?: ""
                            val peerPubkey = root["pubkey"]?.jsonPrimitive?.content ?: ""
                            val peerNonce = root["nonce"]?.jsonPrimitive?.content ?: ""

                            if (peerId.isBlank() || peerNonce.isBlank()) {
                                onStateChange(PairingState.Error("Joiner identity rejected: empty ID or nonce"))
                                webSocket.close(1008, "Rejected")
                                return
                            }

                            try {
                                DeviceIdentity.validatePublicKey(peerPubkey)
                            } catch (e: Exception) {
                                onStateChange(PairingState.Error("Invalid joiner public key: ${e.message}"))
                                webSocket.close(1008, "Invalid pubkey")
                                return
                            }

                            peerHelloJson = root
                            webSocket.send(myHello.toString())

                            val transcript = PairingTranscript(
                                version = 1,
                                pairingCode = normalizedCode,
                                initiatorDeviceId = identity.deviceId,
                                joinerDeviceId = peerId,
                                initiatorPubkey = identity.pubkeyHex,
                                joinerPubkey = peerPubkey,
                                initiatorRole = "initiator",
                                joinerRole = "joiner",
                                initiatorNonce = initiatorNonce,
                                joinerNonce = peerNonce,
                                createdAt = now,
                                expiresAt = expiresAt
                            )
                            currentTranscript = transcript

                            val mySig = DeviceIdentity.sign(context, transcript.canonicalBytes())
                            val myGrant = createAuthorizationGrant(context, peerId, peerPubkey)
                            val signMsg = buildJsonObject {
                                put("type", "pairing_sign")
                                put("signature", mySig)
                                put("grant", myGrant)
                            }
                            webSocket.send(signMsg.toString())
                        }
                        "pairing_sign" -> {
                            val peerHello = peerHelloJson
                                ?: throw IllegalStateException("Received signature before hello exchange")

                            val peerId = peerHello["device_id"]?.jsonPrimitive?.content ?: ""
                            val peerName = peerHello["device_name"]?.jsonPrimitive?.content ?: "Remote Peer"
                            val peerPubkey = peerHello["pubkey"]?.jsonPrimitive?.content ?: ""
                            val peerSig = root["signature"]?.jsonPrimitive?.content ?: ""
                            val peerGrantObj = root["grant"] as? JsonObject

                            val transcript = currentTranscript
                                ?: throw IllegalStateException("Missing transcript")

                            val validation = try {
                                transcript.validateForLocalDevice(
                                    localDeviceId = identity.deviceId,
                                    localPubkey = identity.pubkeyHex,
                                    currentTimeMs = System.currentTimeMillis()
                                )
                            } catch (e: Exception) {
                                onStateChange(PairingState.Error("Transcript validation failed: ${e.message}"))
                                webSocket.close(1008, "Transcript validation failed")
                                return
                            }

                            if (validation.remoteRole != "joiner" || validation.remoteDeviceId != peerId) {
                                onStateChange(PairingState.Error("Peer identity mismatch in transcript"))
                                webSocket.close(1008, "Transcript identity mismatch")
                                return
                            }

                            val verified = DeviceIdentity.verifySignature(
                                pubkeyHex = validation.remotePubkey,
                                message = transcript.canonicalBytes(),
                                signatureHex = peerSig
                            )

                            if (!verified) {
                                onStateChange(PairingState.Error("Cryptographic signature verification failed!"))
                                webSocket.close(1008, "Signature verification failed")
                                return
                            }

                            val grantVerified = verifyReceivedAuthorizationGrant(
                                context = context,
                                grantObj = peerGrantObj,
                                expectedTargetId = peerId,
                                expectedTargetPubkey = peerPubkey
                            )

                            if (!grantVerified) {
                                onStateChange(PairingState.Error("Authorization grant verification failed!"))
                                webSocket.close(1008, "Grant verification failed")
                                return
                            }

                            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                                val dao = NasApplication.instance.database.trustedDeviceDao()
                                val pinnedNow = System.currentTimeMillis()
                                dao.insert(
                                    TrustedDeviceEntity(
                                        deviceId = peerId,
                                        deviceName = peerName,
                                        pubkey = peerPubkey,
                                        pinnedAt = pinnedNow,
                                        lastSeen = pinnedNow,
                                        isRevoked = false,
                                        authGrant = peerGrantObj.toString()
                                    )
                                )

                                val completeMsg = buildJsonObject {
                                    put("type", "pairing_complete")
                                    put("ok", true)
                                }
                                webSocket.send(completeMsg.toString())
                                webSocket.close(1000, "Pairing complete")
                                onStateChange(PairingState.Success(peerName))
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error processing initiator message: ${e.message}")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.e(TAG, "WS Failure (initiator): ${t.message}")
                onStateChange(PairingState.Error("Signaling failure: ${t.message}"))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.d(TAG, "WS Closed (initiator): $code $reason")
            }
        })
    }

    /**
     * Connects as Joiner (entering code) and executes mutual signed pairing handshake
     */
    suspend fun startJoinerSession(
        code: String,
        onStateChange: (PairingState) -> Unit
    ) = withContext(Dispatchers.IO) {
        val normalizedCode = try {
            normalizePairingCode(code)
        } catch (_: Exception) {
            onStateChange(PairingState.Error("Invalid pairing code format"))
            return@withContext
        }

        val identity = DeviceIdentity.getOrCreate(context)
        val roomCode = normalizedCode.replace("-", "")
        val wsUrl = "$workerUrl/ws?room=$roomCode"

        onStateChange(PairingState.Connecting)

        val joinerNonce = generateNonce()
        var initiatorHelloJson: JsonObject? = null

        val request = Request.Builder().url(wsUrl).build()
        activeWebSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.d(TAG, "Signaling WebSocket opened (joiner)")
                onStateChange(PairingState.Connected)

                val joinNotice = buildJsonObject {
                    put("type", "join")
                    put("payload", buildJsonObject { put("role", "joiner") })
                }
                webSocket.send(joinNotice.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                Log.d(TAG, "WS Message received (joiner): $text")
                try {
                    val root = json.parseToJsonElement(text).jsonObject
                    val type = root["type"]?.jsonPrimitive?.content ?: return

                    when (type) {
                        "pairing_hello" -> {
                            val role = root["role"]?.jsonPrimitive?.content ?: ""
                            if (role != "initiator") return

                            val initId = root["device_id"]?.jsonPrimitive?.content ?: ""
                            val initPubkey = root["pubkey"]?.jsonPrimitive?.content ?: ""
                            val initNonce = root["nonce"]?.jsonPrimitive?.content ?: ""
                            val createdAt = root["created_at"]?.jsonPrimitive?.longOrNull ?: 0L
                            val expiresAt = root["expires_at"]?.jsonPrimitive?.longOrNull ?: 0L

                            val now = System.currentTimeMillis()
                            if (now > expiresAt) {
                                onStateChange(PairingState.Error("Pairing code has expired"))
                                webSocket.close(1008, "Expired code")
                                return
                            }

                            if (initId.isBlank() || initNonce.isBlank()) {
                                onStateChange(PairingState.Error("Initiator identity rejected: empty ID or nonce"))
                                webSocket.close(1008, "Rejected")
                                return
                            }

                            try {
                                DeviceIdentity.validatePublicKey(initPubkey)
                            } catch (e: Exception) {
                                onStateChange(PairingState.Error("Invalid initiator public key: ${e.message}"))
                                webSocket.close(1008, "Invalid pubkey")
                                return
                            }

                            initiatorHelloJson = root

                            val joinerHello = buildJsonObject {
                                put("type", "pairing_hello")
                                put("version", 1)
                                put("device_id", identity.deviceId)
                                put("device_name", identity.deviceName)
                                put("pubkey", identity.pubkeyHex)
                                put("role", "joiner")
                                put("nonce", joinerNonce)
                                put("created_at", createdAt)
                                put("expires_at", expiresAt)
                            }
                            webSocket.send(joinerHello.toString())
                        }
                        "pairing_sign" -> {
                            val initHello = initiatorHelloJson
                                ?: throw IllegalStateException("Received signature before hello exchange")

                            val initId = initHello["device_id"]?.jsonPrimitive?.content ?: ""
                            val initName = initHello["device_name"]?.jsonPrimitive?.content ?: "Initiator"
                            val initPubkey = initHello["pubkey"]?.jsonPrimitive?.content ?: ""
                            val initNonce = initHello["nonce"]?.jsonPrimitive?.content ?: ""
                            val createdAt = initHello["created_at"]?.jsonPrimitive?.longOrNull ?: 0L
                            val expiresAt = initHello["expires_at"]?.jsonPrimitive?.longOrNull ?: 0L
                            val initSig = root["signature"]?.jsonPrimitive?.content ?: ""

                            val transcript = PairingTranscript(
                                version = 1,
                                pairingCode = normalizedCode,
                                initiatorDeviceId = initId,
                                joinerDeviceId = identity.deviceId,
                                initiatorPubkey = initPubkey,
                                joinerPubkey = identity.pubkeyHex,
                                initiatorRole = "initiator",
                                joinerRole = "joiner",
                                initiatorNonce = initNonce,
                                joinerNonce = joinerNonce,
                                createdAt = createdAt,
                                expiresAt = expiresAt
                            )

                            val validation = try {
                                transcript.validateForLocalDevice(
                                    localDeviceId = identity.deviceId,
                                    localPubkey = identity.pubkeyHex,
                                    currentTimeMs = System.currentTimeMillis()
                                )
                            } catch (e: Exception) {
                                onStateChange(PairingState.Error("Transcript validation failed: ${e.message}"))
                                webSocket.close(1008, "Transcript validation failed")
                                return
                            }

                            if (validation.remoteRole != "initiator" || validation.remoteDeviceId != initId) {
                                onStateChange(PairingState.Error("Peer identity mismatch in transcript"))
                                webSocket.close(1008, "Transcript identity mismatch")
                                return
                            }

                            val verified = DeviceIdentity.verifySignature(
                                pubkeyHex = validation.remotePubkey,
                                message = transcript.canonicalBytes(),
                                signatureHex = initSig
                            )

                            if (!verified) {
                                onStateChange(PairingState.Error("Initiator cryptographic signature verification failed!"))
                                webSocket.close(1008, "Signature verification failed")
                                return
                            }

                            val peerGrantObj = root["grant"] as? JsonObject
                            val grantVerified = verifyReceivedAuthorizationGrant(
                                context = context,
                                grantObj = peerGrantObj,
                                expectedTargetId = initId,
                                expectedTargetPubkey = initPubkey
                            )

                            if (!grantVerified) {
                                onStateChange(PairingState.Error("Initiator authorization grant verification failed!"))
                                webSocket.close(1008, "Grant verification failed")
                                return
                            }

                            val myGrant = createAuthorizationGrant(context, initId, initPubkey)
                            val mySig = DeviceIdentity.sign(context, transcript.canonicalBytes())
                            val signMsg = buildJsonObject {
                                put("type", "pairing_sign")
                                put("signature", mySig)
                                put("grant", myGrant)
                            }
                            webSocket.send(signMsg.toString())

                            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                                val dao = NasApplication.instance.database.trustedDeviceDao()
                                val pinnedNow = System.currentTimeMillis()
                                dao.insert(
                                    TrustedDeviceEntity(
                                        deviceId = initId,
                                        deviceName = initName,
                                        pubkey = initPubkey,
                                        pinnedAt = pinnedNow,
                                        lastSeen = pinnedNow,
                                        isRevoked = false,
                                        authGrant = peerGrantObj.toString()
                                    )
                                )
                            }
                        }
                        "pairing_complete" -> {
                            val initName = initiatorHelloJson?.get("device_name")?.jsonPrimitive?.content ?: "Initiator"
                            webSocket.close(1000, "Pairing complete")
                            onStateChange(PairingState.Success(initName))
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error processing joiner message: ${e.message}")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.e(TAG, "WS Failure (joiner): ${t.message}")
                onStateChange(PairingState.Error("Signaling failure: ${t.message}"))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.d(TAG, "WS Closed (joiner): $code $reason")
            }
        })
    }

    fun generateCode(): String = Companion.generateCode()

    fun cancelPairing() {
        activeWebSocket?.close(1000, "Cancelled by user")
        activeWebSocket = null
        activeCode = null
    }

    fun cancelSession() = cancelPairing()
}
