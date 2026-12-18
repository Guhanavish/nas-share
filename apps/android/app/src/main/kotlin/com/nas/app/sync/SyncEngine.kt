package com.nas.app.sync

import android.content.Context
import android.util.Log
import com.nas.app.NasApplication
import com.nas.app.data.SharedFolderEntity
import com.nas.app.data.SyncHistoryEntity
import com.nas.app.security.PathSecurity
import com.nas.app.protocol.FileProtoClient
import com.nas.protocol.SyncManifestEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.UUID

data class SyncResult(
    val downloaded: Int = 0,
    val uploaded: Int = 0,
    val conflicts: Int = 0,
    val totalBytes: Long = 0,
    val error: String? = null
)

data class SyncPreviewItem(
    val path: String,
    val action: String, // "download", "upload", "delete", "conflict", "ignore"
    val reason: String,
    val size: Long = 0L,
    val localMtime: Long = 0L,
    val remoteMtime: Long = 0L
)

data class SyncPreview(
    val items: List<SyncPreviewItem>,
    val manifestHash: String,
    val canProceed: Boolean = true
)

class SyncEngine(private val context: Context) {

    private val client = FileProtoClient()

    suspend fun syncWithPeer(
        peerAddress: String,
        peerDeviceName: String,
        onProgress: (status: String, progress: Float) -> Unit = { _, _ -> }
    ): SyncResult = withContext(Dispatchers.IO) {
        var downloaded = 0
        var uploaded = 0
        var conflicts = 0
        var totalBytes = 0L

        try {
            onProgress("Scanning local shared folders...", 0.1f)
            val db = NasApplication.instance.database
            val sharedFolders = db.sharedFolderDao().getEnabled()
            if (sharedFolders.isEmpty()) {
                return@withContext SyncResult(error = "No shared folders configured locally")
            }

            // Build local manifest
            val localManifest = mutableMapOf<String, LocalSyncFile>()
            for (folder in sharedFolders) {
                val baseDir = File(folder.path)
                if (!baseDir.exists() || !baseDir.isDirectory) continue
                scanLocalDirectory(folder.label, baseDir, baseDir, folder.acl == "READWRITE", localManifest)
            }

            onProgress("Fetching remote manifest from $peerDeviceName...", 0.25f)
            val remoteEntries = try {
                client.getSyncManifest(peerAddress, "/")
            } catch (e: Exception) {
                return@withContext SyncResult(error = "Failed to fetch remote manifest: ${e.message}")
            }
            val remoteManifest = remoteEntries.associateBy { it.path }
            // Absence in the manifest is interpreted as a remote deletion below.
            // An empty manifest (peer offline shares, unreadable files skipped,
            // or an error response) must never wipe the local mirror.
            if (remoteManifest.isEmpty() && localManifest.isNotEmpty()) {
                return@withContext SyncResult(
                    error = "Remote manifest is empty; refusing to delete local files"
                )
            }
            val historyList = db.syncHistoryDao().getAll()
            val history = historyList.associateBy { it.path }
            val now = System.currentTimeMillis()

            val allPaths = (localManifest.keys + remoteManifest.keys).toList()
            val totalSteps = allPaths.size.coerceAtLeast(1)
            var currentStep = 0

            for (path in allPaths) {
                currentStep++
                val progressVal = 0.25f + 0.7f * (currentStep.toFloat() / totalSteps.toFloat())
                val local = localManifest[path]
                val remote = remoteManifest[path]
                val hist = history[path]

                if (local == null && remote != null) {
                    // Case 1: Remote only
                    if (hist != null && (hist.isTombstone || hist.lastSha256.equals(remote.sha256, ignoreCase = true))) {
                        // Deleted locally -> Do not resurrect
                        continue
                    }

                    onProgress("Downloading ${remote.path}...", progressVal)
                    val targetFile = resolveLocalDestination(path, sharedFolders)
                    if (targetFile != null) {
                        try {
                            client.downloadFile(
                                peerAddress, remote.path, targetFile,
                                expectedSha256 = remote.sha256, expectedSize = remote.size
                            )
                            downloaded++
                            totalBytes += remote.size
                            db.syncHistoryDao().upsert(
                                SyncHistoryEntity(
                                    path = path,
                                    lastSha256 = remote.sha256,
                                    lastSyncedAt = now,
                                    isTombstone = false
                                )
                            )
                        } catch (e: Exception) {
                            Log.e("SyncEngine", "Download failed for ${remote.path}", e)
                        }
                    } else {
                        Log.w("SyncEngine", "Skipping download for ${remote.path} (folder is read-only)")
                    }
                } else if (local != null && remote == null) {
                    // Case 2: Local only
                    if (hist != null && !hist.isTombstone && hist.lastSha256.equals(local.sha256, ignoreCase = true)) {
                        // Deleted on remote -> Propagate deletion locally
                        if (local.isWritable) {
                            if (local.file.delete() || !local.file.exists()) {
                                db.syncHistoryDao().markTombstone(path, now)
                            } else {
                                Log.e("SyncEngine", "Filesystem deletion failed for ${local.file.absolutePath}")
                            }
                        }
                        continue
                    }

                    onProgress("Uploading ${local.relPath}...", progressVal)
                    try {
                        client.uploadFile(peerAddress, local.file, local.relPath)
                        uploaded++
                        totalBytes += local.file.length()
                        db.syncHistoryDao().upsert(
                            SyncHistoryEntity(
                                path = path,
                                lastSha256 = local.sha256,
                                lastSyncedAt = now,
                                isTombstone = false
                            )
                        )
                    } catch (e: Exception) {
                        Log.e("SyncEngine", "Upload failed for ${local.relPath}", e)
                    }
                } else if (local != null && remote != null) {
                    // Case 3: Both exist
                    if (local.sha256.equals(remote.sha256, ignoreCase = true)) {
                        // Identical -> Up to date
                        db.syncHistoryDao().upsert(
                            SyncHistoryEntity(
                                path = path,
                                lastSha256 = local.sha256,
                                lastSyncedAt = now,
                                isTombstone = false
                            )
                        )
                        continue
                    }

                    // Content differs -> Check history
                    if (hist != null && hist.lastSha256.equals(local.sha256, ignoreCase = true)) {
                        // Only remote changed
                        if (local.isWritable) {
                            try {
                                client.downloadFile(
                                    peerAddress, remote.path, local.file,
                                    expectedSha256 = remote.sha256, expectedSize = remote.size
                                )
                                downloaded++
                                totalBytes += remote.size
                                db.syncHistoryDao().upsert(
                                    SyncHistoryEntity(
                                        path = path,
                                        lastSha256 = remote.sha256,
                                        lastSyncedAt = now,
                                        isTombstone = false
                                    )
                                )
                            } catch (e: Exception) {
                                Log.e("SyncEngine", "Download update failed for ${remote.path}", e)
                            }
                        }
                        continue
                    } else if (hist != null && hist.lastSha256.equals(remote.sha256, ignoreCase = true)) {
                        // Only local changed
                        try {
                            client.uploadFile(peerAddress, local.file, local.relPath)
                            uploaded++
                            totalBytes += local.file.length()
                            db.syncHistoryDao().upsert(
                                SyncHistoryEntity(
                                    path = path,
                                    lastSha256 = local.sha256,
                                    lastSyncedAt = now,
                                    isTombstone = false
                                )
                            )
                        } catch (e: Exception) {
                            Log.e("SyncEngine", "Upload update failed for ${local.relPath}", e)
                        }
                        continue
                    }

                    // True conflict! Both changed independently
                    conflicts++
                    if (local.isWritable) {
                        val conflictFile = makeConflictFile(local.file, peerDeviceName)
                        val tempDest = File(local.file.parentFile, "${local.file.name}.part-sync-${UUID.randomUUID()}")
                        try {
                            // 1. Download to temp file first (preserving local file untouched)
                            client.downloadFile(peerAddress, remote.path, tempDest)

                            // 2. Verify download length and hash
                            val tempHash = calculateSha256(tempDest)
                            if (tempDest.length() != remote.size || !tempHash.equals(remote.sha256, ignoreCase = true)) {
                                tempDest.delete()
                                throw IllegalStateException("Downloaded conflict file failed size/checksum verification")
                            }

                            // 3. Atomically rename local file to conflict file
                            if (!local.file.renameTo(conflictFile)) {
                                tempDest.delete()
                                throw IllegalStateException("Failed to rename local file to conflict file")
                            }

                            // 4. Rename verified temp file to local path
                            if (!tempDest.renameTo(local.file)) {
                                // Rollback: restore local file from conflictFile
                                conflictFile.renameTo(local.file)
                                tempDest.delete()
                                throw IllegalStateException("Failed to move verified sync file to local destination")
                            }

                            downloaded++
                            totalBytes += remote.size
                            db.syncHistoryDao().upsert(
                                SyncHistoryEntity(
                                    path = path,
                                    lastSha256 = remote.sha256,
                                    lastSyncedAt = now,
                                    isTombstone = false
                                )
                            )
                        } catch (e: Exception) {
                            tempDest.delete()
                            Log.e("SyncEngine", "Conflict resolution failed for ${remote.path}", e)
                        }
                    }
                }
            }

            onProgress("Sync complete!", 1.0f)
            SyncResult(downloaded = downloaded, uploaded = uploaded, conflicts = conflicts, totalBytes = totalBytes)
        } catch (e: Exception) {
            Log.e("SyncEngine", "Sync error", e)
            SyncResult(error = e.message)
        }
    }

