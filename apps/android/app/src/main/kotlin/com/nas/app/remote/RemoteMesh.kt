package com.nas.app.remote

import android.util.Log
import com.nas.app.BuildConfig
import com.nas.app.NasApplication
import com.nas.app.pairing.DeviceIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Authenticated presence & WebRTC signaling mesh.
 * Invariant: File contents, paths, and names NEVER pass through Cloudflare.
 */
object RemoteMesh {

    private const val TAG = "RemoteMesh"
    private const val PING_INTERVAL_MS = 30_000L
    private const val REQUEST_TIMEOUT_MS = 30_000L

    private val json = Json { ignoreUnknownKeys = true }
    private val http = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val plainHttp = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile var deviceId: String = ""
    @Volatile var deviceName: String = ""
    @Volatile private var socket: WebSocket? = null
    @Volatile private var running = false
    @Volatile private var authenticated = false

    private val pending = ConcurrentHashMap<String, CompletableDeferred<RelayRecv>>()

    var onFileProtoRequest: (suspend (from: String, msgId: String, op: FileProtoOp) -> FileProtoResp)? = null

    val isConnected: Boolean get() = socket != null && authenticated

    private fun presenceWsUrl(): String {
        val base = BuildConfig.WORKER_URL.trimEnd('/')
        val wsBase = when {
            base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
            base.startsWith("http://") -> "ws://" + base.removePrefix("http://")
            else -> base
        }
        return "$wsBase/presence/ws?device=$deviceId"
    }

    fun workerBaseUrl(): String = BuildConfig.WORKER_URL.trimEnd('/')

    fun connect(id: String, name: String) {
        if (running && deviceId == id && socket != null) return
        deviceId = id
        deviceName = name
        running = true
        scope.launch { connectLoop() }
    }

    fun disconnect() {
        running = false
        authenticated = false
        try { socket?.close(1000, "Mesh stopped") } catch (_: Exception) { }
        socket = null
    }

