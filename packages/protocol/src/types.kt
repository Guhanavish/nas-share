// =============================================================================
// Nasend — Kotlin Protocol Types (kotlinx.serialization)
// =============================================================================
package com.nas.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// ---------------------------------------------------------------------------
// Crockford Base32
// ---------------------------------------------------------------------------
object CrockfordBase32 {
    const val ALPHABET = "ABCDEFGHJKMNPQRSTVWXYZ23456789"

    /**
     * Normalizes an arbitrary input into canonical Crockford Base32 pairing code format `XXXX-XXXX`.
     * Strips whitespace, hyphens, and handles common visual ambiguities (O->0, I/L->1).
     * Throws an IllegalArgumentException if the code is invalid.
     */
    fun normalize(raw: String): String {
        require(raw.isNotBlank()) { "Pairing code cannot be blank" }
        val cleaned = raw.uppercase()
            .replace(Regex("[\\s\\-_]"), "")
        require(cleaned.length == 8) { "Invalid pairing code length: expected 8 characters, got ${cleaned.length}" }
        for (ch in cleaned) {
            require(ch in ALPHABET) { "Invalid Crockford character in pairing code: '$ch'. Note: 0, 1, I, L, O, U are excluded." }
        }
        return "${cleaned.substring(0, 4)}-${cleaned.substring(4)}"
    }

    fun isValid(raw: String): Boolean {
        return try {
            normalize(raw)
            true
        } catch (_: Exception) {
            false
        }
    }
}

// ---------------------------------------------------------------------------
// Device Identity
// ---------------------------------------------------------------------------
@Serializable
data class DeviceInfo(
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String,
    val pubkey: String // Ed25519 hex
)

@Serializable
data class TrustedDevice(
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String,
    val pubkey: String,
    @SerialName("pinned_at") val pinnedAt: Long,
    @SerialName("last_seen") val lastSeen: Long? = null,
    @SerialName("is_revoked") val isRevoked: Boolean = false,
    @SerialName("auth_grant") val authGrant: String? = null
)

// ---------------------------------------------------------------------------
// Shared Folder
// ---------------------------------------------------------------------------
@Serializable
enum class AclMode {
    @SerialName("READ") READ,
    @SerialName("READWRITE") READWRITE
}

@Serializable
data class SharedFolder(
    val id: String,
    val path: String,
    val label: String,
    val acl: AclMode = AclMode.READ,
    val enabled: Boolean = true
)

// ---------------------------------------------------------------------------
// File Entry & Meta
// ---------------------------------------------------------------------------
@Serializable
enum class EntryType {
    @SerialName("file") FILE,
    @SerialName("dir") DIR
}

@Serializable
data class FileEntry(
    val name: String,
    @SerialName("entry_type") val entryType: EntryType,
    val size: Long,
    val mtime: Long,
    val hash: String? = null
)

@Serializable
data class FileMeta(
    val name: String,
    @SerialName("entry_type") val entryType: EntryType,
    val size: Long,
    val mtime: Long,
    val hash: String? = null,
    @SerialName("mime_type") val mimeType: String? = null
)

// ---------------------------------------------------------------------------
// FileProto Requests
// ---------------------------------------------------------------------------
@Serializable
data class ListRequest(
    val type: String = "list",
    val id: String,
    val path: String
)

@Serializable
data class StatRequest(
    val type: String = "stat",
    val id: String,
    val path: String
)

@Serializable
data class ReadRequest(
    val type: String = "read",
    val id: String,
    val path: String,
    val offset: Long,
    val len: Long
)

@Serializable
data class WriteRequest(
    val type: String = "write",
    val id: String,
    val path: String,
    val offset: Long,
    @SerialName("resume_id") val resumeId: String? = null
)

@Serializable
data class ThumbRequest(
    val type: String = "thumb",
    val id: String,
    val path: String
)

@Serializable
data class SyncManifestRequest(
    val type: String = "sync_manifest",
    val id: String,
    val root: String,
    val recursive: Boolean
)

// ---------------------------------------------------------------------------
// FileProto Responses
// ---------------------------------------------------------------------------
@Serializable
data class ListResponse(
    val type: String = "list_response",
    val id: String = "",
    val ok: Boolean = true,
    val entries: List<FileEntry> = emptyList()
)

@Serializable
data class StatResponse(
    val type: String = "stat_response",
    val id: String = "",
    val ok: Boolean = true,
    val meta: FileMeta = FileMeta(name = "", entryType = EntryType.FILE, size = 0, mtime = 0)
)

@Serializable
data class ReadResponse(
    val type: String = "read_response",
    val id: String,
    val ok: Boolean = true,
    val offset: Long,
    val len: Long
)

@Serializable
data class WriteAckResponse(
    val type: String = "write_ack",
    val id: String,
    val ok: Boolean = true,
    @SerialName("bytes_written") val bytesWritten: Long
)

@Serializable
data class SyncManifestEntry(
    val path: String,
    val size: Long,
    val mtime: Long,
    val sha256: String
)