    suspend fun previewSync(peerAddress: String): SyncPreview = withContext(Dispatchers.IO) {
        val db = NasApplication.instance.database
        val sharedFolders = db.sharedFolderDao().getEnabled()
        if (sharedFolders.isEmpty()) {
            return@withContext SyncPreview(emptyList(), "", canProceed = false)
        }

        val localManifest = mutableMapOf<String, LocalSyncFile>()
        for (folder in sharedFolders) {
            val baseDir = File(folder.path)
            if (!baseDir.exists() || !baseDir.isDirectory) continue
            scanLocalDirectory(folder.label, baseDir, baseDir, folder.acl == "READWRITE", localManifest)
        }

        val remoteEntries = try {
            client.getSyncManifest(peerAddress, "/")
        } catch (e: Exception) {
            return@withContext SyncPreview(emptyList(), "", canProceed = false)
        }

        val remoteManifest = remoteEntries.associateBy { it.path }
        val history = db.syncHistoryDao().getAll().associateBy { it.path }

        // Compute manifest hash
        val sortedRemote = remoteEntries.sortedBy { it.path }
        val manifestDigest = MessageDigest.getInstance("SHA-256")
        for (entry in sortedRemote) {
            manifestDigest.update("${entry.path}:${entry.sha256}:${entry.size}".toByteArray(Charsets.UTF_8))
        }
        val manifestHash = manifestDigest.digest().joinToString("") { "%02x".format(it) }

        val items = mutableListOf<SyncPreviewItem>()
        val allPaths = (localManifest.keys + remoteManifest.keys).toList().sorted()

        for (path in allPaths) {
            val local = localManifest[path]
            val remote = remoteManifest[path]
            val hist = history[path]

            if (local == null && remote != null) {
                if (hist != null && (hist.isTombstone || hist.lastSha256.equals(remote.sha256, ignoreCase = true))) {
                    items.add(SyncPreviewItem(path, "ignore", "Deleted locally; tombstone active", remote.size))
                } else {
                    items.add(SyncPreviewItem(path, "download", "New file on remote peer", remote.size))
                }
            } else if (local != null && remote == null) {
                if (hist != null && (hist.isTombstone || hist.lastSha256.equals(local.sha256, ignoreCase = true))) {
                    items.add(SyncPreviewItem(path, "delete", "Deleted on remote peer; will remove local copy", local.file.length()))
                } else {
                    items.add(SyncPreviewItem(path, "upload", "New file created locally", local.file.length()))
                }
            } else if (local != null && remote != null) {
                if (local.sha256.equals(remote.sha256, ignoreCase = true)) {
                    // Up to date
                } else {
                    val localMatchesHist = hist != null && hist.lastSha256.equals(local.sha256, ignoreCase = true)
                    val remoteMatchesHist = hist != null && hist.lastSha256.equals(remote.sha256, ignoreCase = true)

                    if (localMatchesHist && !remoteMatchesHist) {
                        items.add(SyncPreviewItem(path, "download", "Modified remotely since last sync", remote.size))
                    } else if (!localMatchesHist && remoteMatchesHist) {
                        items.add(SyncPreviewItem(path, "upload", "Modified locally since last sync", local.file.length()))
                    } else {
                        items.add(SyncPreviewItem(path, "conflict", "Modified concurrently on both sides. Both versions will be preserved.", remote.size))
                    }
                }
            }
        }

        SyncPreview(items, manifestHash, canProceed = true)
    }

