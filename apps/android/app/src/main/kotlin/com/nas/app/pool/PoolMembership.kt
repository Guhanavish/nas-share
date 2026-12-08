package com.nas.app.pool

import android.content.Context
import com.nas.app.data.TrustedDeviceEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Persisted Pool membership metadata. No credentials or private keys are stored here. */
@Serializable
data class PoolNode(
    val deviceId: String,
    val displayName: String,
    val addedAt: Long,
    val status: String = "unknown",
)

interface PoolMembershipStore {
    fun load(): Set<PoolNode>
    fun save(nodes: Set<PoolNode>)
}

class SharedPreferencesPoolStore(context: Context) : PoolMembershipStore {
    private val prefs = context.applicationContext.getSharedPreferences("nasend_pool", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    override fun load(): Set<PoolNode> {
        return try {
            val raw = prefs.getString(KEY, null) ?: return emptySet()
            json.decodeFromString<Set<PoolNode>>(raw)
        } catch (_: Exception) {
            emptySet()
        }
    }

    override fun save(nodes: Set<PoolNode>) {
        prefs.edit().putString(KEY, json.encodeToString(nodes)).apply()
    }

    private companion object {
        const val KEY = "members"
    }
}

sealed class PoolAddResult {
    object Added : PoolAddResult()
    object AlreadyMember : PoolAddResult()
    object UnknownDevice : PoolAddResult()
    object Revoked : PoolAddResult()
}

/** Pool membership is deliberately separate from pairing/trust. */
object PoolMembership {

    fun add(
        store: PoolMembershipStore,
        trustedDevices: List<TrustedDeviceEntity>,
        deviceId: String,
        displayName: String? = null,
        now: Long = System.currentTimeMillis(),
    ): PoolAddResult {
        val device = trustedDevices.firstOrNull { it.deviceId == deviceId }
            ?: return PoolAddResult.UnknownDevice
        if (device.isRevoked) return PoolAddResult.Revoked

        val nodes = store.load().toMutableSet()
        if (nodes.any { it.deviceId == deviceId }) return PoolAddResult.AlreadyMember

        nodes.add(
            PoolNode(
                deviceId = deviceId,
                displayName = displayName?.takeIf { it.isNotBlank() } ?: device.deviceName,
                addedAt = now,
                status = "unknown",
            )
        )
        store.save(nodes)
        return PoolAddResult.Added
    }

    fun remove(store: PoolMembershipStore, deviceId: String): Boolean {
        val nodes = store.load().toMutableSet()
        val removed = nodes.removeIf { it.deviceId == deviceId }
        if (removed) store.save(nodes)
        return removed
    }

    fun list(store: PoolMembershipStore): List<PoolNode> =
        store.load().sortedBy { it.displayName.lowercase() }

    fun updateStatus(store: PoolMembershipStore, deviceId: String, status: String) {
        val nodes = store.load().map {
            if (it.deviceId == deviceId) it.copy(status = status) else it
        }.toSet()
        store.save(nodes)
    }

    fun rename(store: PoolMembershipStore, deviceId: String, name: String): Boolean {
        val nodes = store.load().map {
            if (it.deviceId == deviceId) it.copy(displayName = name) else it
        }.toSet()
        store.save(nodes)
        return true
    }

    /** Rejects revoked nodes on every read of membership. */
    fun activeNodes(
        store: PoolMembershipStore,
        trustedDevices: List<TrustedDeviceEntity>,
    ): List<PoolNode> {
        val trustedById = trustedDevices.associateBy { it.deviceId }
        return list(store).filter { node ->
            trustedById[node.deviceId]?.let { !it.isRevoked } ?: false
        }
    }
}