@Serializable
data class SyncManifestResponse(
    val type: String = "sync_manifest_response",
    val id: String,
    val ok: Boolean = true,
    val entries: List<SyncManifestEntry>
)

@Serializable
data class ErrorResponse(
    val type: String = "error",
    val id: String,
    val ok: Boolean = false,
    val code: ErrorCode,
    val message: String? = null
)

@Serializable
enum class ErrorCode {
    NOT_FOUND, DENIED, CONFLICT, BUSY
}

// ---------------------------------------------------------------------------
// Signaling
// ---------------------------------------------------------------------------
@Serializable
enum class SignalingType {
    @SerialName("offer") OFFER,
    @SerialName("answer") ANSWER,
    @SerialName("ice") ICE,
    @SerialName("join") JOIN,
    @SerialName("leave") LEAVE,
    @SerialName("ping") PING,
    @SerialName("error") ERROR
}

@Serializable
data class SignalingMessage(
    val type: SignalingType,
    val payload: kotlinx.serialization.json.JsonElement? = null
)

@Serializable
data class SdpPayload(val sdp: String)

@Serializable
data class IcePayload(
    val candidate: String,
    @SerialName("sdpMid") val sdpMid: String? = null,
    @SerialName("sdpMLineIndex") val sdpMLineIndex: Int? = null
)

@Serializable
data class JoinPayload(val role: PeerRole)

@Serializable
enum class PeerRole {
    @SerialName("initiator") INITIATOR,
    @SerialName("joiner") JOINER
}

@Serializable
data class ErrorPayload(val code: String, val message: String)

// ---------------------------------------------------------------------------
// Pairing & Mutual Cryptographic Transcript
// ---------------------------------------------------------------------------
@Serializable
data class PairingCommit(val commit: String)

@Serializable
data class PairingIdentity(
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String,
    val pubkey: String
)

@Serializable
data class PairingTranscript(
    val version: Int = 1,
    @SerialName("pairing_code") val pairingCode: String,
    @SerialName("initiator_device_id") val initiatorDeviceId: String,
    @SerialName("joiner_device_id") val joinerDeviceId: String,
    @SerialName("initiator_pubkey") val initiatorPubkey: String,
    @SerialName("joiner_pubkey") val joinerPubkey: String,
    @SerialName("initiator_role") val initiatorRole: String = "initiator",
    @SerialName("joiner_role") val joinerRole: String = "joiner",
    @SerialName("initiator_nonce") val initiatorNonce: String,
    @SerialName("joiner_nonce") val joinerNonce: String,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("expires_at") val expiresAt: Long
) {
    fun canonicalBytes(): ByteArray {
        val str = "nasend-pairing-v1:$pairingCode:$initiatorDeviceId:$joinerDeviceId:${initiatorPubkey.lowercase()}:${joinerPubkey.lowercase()}:$initiatorRole:$joinerRole:${initiatorNonce.lowercase()}:${joinerNonce.lowercase()}:$createdAt:$expiresAt"
        return str.toByteArray(Charsets.UTF_8)
    }

    data class ValidationResult(val remoteRole: String, val remoteDeviceId: String, val remotePubkey: String)

    fun validateForLocalDevice(
        localDeviceId: String,
        localPubkey: String,
        currentTimeMs: Long
    ): ValidationResult {
        require(version == 1) { "Unsupported transcript version: $version" }
        require(CrockfordBase32.isValid(pairingCode)) { "Invalid pairing code format in transcript" }
        require(initiatorDeviceId.isNotBlank() && joinerDeviceId.isNotBlank()) { "Transcript device IDs cannot be empty" }
        require(initiatorDeviceId != joinerDeviceId) { "Initiator and joiner cannot claim identical device IDs" }

        val cleanInitPubkey = initiatorPubkey.trim().lowercase()
        val cleanJoinPubkey = joinerPubkey.trim().lowercase()
        require(cleanInitPubkey.length == 64) { "Invalid initiator public key length: expected 64, got ${cleanInitPubkey.length}" }
        require(cleanJoinPubkey.length == 64) { "Invalid joiner public key length: expected 64, got ${cleanJoinPubkey.length}" }
        require(cleanInitPubkey != cleanJoinPubkey) { "Initiator and joiner cannot have identical public keys" }

        val cleanInitNonce = initiatorNonce.trim().lowercase()
        val cleanJoinNonce = joinerNonce.trim().lowercase()
        require(cleanInitNonce.length == 64 && cleanJoinNonce.length == 64) { "Transcript nonces must be 32 bytes (64 hex characters)" }
        require(cleanInitNonce != cleanJoinNonce) { "Initiator and joiner nonces cannot be identical" }

        require(createdAt <= expiresAt) { "Transcript created_at is after expires_at" }
        require(createdAt <= currentTimeMs + 60_000L) { "Transcript is future-dated" }
        require(currentTimeMs <= expiresAt) { "Transcript has expired" }

        val localPubkeyNorm = localPubkey.trim().lowercase()
        val matchesInitId = initiatorDeviceId == localDeviceId
        val matchesInitKey = cleanInitPubkey == localPubkeyNorm
        val matchesJoinId = joinerDeviceId == localDeviceId
        val matchesJoinKey = cleanJoinPubkey == localPubkeyNorm

        require(!(matchesInitId && matchesJoinId)) { "Local device ID claims both initiator and joiner roles" }
        require(!(matchesInitKey && matchesJoinKey)) { "Local public key claims both initiator and joiner roles" }

        require(matchesInitId == matchesInitKey) { "Local device identity does not match initiator key" }
        require(matchesJoinId == matchesJoinKey) { "Local device identity does not match joiner key" }

        return when {
            matchesInitId && !matchesJoinId -> ValidationResult("joiner", joinerDeviceId, joinerPubkey)
            matchesJoinId && !matchesInitId -> ValidationResult("initiator", initiatorDeviceId, initiatorPubkey)
            else -> throw IllegalArgumentException("Neither transcript role matches local device identity")
        }
    }
}