    private suspend fun connectLoop() {
        var backoff = 5_000L
        while (running) {
            try {
                openSocket()
                backoff = 5_000L
                delay(60_000L)
                if (socket == null && running) {
                    delay(backoff)
                    backoff = minOf(backoff * 2, 60_000L)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Mesh loop: ${e.message}")
                delay(backoff)
                backoff = minOf(backoff * 2, 60_000L)
            }
        }
    }

    private fun openSocket() {
        authenticated = false
        val request = Request.Builder().url(presenceWsUrl()).build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "Presence socket open, awaiting challenge")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                scope.launch { handleMessage(webSocket, text) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "Presence socket failed: ${t.message}")
                if (socket === webSocket) {
                    socket = null
                    authenticated = false
                }
                failAllPending("Socket failed: ${t.message}")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (socket === webSocket) {
                    socket = null
                    authenticated = false
                }
            }
        })
    }

    private suspend fun pingLoop(ws: WebSocket) {
        while (running && socket === ws && authenticated) {
            delay(PING_INTERVAL_MS)
            try { ws.send("""{"type":"ping"}""") } catch (_: Exception) { break }
        }
    }

    private suspend fun handleMessage(ws: WebSocket, text: String) {
        val root = try { json.parseToJsonElement(text).jsonObject } catch (_: Exception) { return }
        val type = root["type"]?.jsonPrimitive?.content ?: return

        when (type) {
            // 1. Mandatory Ed25519 Challenge-Response Authentication
            "auth_challenge" -> {
                val nonce = root["nonce"]?.jsonPrimitive?.content ?: ""
                val timestamp = root["timestamp"]?.jsonPrimitive?.longOrNull ?: 0L

                val identity = DeviceIdentity.getOrCreate(NasApplication.instance)
                val canonical = "nasend-presence-auth-v1:$deviceId:$nonce:$timestamp"
                val signature = try {
                    DeviceIdentity.sign(NasApplication.instance, canonical.toByteArray(Charsets.UTF_8))
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to sign presence challenge: ${e.message}")
                    return
                }

                val authResp = buildJsonObject {
                    put("type", "auth_response")
                    put("device_id", deviceId)
                    put("device_name", deviceName)
                    put("pubkey", identity.pubkeyHex)
                    put("signature", signature)
                }
                ws.send(authResp.toString())
            }

            "auth_ok" -> {
                Log.i(TAG, "Presence authenticated with Cloudflare Worker")
                authenticated = true
                scope.launch { pingLoop(ws) }
            }

            "pong" -> {
                // Heartbeat acknowledged
            }

            // WebRTC Signaling message from peer
            "signal" -> {
                val from = root["from"]?.jsonPrimitive?.content ?: ""
                val signalObj = root["signal"]?.jsonObject
                if (from.isNotBlank() && signalObj != null) {
                    scope.launch {
                        try {
                            WebRtcTransferManager.handleSignal(from, signalObj)
                        } catch (e: Exception) {
                            Log.w(TAG, "Signal handling error: ${e.message}")
                        }
                    }
                }
            }

            "error" -> {
                val code = root["payload"]?.jsonObject?.get("code")?.jsonPrimitive?.content ?: "UNKNOWN"
                Log.w(TAG, "Presence error: $code")
            }
        }
    }

    private fun failAllPending(reason: String) {
        val err = Exception(reason)
        for ((_, d) in pending) {
            if (!d.isCompleted) d.completeExceptionally(err)
        }
        pending.clear()
    }

    /**
     * Send WebRTC signaling to a remote trusted device.
     */
    suspend fun sendSignal(to: String, signal: kotlinx.serialization.json.JsonElement): Boolean {
        require(to.isNotBlank() && to != deviceId) { "Invalid signaling target" }
        val ws = socket ?: return false
        if (!authenticated) return false

        val trusted = NasApplication.instance.database.trustedDeviceDao().getById(to)
        val grantElement = trusted?.authGrant?.let {
            try { json.parseToJsonElement(it) } catch (_: Exception) { null }
        }

        val msg = buildJsonObject {
            put("type", "signal")
            put("to", to)
            put("signal", signal)
            if (grantElement != null) {
                put("grant", grantElement)
            }
        }
        return try {
            ws.send(msg.toString())
        } catch (_: Exception) {
            false
        }
    }

    /** Online device ids from the Worker for authorized trusted devices only */
    suspend fun fetchOnline(): Set<String> = withContext(Dispatchers.IO) {
        try {
            val trusted = NasApplication.instance.database.trustedDeviceDao().getAll().firstOrNull() ?: emptyList()
            val targetIds = trusted.filter { !it.isRevoked }.map { it.deviceId }
            if (targetIds.isEmpty()) return@withContext emptySet()

            val identity = DeviceIdentity.getOrCreate(NasApplication.instance)
            val nowMs = System.currentTimeMillis()
            val sortedTargets = targetIds.sorted().joinToString(",")
            val canonical = "nasend-presence-query-v1:${identity.deviceId}:${identity.pubkeyHex.lowercase()}:$nowMs:$sortedTargets"
            val sig = DeviceIdentity.sign(NasApplication.instance, canonical.toByteArray(Charsets.UTF_8))

            val grants = buildJsonObject {
                for (dev in trusted) {
                    if (!dev.isRevoked && dev.authGrant != null) {
                        try {
                            put(dev.deviceId, json.parseToJsonElement(dev.authGrant))
                        } catch (_: Exception) {}
                    }
                }
            }

            val reqBody = buildJsonObject {
                put("caller_device_id", identity.deviceId)
                put("caller_pubkey", identity.pubkeyHex)
                put("timestamp", nowMs)
                put("signature", sig)
                put("target_device_ids", kotlinx.serialization.json.JsonArray(targetIds.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                put("authorization_grants", grants)
            }

            val req = Request.Builder()
                .url("${workerBaseUrl()}/api/presence/query")
                .post(reqBody.toString().toRequestBody("application/json".toMediaType()))
                .build()

            val body = withTimeoutOrNull(15_000L) {
                plainHttp.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null else resp.body?.string()
                }
            } ?: return@withContext emptySet()

            val root = json.parseToJsonElement(body).jsonObject
            val arr = root["devices"]?.jsonArray ?: return@withContext emptySet()
            arr.mapNotNull { it.jsonObject["device_id"]?.jsonPrimitive?.content }.toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }
}
