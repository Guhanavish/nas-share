package com.nas.app.pool

import android.content.Context
import com.nas.app.NasApplication
import com.nas.app.data.TrustedDeviceEntity
import com.nas.app.discovery.MdnsManager
import com.nas.app.protocol.FileProtoClient
import com.nas.app.remote.RemoteFileClient
import com.nas.app.remote.RemoteMesh
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/** Singleton host wiring shared by the Android UI and the embedded Pool server. */
object PoolHost {
    private val addresses = ConcurrentHashMap<String, String>()
    @Volatile private var onlineNodes: Set<String> = emptySet()
    @Volatile private var trusted: List<TrustedDeviceEntity> = emptyList()
    @Volatile private var installed: PoolRouter? = null

    fun membershipStore(context: Context): PoolMembershipStore = SharedPreferencesPoolStore(context.applicationContext)

    /** Last refreshed trust snapshot, including revoked devices. */
    fun trustedSnapshot(): List<TrustedDeviceEntity> = trusted

    fun router(context: Context): PoolRouter {
        installed?.let { return it }
        synchronized(this) {
            installed?.let { return it }
            val app = NasApplication.instance
            val store = membershipStore(context)
            val localIdentity = com.nas.app.pairing.DeviceIdentity.getOrCreate(context)
            val localId = localIdentity.deviceId
            val client = FileProtoClient()
            val remote = RemoteFileClient()

            val router = PoolRouter(
                membership = store,
                trustedDevices = { trusted },
                localDeviceId = localId,
                localDeviceName = localIdentity.deviceName,
                localTransport = LocalPoolTransport(context),
                lanTransport = LanPoolTransport(client) { addresses[it] },
                rtcTransport = RtcPoolTransport(remote),
                lanAddress = { addresses[it] },
                presenceOnline = { it in onlineNodes },
            )
            installed = router
            return router
        }
    }

    /** Refresh LAN addresses, presence, and trust. Safe to call repeatedly. */
    suspend fun refresh(context: Context) = withContext(Dispatchers.IO) {
        val dao = NasApplication.instance.database.trustedDeviceDao()
        // Include revoked records so status can say "revoked" instead of "offline".
        trusted = dao.getAll().first()
        try {
            onlineNodes = RemoteMesh.fetchOnline()
        } catch (_: Exception) {
            onlineNodes = emptySet()
        }
        PoolMembership.updateStatuses(membershipStore(context), trusted, onlineNodes, addresses.keys)
    }

    /** Continuous mDNS address discovery used by the host proxy. */
    fun startDiscovery(context: Context, scope: CoroutineScope) {
        val manager = MdnsManager(context.applicationContext)
        scope.launch(Dispatchers.IO) {
            manager.discoverServices().collect { found ->
                // Each emission is a full snapshot: drop nodes that went away
                // instead of keeping stale LAN addresses forever.
                val current = found.map { it.deviceId }.toSet()
                addresses.keys.retainAll(current)
                found.forEach { device ->
                    if (device.address.isNotBlank()) addresses[device.deviceId] = device.address
                }
            }
        }
    }
}

internal fun PoolMembership.updateStatuses(
    store: PoolMembershipStore,
    trusted: List<TrustedDeviceEntity>,
    online: Set<String>,
    lan: Set<String>,
) {
    val trustedIds = trusted.associateBy { it.deviceId }
    list(store).forEach { node ->
        val status = when {
            trustedIds[node.deviceId]?.isRevoked == true -> "revoked"
            node.deviceId in lan -> "online-lan"
            node.deviceId in online -> "online-relay"
            else -> "offline"
        }
        updateStatus(store, node.deviceId, status)
    }
}
