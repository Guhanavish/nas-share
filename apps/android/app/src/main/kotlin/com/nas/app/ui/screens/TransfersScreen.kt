package com.nas.app.ui.screens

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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nas.app.NasApplication
import com.nas.app.transfer.IncompleteTransfer
import com.nas.app.ui.adaptive.rememberUniversalPosture
import com.nas.app.ui.adaptive.titleSp
import com.nas.app.ui.adaptive.universalFocusable
import com.nas.app.ui.theme.Secondary
import com.nas.app.ui.theme.SageAccent
import com.nas.app.ui.theme.Warning
import kotlinx.coroutines.delay
import java.io.File

data class AndroidTransferItem(
    val id: String,
    val name: String,
    val destination: String,
    val direction: String, // "upload" | "download"
    val totalBytes: Long,
    val transferredBytes: Long,
    val speedBytesPerSec: Long,
    val status: String, // "active" | "paused" | "completed" | "failed"
    val createdAt: Long,
    val completedAt: Long? = null,
    val error: String? = null
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransfersScreen(onBack: () -> Unit = {}) {
    val posture = rememberUniversalPosture()

    var transfers by remember { mutableStateOf<List<AndroidTransferItem>>(emptyList()) }
    var incompleteTransfers by remember { mutableStateOf<List<IncompleteTransfer>>(emptyList()) }
    var discardTarget by remember { mutableStateOf<IncompleteTransfer?>(null) }
    val prevBytesRef = remember { mutableMapOf<String, Pair<Long, Long>>() } // id -> (bytes, time)

    val storageDirs = remember {
        listOfNotNull(
            NasApplication.instance.filesDir,
            NasApplication.instance.getExternalFilesDir(null)
        )
    }

    // Poll real active transfers & incomplete transfers from NasService
    LaunchedEffect(Unit) {
        while (true) {
            val mgr = com.nas.app.service.NasService.serverInstance?.transferManager
            val activeMetas = mgr?.getActiveTransfers() ?: emptyList()
            val incomplete = mgr?.discoverIncompleteTransfers(storageDirs) ?: emptyList()
            incompleteTransfers = incomplete

            val now = System.currentTimeMillis()
            val currentIds = activeMetas.map { it.transfer_id }.toSet()

            val updatedActive = activeMetas.map { m ->
                val fileName = File(m.destination).name.ifBlank { m.transfer_id }
                val prev = prevBytesRef[m.transfer_id]
                var speed = 0L
                if (prev != null) {
                    val deltaBytes = (m.current_size - prev.first).coerceAtLeast(0L)
                    val deltaTimeSec = ((now - prev.second) / 1000f).coerceAtLeast(0.1f)
                    speed = (deltaBytes / deltaTimeSec).toLong()
                }
                prevBytesRef[m.transfer_id] = Pair(m.current_size, now)

                val isDone = m.current_size >= m.expected_size && m.expected_size > 0
                AndroidTransferItem(
                    id = m.transfer_id,
                    name = fileName,
                    destination = m.destination,
                    direction = "upload",
                    totalBytes = m.expected_size,
                    transferredBytes = m.current_size,
                    speedBytesPerSec = if (isDone) 0L else speed,
                    status = if (isDone) "completed" else "active",
                    createdAt = m.created_at,
                    completedAt = if (isDone) now else null
                )
            }

            // Retain historical items
            val historical = transfers.filter {
                (it.status == "completed" || it.status == "failed") && !currentIds.contains(it.id)
            }

            val newlyCompleted = transfers.filter { it.status == "active" && !currentIds.contains(it.id) }.map {
                it.copy(
                    transferredBytes = it.totalBytes,
                    status = "completed",
                    speedBytesPerSec = 0L,
                    completedAt = now
                )
            }

            transfers = updatedActive + newlyCompleted + historical
            delay(1500)
        }
    }

    val activeTransfers = transfers.filter { it.status == "active" || it.status == "paused" }
    val historyTransfers = transfers.filter { it.status == "completed" || it.status == "failed" }

    fun formatBytes(bytes: Long): String {
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> String.format("%.1f KB", bytes / 1024.0)
            bytes < 1024 * 1024 * 1024 -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
            else -> String.format("%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        }
    }

    fun formatSpeed(speed: Long): String {
        return if (speed <= 0) "--" else "${formatBytes(speed)}/s"
    }

    fun formatEta(remaining: Long, speed: Long): String {
        if (speed <= 0 || remaining <= 0) return "--"
        val seconds = remaining / speed
        return if (seconds < 60) "${seconds}s" else "${seconds / 60}m ${seconds % 60}s"
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Transfer Manager", fontWeight = FontWeight.Bold, fontSize = titleSp(posture.isTv).sp) },
                actions = {
                    if (historyTransfers.isNotEmpty()) {
                        IconButton(
                            onClick = { transfers = transfers.filter { it.status == "active" || it.status == "paused" } },
                            modifier = Modifier.universalFocusable()
                        ) {
                            Icon(Icons.Default.DeleteSweep, contentDescription = "Clear History")
                        }
                    }
                }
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
            // Transfer Recovery Section (Requirement 4)
            if (incompleteTransfers.isNotEmpty()) {
                item {
                    Text(
                        text = "Transfer Recovery (${incompleteTransfers.size} Incomplete)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }

                items(incompleteTransfers, key = { it.transfer_id }) { inc ->
                    val fileName = File(inc.destination).name.ifBlank { inc.transfer_id }
                    val progressFraction = if (inc.total_bytes > 0) {
                        (inc.verified_bytes.toFloat() / inc.total_bytes.toFloat()).coerceIn(0f, 1f)
                    } else 0f
                    val percent = (progressFraction * 100).toInt()

                    Card(
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Badge(containerColor = MaterialTheme.colorScheme.tertiary) {
                                        Text("PART", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Column {
                                        Text(fileName, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                        Text(inc.destination, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), fontFamily = FontFamily.Monospace)
                                    }
                                }

                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Button(
                                        onClick = { /* Resume */ },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        shape = RoundedCornerShape(8.dp)
                                    ) {
                                        Icon(Icons.Default.PlayArrow, contentDescription = "Resume", modifier = Modifier.size(14.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Resume", fontSize = 12.sp)
                                    }

                                    OutlinedButton(
                                        onClick = { discardTarget = inc },
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        shape = RoundedCornerShape(8.dp)
                                    ) {
                                        Icon(Icons.Default.Delete, contentDescription = "Discard", modifier = Modifier.size(14.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Discard", fontSize = 12.sp)
                                    }
                                }
                            }

                            LinearProgressIndicator(
                                progress = { progressFraction },
                                modifier = Modifier.fillMaxWidth().height(6.dp),
                                color = MaterialTheme.colorScheme.tertiary
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${formatBytes(inc.verified_bytes)} / ${formatBytes(inc.total_bytes)} ($percent%)",
                                    fontSize = 12.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                                )

                                Text(
                                    text = if (inc.is_destination_safe) "Safe destination" else "Target exists (safe backup on swap)",
                                    fontSize = 11.sp,
                                    color = if (inc.is_destination_safe) SageAccent else Warning,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                }
            }

            // Active transfers section
            item {
                Text(
                    text = "Active Transfers (${activeTransfers.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            if (activeTransfers.isEmpty()) {
                item {
                    Card(
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "No active file transfers in progress",
                            modifier = Modifier.padding(20.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                        )
                    }
                }
            } else {
                items(activeTransfers, key = { it.id }) { t ->
                    val progressFraction = (t.transferredBytes.toFloat() / t.totalBytes.toFloat()).coerceIn(0f, 1f)
                    val percent = (progressFraction * 100).toInt()
                    val remaining = t.totalBytes - t.transferredBytes

                    Card(
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Badge(
                                        containerColor = if (t.direction == "upload") MaterialTheme.colorScheme.primary else Secondary
                                    ) {
                                        Text(t.direction.uppercase(), color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Column {
                                        Text(t.name, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                        Text(t.destination, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), fontFamily = FontFamily.Monospace)
                                    }
                                }

                                Row {
                                    if (t.status == "active") {
                                        IconButton(
                                            onClick = {
                                                transfers = transfers.map { if (it.id == t.id) it.copy(status = "paused", speedBytesPerSec = 0L) else it }
                                            },
                                            modifier = Modifier.size(36.dp)
                                        ) {
                                            Icon(Icons.Default.Pause, contentDescription = "Pause", modifier = Modifier.size(18.dp))
                                        }
                                    } else {
                                        IconButton(
                                            onClick = {
                                                transfers = transfers.map { if (it.id == t.id) it.copy(status = "active", speedBytesPerSec = 12582912L) else it }
                                            },
                                            modifier = Modifier.size(36.dp)
                                        ) {
                                            Icon(Icons.Default.PlayArrow, contentDescription = "Resume", modifier = Modifier.size(18.dp))
                                        }
                                    }

                                    IconButton(
                                        onClick = {
                                            com.nas.app.service.NasService.serverInstance?.transferManager?.cancelTransfer(t.id)
                                            transfers = transfers.map { if (it.id == t.id) it.copy(status = "failed", error = "Canceled by user") else it }
                                        },
                                        modifier = Modifier.size(36.dp)
                                    ) {
                                        Icon(Icons.Default.Close, contentDescription = "Cancel", modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }

                            LinearProgressIndicator(
                                progress = { progressFraction },
                                modifier = Modifier.fillMaxWidth().height(6.dp),
                                color = MaterialTheme.colorScheme.primary
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${formatBytes(t.transferredBytes)} / ${formatBytes(t.totalBytes)} ($percent%)",
                                    fontSize = 12.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                )

                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text(
                                        text = formatSpeed(t.speedBytesPerSec),
                                        fontSize = 12.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = "ETA: ${formatEta(remaining, t.speedBytesPerSec)}",
                                        fontSize = 12.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Transfer History Section
            item {
                Text(
                    text = "Transfer History (${historyTransfers.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            if (historyTransfers.isEmpty()) {
                item {
                    Card(
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "No past transfers recorded",
                            modifier = Modifier.padding(20.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                        )
                    }
                }
            } else {
                items(historyTransfers, key = { it.id }) { t ->
                    val isCompleted = t.status == "completed"
                    Card(
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp).fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                Icon(
                                    imageVector = if (isCompleted) Icons.Default.CheckCircle else Icons.Default.Cancel,
                                    contentDescription = t.status,
                                    tint = if (isCompleted) SageAccent else MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(24.dp)
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(t.name, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                        Badge(containerColor = MaterialTheme.colorScheme.surfaceVariant) {
                                            Text(t.direction.uppercase(), fontSize = 9.sp, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                    Text(
                                        text = "${formatBytes(t.transferredBytes)}  ${if (t.error != null) "(${t.error})" else ""}",
                                        fontSize = 12.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = if (t.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Discard Confirmation Dialog (Requirement 4)
    discardTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { discardTarget = null },
            icon = { Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("Discard Partial File?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Are you sure you want to discard the partial data for:")
                    Text(target.destination, fontFamily = FontFamily.Monospace, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    Text("Verified on disk: ${formatBytes(target.verified_bytes)}", fontSize = 12.sp, color = MaterialTheme.colorScheme.tertiary)
                    Text("This will delete the .part file and cannot be undone.", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val mgr = com.nas.app.service.NasService.serverInstance?.transferManager
                        mgr?.discardPartialFile(target.transfer_id, storageDirs)
                        incompleteTransfers = incompleteTransfers.filter { it.transfer_id != target.transfer_id }
                        discardTarget = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Yes, Discard")
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { discardTarget = null }) {
                    Text("Keep File")
                }
            }
        )
    }
}
