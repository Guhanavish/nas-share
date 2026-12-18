package com.nas.app.pool

import com.nas.app.data.TrustedDeviceEntity

const val POOL_MAX_LIST_ENTRIES = 500
const val POOL_MAX_READ_CHUNK = 64 * 1024

data class PoolFileEntry(
    val name: String,
    val entryType: String, // "file" or "dir"
    val size: Long = 0L,
    val mtime: Long = 0L,
    val sourceDeviceId: String,
    val sourcePath: String,
    val transport: String = "lan",
)

data class PoolStat(
    val entryType: String,
    val size: Long,
    val mtime: Long,
    val sourceDeviceId: String,
    val sourcePath: String,
)

/** Minimal operations the host needs from a node. Implemented by LAN and WebRTC clients. */
interface PoolTransport {
    suspend fun list(deviceId: String, path: String): List<PoolFileEntry>
    suspend fun stat(deviceId: String, path: String): PoolStat?
    suspend fun read(deviceId: String, path: String, offset: Long, len: Int): ByteArray
}

sealed class PoolResult<out T> {
    data class Success<T>(val value: T) : PoolResult<T>()
    data class Failure(val code: String, val message: String) : PoolResult<Nothing>()
}

/**
 * One routing layer for Pool requests. It resolves a virtual path to a node and
 * a source-relative path, then chooses the host's local files, LAN, or WebRTC.
 */
class PoolRouter(
    private val membership: PoolMembershipStore,
    private val trustedDevices: () -> List<TrustedDeviceEntity>,
    private val localDeviceId: String,
    private val localDeviceName: String = "This Device",
    private val localTransport: PoolTransport,
    private val lanTransport: PoolTransport,
    private val rtcTransport: PoolTransport,
    private val lanAddress: (String) -> String? = { null },
    private val presenceOnline: (String) -> Boolean = { false },
) {
    /**
     * The host is a Pool node too: its own shared folders appear under its
     * device folder, exactly like every other node. Members follow after.
     */
    private fun nodes(): List<PoolNode> {
        val host = PoolNode(
            deviceId = localDeviceId,
            displayName = localDeviceName,
            addedAt = 0L,
            status = "online-local",
        )
        return listOf(host) + PoolMembership.activeNodes(membership, trustedDevices())
            .filter { it.deviceId != localDeviceId }
    }

    private fun transportFor(nodeId: String): Pair<PoolTransport, String>? {
        if (nodeId == localDeviceId) return localTransport to "local"
        if (lanAddress(nodeId) != null) return lanTransport to "lan"
        if (presenceOnline(nodeId)) return rtcTransport to "relay"
        return null
    }

    private fun resolve(path: String): Pair<PoolPath, List<PoolNode>> = try {
        val normalized = PoolNamespace.normalize(path)
        val nodes = nodes()
        PoolNamespace.parse(normalized, nodes) to nodes
    } catch (e: SecurityException) {
        throw e
    } catch (e: IllegalArgumentException) {
        throw SecurityException(e.message ?: "Invalid Pool path")
    }

    private inline fun <T> guarded(block: () -> PoolResult<T>): PoolResult<T> = try {
        block()
    } catch (e: SecurityException) {
        PoolResult.Failure("DENIED", e.message ?: "Path denied")
    } catch (e: Exception) {
        val message = e.message ?: "Pool request failed"
        val code = when {
            message.contains("OFFLINE", true) -> "OFFLINE"
            message.contains("DENIED", true) -> "DENIED"
            message.contains("NOT_FOUND", true) -> "NOT_FOUND"
            else -> "BUSY"
        }
        PoolResult.Failure(code, message)
    }

    suspend fun list(path: String): PoolResult<List<PoolFileEntry>> = guarded {
        val (virtual, nodes) = resolve(path)
        when (virtual) {
            PoolPath.Root -> PoolResult.Success(
                nodes.map { node ->
                    PoolFileEntry(
                        name = PoolNamespace.displayNameFor(node, nodes),
                        entryType = "dir",
                        size = 0L,
                        sourceDeviceId = node.deviceId,
                        sourcePath = "/",
                        transport = transportFor(node.deviceId)?.second ?: "offline",
                    )
                }.take(POOL_MAX_LIST_ENTRIES)
            )

            is PoolPath.Device -> {
                val nodeId = virtual.deviceId
                val route = transportFor(nodeId)
                    ?: return@guarded PoolResult.Failure("OFFLINE", "Device is offline")
                val source = route.first.list(nodeId, "/")
                PoolResult.Success(
                    source.take(POOL_MAX_LIST_ENTRIES).map { entry ->
                        entry.copy(
                            sourceDeviceId = nodeId,
                            sourcePath = entry.name,
                            transport = route.second,
                        )
                    }
                )
            }

            is PoolPath.NodePath -> {
                val nodeId = virtual.deviceId
                val route = transportFor(nodeId)
                    ?: return@guarded PoolResult.Failure("OFFLINE", "Device is offline")
                val source = route.first.list(nodeId, virtual.relative)
                PoolResult.Success(
                    source.take(POOL_MAX_LIST_ENTRIES).map { entry ->
                        val base = virtual.relative.trim('/')
                        val sourcePath = if (base.isEmpty()) entry.name else "$base/${entry.name}"
                        entry.copy(
                            sourceDeviceId = nodeId,
                            sourcePath = sourcePath,
                            transport = route.second,
                        )
                    }
                )
            }
        }
    }

    suspend fun stat(path: String): PoolResult<PoolStat> = guarded {
        val (virtual, _) = resolve(path)
        if (virtual !is PoolPath.NodePath) {
            return@guarded PoolResult.Failure("NOT_FOUND", "Not a file")
        }
        val route = transportFor(virtual.deviceId)
            ?: return@guarded PoolResult.Failure("OFFLINE", "Device is offline")
        val stat = route.first.stat(virtual.deviceId, virtual.relative)
            ?: return@guarded PoolResult.Failure("NOT_FOUND", "File not found")
        PoolResult.Success(stat.copy(sourceDeviceId = virtual.deviceId, sourcePath = virtual.relative))
    }

    suspend fun read(path: String, offset: Long, length: Int): PoolResult<ByteArray> = guarded {
        if (offset < 0 || length <= 0) {
            return@guarded PoolResult.Failure("INVALID_RANGE", "Invalid range")
        }
        val (virtual, _) = resolve(path)
        if (virtual !is PoolPath.NodePath) {
            return@guarded PoolResult.Failure("NOT_FOUND", "Not a file")
        }
        val route = transportFor(virtual.deviceId)
            ?: return@guarded PoolResult.Failure("OFFLINE", "Device is offline")
        val stat = route.first.stat(virtual.deviceId, virtual.relative)
            ?: return@guarded PoolResult.Failure("NOT_FOUND", "File not found")
        if (stat.entryType != "file") {
            return@guarded PoolResult.Failure("NOT_FOUND", "Not a file")
        }
        val len = minOf(length, POOL_MAX_READ_CHUNK)
        PoolResult.Success(route.first.read(virtual.deviceId, virtual.relative, offset, len))
    }
}
