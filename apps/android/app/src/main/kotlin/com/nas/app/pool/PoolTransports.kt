package com.nas.app.pool

import android.content.Context
import com.nas.app.NasApplication
import com.nas.app.protocol.FileProtoClient
import com.nas.app.remote.RelayFileEntry
import com.nas.app.remote.RemoteFileClient
import com.nas.app.security.PathSecurity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile

/** Host-local files, still sandboxed to the phone's own enabled shared folders. */
class LocalPoolTransport(context: Context) : PoolTransport {
    private val dao = context.applicationContext.let { NasApplication.instance.database.sharedFolderDao() }

    override suspend fun list(deviceId: String, path: String): List<PoolFileEntry> = withContext(Dispatchers.IO) {
        val folders = dao.getEnabled()
        if (path.trim('/').isEmpty()) {
            return@withContext folders.map { folder ->
                PoolFileEntry(folder.label, "dir", 0L, 0L, deviceId, folder.label, "local")
            }
        }
        val base = PathSecurity.resolveSafePath(folders, path)
            ?: throw SecurityException("DENIED")
        if (!base.exists() || !base.isDirectory) return@withContext emptyList()
        base.listFiles().orEmpty()
            .filter { !it.name.startsWith(".") }
            .sortedWith(compareBy({ it.isFile }, { it.name.lowercase() }))
            .take(POOL_MAX_LIST_ENTRIES)
            .map { file ->
                val child = "${path.trim('/')}/${file.name}"
                PoolFileEntry(
                    name = file.name,
                    entryType = if (file.isDirectory) "dir" else "file",
                    size = if (file.isFile) file.length() else 0L,
                    mtime = file.lastModified(),
                    sourceDeviceId = deviceId,
                    sourcePath = child,
                    transport = "local",
                )
            }
    }

    override suspend fun stat(deviceId: String, path: String): PoolStat? = withContext(Dispatchers.IO) {
        val file = PathSecurity.resolveSafePath(dao.getEnabled(), path)
            ?: throw SecurityException("DENIED")
        if (!file.exists()) return@withContext null
        PoolStat(
            entryType = if (file.isDirectory) "dir" else "file",
            size = if (file.isFile) file.length() else 0L,
            mtime = file.lastModified(),
            sourceDeviceId = deviceId,
            sourcePath = path,
        )
    }

    override suspend fun read(deviceId: String, path: String, offset: Long, len: Int): ByteArray =
        withContext(Dispatchers.IO) {
            val file = PathSecurity.resolveSafePath(dao.getEnabled(), path)
                ?: throw SecurityException("DENIED")
            if (!file.isFile) throw SecurityException("NOT_FILE")
            val bounded = len.coerceIn(1, POOL_MAX_READ_CHUNK)
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(offset)
                val buffer = ByteArray(minOf(bounded, (file.length() - offset).coerceAtLeast(0).toInt()))
                var total = 0
                while (total < buffer.size) {
                    val read = raf.read(buffer, total, buffer.size - total)
                    if (read <= 0) break
                    total += read
                }
                buffer.copyOf(total)
            }
        }
}

/** Authenticated LAN FileProto to a remote Pool node. */
class LanPoolTransport(
    private val client: FileProtoClient,
    private val address: (String) -> String?,
) : PoolTransport {
    override suspend fun list(deviceId: String, path: String): List<PoolFileEntry> {
        val peer = address(deviceId) ?: throw IllegalStateException("OFFLINE")
        return client.listFiles(peer, path).map { entry ->
            PoolFileEntry(
                name = entry.name,
                entryType = entry.entryType.name.lowercase(),
                size = entry.size,
                mtime = entry.mtime,
                sourceDeviceId = deviceId,
                sourcePath = if (path.trim('/').isEmpty()) entry.name else "${path.trim('/')}/${entry.name}",
                transport = "lan",
            )
        }
    }

    override suspend fun stat(deviceId: String, path: String): PoolStat? {
        val peer = address(deviceId) ?: throw IllegalStateException("OFFLINE")
        val meta = client.statFile(peer, path)
        return PoolStat(meta.entryType.name.lowercase(), meta.size, meta.mtime, deviceId, path)
    }

    override suspend fun read(deviceId: String, path: String, offset: Long, len: Int): ByteArray {
        val peer = address(deviceId) ?: throw IllegalStateException("OFFLINE")
        return client.readChunk(peer, path, offset, len)
    }
}

/** Authenticated WebRTC DataChannel transport to a remote Pool node. */
class RtcPoolTransport(private val remote: RemoteFileClient) : PoolTransport {
    private fun map(entry: RelayFileEntry, path: String, deviceId: String) = PoolFileEntry(
        name = entry.name,
        entryType = entry.entry_type.lowercase(),
        size = entry.size,
        mtime = entry.mtime,
        sourceDeviceId = deviceId,
        sourcePath = if (path.trim('/').isEmpty()) entry.name else "${path.trim('/')}/${entry.name}",
        transport = "relay",
    )

    override suspend fun list(deviceId: String, path: String): List<PoolFileEntry> =
        remote.listFiles(deviceId, path).map { map(it, path, deviceId) }

    override suspend fun stat(deviceId: String, path: String): PoolStat? {
        val size = remote.statFile(deviceId, path) ?: return null
        return PoolStat("file", size, 0L, deviceId, path)
    }

    override suspend fun read(deviceId: String, path: String, offset: Long, len: Int): ByteArray =
        remote.readChunk(deviceId, path, offset, len)
}