    companion object {
        private val ignoredDirs = setOf(
            ".git", "node_modules", "build", "target", ".gradle", ".idea", ".vscode",
            "dist", "__pycache__", ".cache", ".thumbnails", ".trash", "\$recycle.bin", ".vercel"
        )
        private val ignoredFiles = setOf(".ds_store", "thumbs.db", "desktop.ini")

        fun isIgnoredDir(name: String): Boolean = ignoredDirs.contains(name.lowercase())
        fun isIgnoredFile(name: String): Boolean =
            ignoredFiles.contains(name.lowercase()) || name.endsWith(".tmp", true) || name.endsWith(".part", true)

        fun makeConflictFile(file: File, deviceId: String): File {
            val parent = file.parentFile ?: File(".")
            val nameWithoutExt = file.nameWithoutExtension
            val ext = file.extension
            val ts = System.currentTimeMillis() / 1000L
            val cleanDeviceId = deviceId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").ifBlank { "peer" }
            val newName = if (ext.isNotEmpty()) "$nameWithoutExt.conflict-$cleanDeviceId-$ts.$ext" else "$nameWithoutExt.conflict-$cleanDeviceId-$ts"
            return PathSecurity.sanitizePath(parent, newName)
        }

        fun calculateSha256(file: File): String {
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
    }

    private fun scanLocalDirectory(
        folderLabel: String,
        baseDir: File,
        dir: File,
        isWritable: Boolean,
        manifest: MutableMap<String, LocalSyncFile>
    ) {
        val files = dir.listFiles() ?: return
        for (file in files) {
            val fileName = file.name
            if (file.isDirectory) {
                if (isIgnoredDir(fileName)) continue
                scanLocalDirectory(folderLabel, baseDir, file, isWritable, manifest)
            } else if (file.isFile) {
                if (isIgnoredFile(fileName)) continue
                val relFromBase = file.relativeTo(baseDir).path.replace('\\', '/')
                val virtualPath = "$folderLabel/$relFromBase"
                val hash = calculateSha256(file)
                manifest[virtualPath] = LocalSyncFile(
                    relPath = virtualPath,
                    file = file,
                    sha256 = hash,
                    isWritable = isWritable
                )
            }
        }
    }

    private fun resolveLocalDestination(virtualPath: String, sharedFolders: List<SharedFolderEntity>): File? {
        val target = PathSecurity.resolveSafePath(sharedFolders, virtualPath, requireWrite = true)
        target?.parentFile?.mkdirs()
        return target
    }
}

data class LocalSyncFile(
    val relPath: String,
    val file: File,
    val sha256: String,
    val isWritable: Boolean
)
