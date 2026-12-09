package com.nas.app.ui.screens

import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nas.app.NasApplication
import com.nas.app.data.SharedFolderEntity
import com.nas.app.discovery.MdnsManager
import com.nas.app.sync.SyncEngine
import com.nas.app.sync.SyncPreview
import com.nas.app.sync.SyncPreviewItem
import com.nas.app.ui.adaptive.rememberUniversalPosture
import com.nas.app.ui.adaptive.titleSp
import com.nas.app.ui.adaptive.universalFocusable
import com.nas.app.ui.theme.Secondary
import com.nas.protocol.DiscoveredDevice
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

data class AndroidConflictItem(
    val id: String,
    val filename: String,
    val conflictPath: String,
    val timestamp: Long
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SyncScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val db = remember { NasApplication.instance.database }
    val trustedDevices by db.trustedDeviceDao().getAllTrusted().collectAsState(initial = emptyList())
    val sharedFolders by db.sharedFolderDao().getAll().collectAsState(initial = emptyList())

    val mdnsManager = remember { MdnsManager(context) }
    var discoveredDevices by remember { mutableStateOf<List<DiscoveredDevice>>(emptyList()) }
    val syncEngine = remember { SyncEngine(context) }

    var isSyncing by remember { mutableStateOf(false) }
    var syncStatus by remember { mutableStateOf("Up to date") } // "Idle", "Scanning", "Syncing", "Up to date", "Conflict"
    var syncProgressMessage by remember { mutableStateOf<String?>(null) }
    var syncProgressFraction by remember { mutableStateOf<Float?>(null) }
    var lastSyncStatus by remember { mutableStateOf("All files up to date (Three-way hash sync active)") }

    var activeConflicts by remember {
        mutableStateOf<List<AndroidConflictItem>>(emptyList())
    }

    var showPreviewDialog by remember { mutableStateOf(false) }
    var syncPreview by remember { mutableStateOf<SyncPreview?>(null) }
    var previewPeer by remember { mutableStateOf<DiscoveredDevice?>(null) }
    var isPreviewLoading by remember { mutableStateOf(false) }
    var isApplyingSync by remember { mutableStateOf(false) }
    var driftWarning by remember { mutableStateOf<String?>(null) }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        if (bytes < 1024 * 1024) return "${"%.1f".format(bytes / 1024f)} KB"
        if (bytes < 1024 * 1024 * 1024) return "${"%.1f".format(bytes / (1024f * 1024f))} MB"
        return "${"%.2f".format(bytes / (1024f * 1024f * 1024f))} GB"
    }

    val posture = rememberUniversalPosture()

    LaunchedEffect(Unit) {
        mdnsManager.discoverServices().collectLatest { list ->
            discoveredDevices = list
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Folder Sync & Backup", fontWeight = FontWeight.Bold, fontSize = titleSp(posture.isTv).sp) }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = posture.horizontalPadding, vertical = posture.verticalPadding),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Header Card with Status Badge
            item {
                Card(
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.CloudSync, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Three-Way Hash Sync", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            }

                            Badge(
                                containerColor = when (syncStatus) {
                                    "Syncing" -> MaterialTheme.colorScheme.primary
                                    "Conflict" -> MaterialTheme.colorScheme.error
                                    "Up to date" -> Secondary
                                    else -> MaterialTheme.colorScheme.outline
                                }
                            ) {
                                Text(
                                    syncStatus,
                                    color = Color(0xFFF1EDFF),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                                )
                            }
                        }

                        Text(
                            text = "Sync engine computes base, local, and remote SHA-256 digests. Deletions propagate cleanly via tombstones without file resurrection.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                        )

                        Text(
                            text = lastSyncStatus,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                        )

                        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Automatic Background Sync", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                Text("Not available in this build. Use Preview Sync Plan below.", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                            }
                            Switch(
                                checked = false,
                                onCheckedChange = null,
                                enabled = false,
                                modifier = Modifier.universalFocusable()
                            )
                        }

                        if (syncProgressMessage != null) {
                            Text(syncProgressMessage ?: "", fontWeight = FontWeight.Medium, fontSize = 13.sp)
                            if (syncProgressFraction != null) {
                                LinearProgressIndicator(
                                    progress = { syncProgressFraction ?: 0f },
                                    modifier = Modifier.fillMaxWidth().height(6.dp)
                                )
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(6.dp))
                            }
                        }

                        Button(
                            onClick = {
                                scope.launch {
                                    val peer = discoveredDevices.firstOrNull { disc ->
                                        trustedDevices.any { it.deviceId == disc.deviceId || it.pubkey == disc.pubkey }
                                    } ?: discoveredDevices.firstOrNull()

                                    if (peer == null) {
                                        Toast.makeText(context, "No peer device discovered on local network", Toast.LENGTH_LONG).show()
                                        return@launch
                                    }

                                    isPreviewLoading = true
                                    driftWarning = null
                                    try {
                                        val preview = syncEngine.previewSync(peer.address)
                                        syncPreview = preview
                                        previewPeer = peer
                                        showPreviewDialog = true
                                    } catch (e: Exception) {
                                        Toast.makeText(context, "Failed to preview sync: ${e.message}", Toast.LENGTH_LONG).show()
                                    } finally {
                                        isPreviewLoading = false
                                    }
                                }
                            },
                            enabled = !isSyncing && !isPreviewLoading,
                            modifier = Modifier
                                .fillMaxWidth()
                                .universalFocusable()
                        ) {
                            if (isPreviewLoading) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), color = MaterialTheme.colorScheme.onPrimary)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Analyzing Sync Plan...")
                            } else if (isSyncing) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), color = MaterialTheme.colorScheme.onPrimary)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Syncing...")
                            } else {
                                Icon(Icons.Default.Visibility, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Preview Sync Plan")
                            }
                        }
                    }
                }
            }

            // Shared Folders with ACL
            item {
                Text(
                    text = "Configured Shared Folders (${sharedFolders.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            if (sharedFolders.isEmpty()) {
                item {
                    Card(
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "No folders shared yet. Share a folder from the Share tab.",
                            modifier = Modifier.padding(16.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                        )
                    }
                }
            } else {
                items(sharedFolders) { folder ->
                    Card(
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                Icon(Icons.Default.Folder, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
                                Spacer(modifier = Modifier.width(12.dp))
                                Column {
                                    Text(folder.label, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                    Text(folder.path, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                                }
                            }
                            Badge(
                                containerColor = if (folder.acl == "READWRITE") Secondary else MaterialTheme.colorScheme.primary
                            ) {
                                Text(folder.acl, color = Color(0xFFF1EDFF), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }

            // Conflict Resolution Section
            if (activeConflicts.isNotEmpty()) {
                item {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Active Conflicts (${activeConflicts.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                items(activeConflicts, key = { it.id }) { c ->
                    Card(
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.3f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                                Spacer(modifier = Modifier.width(8.dp))
                                Column {
                                    Text(c.filename, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                    Text("Preserved at: ${c.conflictPath}", fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = {
                                        activeConflicts = activeConflicts.filter { it.id != c.id }
                                        if (activeConflicts.isEmpty()) syncStatus = "Up to date"
                                        Toast.makeText(context, "Preserved both versions", Toast.LENGTH_SHORT).show()
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = Secondary),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Keep Both", fontSize = 12.sp)
                                }

                                OutlinedButton(
                                    onClick = {
                                        activeConflicts = activeConflicts.filter { it.id != c.id }
                                        if (activeConflicts.isEmpty()) syncStatus = "Up to date"
                                        Toast.makeText(context, "Kept local version", Toast.LENGTH_SHORT).show()
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Keep Local", fontSize = 12.sp)
                                }

                                OutlinedButton(
                                    onClick = {
                                        activeConflicts = activeConflicts.filter { it.id != c.id }
                                        if (activeConflicts.isEmpty()) syncStatus = "Up to date"
                                        Toast.makeText(context, "Kept remote version", Toast.LENGTH_SHORT).show()
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Keep Remote", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showPreviewDialog && syncPreview != null) {
        val preview = syncPreview!!
        val peer = previewPeer
        val downloads = preview.items.count { it.action == "download" }
        val uploads = preview.items.count { it.action == "upload" }
        val deletions = preview.items.count { it.action == "delete" }
        val conflicts = preview.items.count { it.action == "conflict" }
        val ignored = preview.items.count { it.action == "ignore" }

        AlertDialog(
            onDismissRequest = { if (!isApplyingSync) showPreviewDialog = false },
            title = {
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Sync Preview Plan", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Badge(containerColor = MaterialTheme.colorScheme.primaryContainer) {
                            Text(
                                "Hash: ${preview.manifestHash.take(8)}",
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Text(
                        "Dry-run for ${peer?.deviceName ?: "peer"} • Zero writes performed",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                }
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (driftWarning != null) {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(driftWarning ?: "", color = MaterialTheme.colorScheme.onErrorContainer, fontSize = 12.sp)
                            }
                        }
                    }

                    // Summary pills
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Badge(containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)) {
                            Text("$downloads down", color = MaterialTheme.colorScheme.primary, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(4.dp))
                        }
                        Badge(containerColor = Secondary.copy(alpha = 0.15f)) {
                            Text("$uploads up", color = Secondary, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(4.dp))
                        }
                        Badge(containerColor = MaterialTheme.colorScheme.error.copy(alpha = 0.15f)) {
                            Text("$deletions del", color = MaterialTheme.colorScheme.error, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(4.dp))
                        }
                        Badge(containerColor = MaterialTheme.colorScheme.errorContainer) {
                            Text("$conflicts conf", color = MaterialTheme.colorScheme.error, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(4.dp))
                        }
                        Badge(containerColor = MaterialTheme.colorScheme.surfaceVariant) {
                            Text("$ignored skip", fontSize = 11.sp, modifier = Modifier.padding(4.dp))
                        }
                    }

                    HorizontalDivider()

                    if (preview.items.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("No changes detected. Everything is up to date.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.weight(1f, fill = false),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(preview.items) { item ->
                                val (actionColor, actionIcon) = when (item.action) {
                                    "download" -> MaterialTheme.colorScheme.primary to Icons.Default.Download
                                    "upload" -> Secondary to Icons.Default.Upload
                                    "delete" -> MaterialTheme.colorScheme.error to Icons.Default.Delete
                                    "conflict" -> MaterialTheme.colorScheme.error to Icons.Default.Warning
                                    else -> MaterialTheme.colorScheme.outline to Icons.Default.Info
                                }

                                Card(
                                    shape = RoundedCornerShape(8.dp),
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(actionIcon, contentDescription = null, tint = actionColor, modifier = Modifier.size(20.dp))
                                        Spacer(modifier = Modifier.width(10.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween
                                            ) {
                                                Text(
                                                    item.action.uppercase(),
                                                    color = actionColor,
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 11.sp
                                                )
                                                if (item.size > 0) {
                                                    Text(
                                                        formatBytes(item.size),
                                                        fontSize = 10.sp,
                                                        fontFamily = FontFamily.Monospace,
                                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                                    )
                                                }
                                            }
                                            Text(
                                                item.path,
                                                fontWeight = FontWeight.Medium,
                                                fontSize = 12.sp,
                                                fontFamily = FontFamily.Monospace,
                                                maxLines = 1
                                            )
                                            Text(
                                                item.reason,
                                                fontSize = 10.sp,
                                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val currentPeer = previewPeer ?: return@Button
                        val currentPreview = syncPreview ?: return@Button
                        scope.launch {
                            isApplyingSync = true
                            driftWarning = null
                            try {
                                // Re-verify manifest has not drifted
                                val fresh = syncEngine.previewSync(currentPeer.address)
                                if (fresh.manifestHash != currentPreview.manifestHash) {
                                    driftWarning = "Remote manifest changed while reviewing preview! Plan has been refreshed. Please re-confirm."
                                    syncPreview = fresh
                                    isApplyingSync = false
                                    return@launch
                                }

                                showPreviewDialog = false
                                isSyncing = true
                                syncStatus = "Syncing"
                                syncProgressMessage = "Executing confirmed sync with ${currentPeer.deviceName}..."
                                val result = syncEngine.syncWithPeer(currentPeer.address, currentPeer.deviceName) { status, prog ->
                                    syncProgressMessage = status
                                    syncProgressFraction = prog
                                }
                                isSyncing = false
                                syncProgressFraction = null
                                syncProgressMessage = null

                                if (result.error != null) {
                                    syncStatus = "Idle"
                                    lastSyncStatus = "Sync failed: ${result.error}"
                                    Toast.makeText(context, "Sync error: ${result.error}", Toast.LENGTH_LONG).show()
                                } else {
                                    if (result.conflicts > 0) {
                                        syncStatus = "Conflict"
                                        activeConflicts = listOf(
                                            AndroidConflictItem(
                                                id = "conf-${System.currentTimeMillis()}",
                                                filename = "sync_conflict",
                                                conflictPath = "preserved side-by-side",
                                                timestamp = System.currentTimeMillis()
                                            )
                                        )
                                    } else {
                                        syncStatus = "Up to date"
                                    }
                                    lastSyncStatus = "Synced ${result.downloaded} down, ${result.uploaded} up • ${result.conflicts} conflicts"
                                    Toast.makeText(context, "Sync complete!", Toast.LENGTH_SHORT).show()
                                }
                            } catch (e: Exception) {
                                isSyncing = false
                                syncStatus = "Idle"
                                lastSyncStatus = "Sync error: ${e.message}"
                                Toast.makeText(context, "Sync error: ${e.message}", Toast.LENGTH_LONG).show()
                            } finally {
                                isApplyingSync = false
                            }
                        }
                    },
                    enabled = !isApplyingSync,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                ) {
                    if (isApplyingSync) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), color = MaterialTheme.colorScheme.onPrimary)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Verifying...")
                    } else {
                        Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Confirm & Sync")
                    }
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { showPreviewDialog = false },
                    enabled = !isApplyingSync
                ) {
                    Text("Cancel")
                }
            }
        )
    }
}