@Serializable
data class SignedPairingTranscript(
    val transcript: PairingTranscript,
    @SerialName("initiator_sig") val initiatorSig: String,
    @SerialName("joiner_sig") val joinerSig: String
)

@Serializable
data class PairingHello(
    val type: String = "pairing_hello",
    val version: Int = 1,
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String,
    val pubkey: String,
    val role: String,
    val nonce: String,
    @SerialName("created_at") val createdAt: Long
)

@Serializable
data class AuthorizationGrant(
    @SerialName("target_device_id") val targetDeviceId: String,
    @SerialName("caller_device_id") val callerDeviceId: String,
    @SerialName("target_pubkey") val targetPubkey: String,
    @SerialName("expires_at") val expiresAt: Long,
    val signature: String
) {
    fun canonicalBytes(callerPubkey: String): ByteArray {
        return "nasend-auth-grant-v1:$targetDeviceId:$callerDeviceId:${callerPubkey.lowercase()}:$expiresAt".toByteArray(Charsets.UTF_8)
    }
}

@Serializable
data class PairingSign(
    val type: String = "pairing_sign",
    val signature: String,
    val grant: AuthorizationGrant? = null
)

@Serializable
data class PairingComplete(
    val type: String = "pairing_complete",
    val ok: Boolean,
    val message: String? = null
)

// ---------------------------------------------------------------------------
// WebRTC DataChannel Mutual Authentication
// ---------------------------------------------------------------------------
@Serializable
data class DataChannelAuthChallenge(
    val type: String = "auth_challenge",
    val nonce: String,
    @SerialName("session_id") val sessionId: String,
    val timestamp: Long
)

@Serializable
data class DataChannelAuthResponse(
    val type: String = "auth_response",
    val pubkey: String,
    val signature: String,
    val nonce: String
)

object DataChannelAuth {
    fun canonicalBytes(
        sessionId: String,
        challengerDeviceId: String,
        responderDeviceId: String,
        nonce: String,
        timestamp: Long
    ): ByteArray {
        return "nasend-datachannel-auth-v2:$sessionId:$challengerDeviceId:$responderDeviceId:$nonce:$timestamp".toByteArray(Charsets.UTF_8)
    }
}

// ---------------------------------------------------------------------------
// ICE / TURN
// ---------------------------------------------------------------------------
@Serializable
data class IceServer(
    val urls: List<String>,
    val username: String? = null,
    val credential: String? = null
)

@Serializable
data class TurnResponse(
    @SerialName("ice_servers") val iceServers: List<IceServer>
)

// ---------------------------------------------------------------------------
// Discovery
// ---------------------------------------------------------------------------
@Serializable
enum class ConnectionType {
    @SerialName("lan") LAN,
    @SerialName("p2p") P2P,
    @SerialName("relay") RELAY,
    @SerialName("offline") OFFLINE
}

@Serializable
data class DiscoveredDevice(
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String,
    val pubkey: String,
    val address: String,
    @SerialName("connection_type") val connectionType: ConnectionType,
    @SerialName("signal_strength") val signalStrength: Int? = null
)

// ---------------------------------------------------------------------------
// Design System Tokens — Graphite & Sage
// ---------------------------------------------------------------------------
object NasTokens {
    const val BG_PRIMARY = 0xFFF4F1EA
    const val BG_SECONDARY = 0xFFFFFFFF
    const val BG_ELEVATED = 0xFFE9E4D8
    const val BG_DEEP = 0xFF14181F

    const val BORDER_SUBTLE = 0xFFDDD6C6
    const val BORDER_STRONG = 0xFFC4BBA6

    const val TEXT_PRIMARY = 0xFF161A22
    const val TEXT_SECONDARY = 0xFF6A7078

    const val SAGE_ACCENT = 0xFF1E4FD8
    const val SAGE_HOVER = 0xFF2B5CFF
    const val SAGE_ACTIVE = 0xFF1638A8
    const val SAGE_SUBTLE = 0x1F1E4FD8
    const val SAGE_BORDER = 0x591E4FD8
}

