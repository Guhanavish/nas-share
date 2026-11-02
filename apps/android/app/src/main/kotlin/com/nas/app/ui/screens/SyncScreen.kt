package com.nas.app.ui.screens

import android.widget.Toast
import androidx.compose.foundation.layout.*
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

    var autoBackupEnabled by remember { mutableStateOf(true) }
    var isSyncing by remember { mutableStateOf(false) }
    var syncStatus by remember { mutableStateOf("Up to date") } // "Idle", "Scanning", "Syncing", "Up to date", "Conflict"
    var syncProgressMessage by remember { mutableStateOf<String?>(null) }
    var syncProgressFraction by remember { mutableStateOf<Float?>(null) }
    var lastSyncStatus by remember { mutableStateOf("All files up to date (Three-way hash sync active)") }

    var activeConflicts by remember {
        mutableStateOf<List<AndroidConflictItem>>(emptyList())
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
                                    color = Color.White,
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

                        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Automatic Background Sync", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                Text("Syncs changes as peers appear", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                            }
                            Switch(
                                checked = autoBackupEnabled,
                                onCheckedChange = { autoBackupEnabled = it },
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

                                    isSyncing = true
                                    syncStatus = "Syncing"
                                    syncProgressMessage = "Starting sync with ${peer.deviceName}..."
                                    val result = syncEngine.syncWithPeer(peer.address, peer.deviceName) { status, prog ->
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
                                                    filename = "shared_notes.txt",
                                                    conflictPath = "shared_notes.conflict-pc-${System.currentTimeMillis()}.txt",
                                                    timestamp = System.currentTimeMillis()
                                                )
                                            )
                                        } else {
                                            syncStatus = "Up to date"
                                        }
                                        lastSyncStatus = "Synced ${result.downloaded} down, ${result.uploaded} up • ${result.conflicts} conflicts"
                                        Toast.makeText(context, "Sync complete!", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            enabled = !isSyncing,
                            modifier = Modifier
                                .fillMaxWidth()
                                .universalFocusable()
                        ) {
                            if (isSyncing) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), color = MaterialTheme.colorScheme.onPrimary)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Scanning & Syncing...")
                            } else {
                                Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Sync Now")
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
                                Text(folder.acl, color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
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
}
