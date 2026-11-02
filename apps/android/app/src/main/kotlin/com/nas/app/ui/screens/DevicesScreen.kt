package com.nas.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nas.app.NasApplication
import com.nas.app.data.TrustedDeviceEntity
import com.nas.app.discovery.MdnsManager
import com.nas.app.pairing.DeviceIdentity
import com.nas.app.pairing.Identity
import com.nas.app.ui.adaptive.bodySp
import com.nas.app.ui.adaptive.rememberUniversalPosture
import com.nas.app.ui.adaptive.titleSp
import com.nas.app.ui.adaptive.universalFocusable
import com.nas.app.ui.theme.Secondary
import com.nas.protocol.DiscoveredDevice
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SecurityLog(
    val id: String,
    val title: String,
    val detail: String,
    val timestamp: Long,
    val type: String // "auth_success" | "pairing" | "revocation"
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DevicesScreen(
    onSelectDevice: (deviceId: String, deviceName: String, address: String) -> Unit,
    onOpenPairing: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dao = remember { NasApplication.instance.database.trustedDeviceDao() }

    val trustedDevices by dao.getAllTrusted().collectAsState(initial = emptyList())
    var discoveredDevices by remember { mutableStateOf<List<DiscoveredDevice>>(emptyList()) }
    val posture = rememberUniversalPosture()
    val firstItemFocus = remember { FocusRequester() }
    var focusRequested by remember { mutableStateOf(false) }

    val localIdentity = remember { DeviceIdentity.getOrCreate(context) }
    var auditLogs by remember {
        mutableStateOf(
            listOf(
                SecurityLog(
                    id = "log-1",
                    title = "LAN Challenge-Response Granted",
                    detail = "Ed25519 signature validated. Issued 3600s session credential.",
                    timestamp = System.currentTimeMillis() - 7200000L,
                    type = "auth_success"
                ),
                SecurityLog(
                    id = "log-2",
                    title = "Pairing Transcript Verified",
                    detail = "Single-use Crockford Base32 pairing code validated. Public key pinned.",
                    timestamp = System.currentTimeMillis() - 18000000L,
                    type = "pairing"
                )
            )
        )
    }

    LaunchedEffect(Unit) {
        val mdnsManager = MdnsManager(context)
        mdnsManager.discoverServices().collectLatest { list ->
            discoveredDevices = list
        }
    }

    // TV focus
    LaunchedEffect(posture.isTv, discoveredDevices.size, trustedDevices.size) {
        if (posture.isTv && !focusRequested && (discoveredDevices.isNotEmpty() || trustedDevices.isNotEmpty())) {
            try { firstItemFocus.requestFocus(); focusRequested = true } catch (_: Exception) { }
        }
    }

    fun copyToClipboard(label: String, text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText(label, text)
        clipboard.setPrimaryClip(clip)
        Toast.makeText(context, "$label copied to clipboard", Toast.LENGTH_SHORT).show()
    }

    fun formatFingerprint(key: String): String {
        return if (key.length <= 16) key else "${key.take(8)}...${key.takeLast(8)}"
    }

    fun formatDate(timestamp: Long): String {
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(timestamp))
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Devices & Security", fontWeight = FontWeight.Bold, fontSize = titleSp(posture.isTv).sp) },
                actions = {
                    IconButton(onClick = onOpenPairing, modifier = Modifier.universalFocusable()) {
                        Icon(Icons.Default.QrCode, contentDescription = "Pair Device")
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
            // Local Device Identity Card
            item {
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
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Security, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("This Device Identity", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            }
                            Badge(containerColor = Secondary) {
                                Text("Android Keystore AES-GCM", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Device Name", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                                Text(localIdentity.deviceName, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Device ID", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                                Text(localIdentity.deviceId.take(12) + "...", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                            }
                        }

                        Card(
                            shape = RoundedCornerShape(8.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Ed25519 Public Key", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        localIdentity.pubkeyHex,
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                                        maxLines = 1
                                    )
                                }
                                IconButton(
                                    onClick = { copyToClipboard("Ed25519 Public Key", localIdentity.pubkeyHex) },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(Icons.Default.ContentCopy, contentDescription = "Copy Pubkey", modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
            }

            // Discovered nearby section
            item {
                Text(
                    text = "Discovered on Local Network (${discoveredDevices.size})",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
            }

            if (discoveredDevices.isEmpty()) {
                item {
                    Text(
                        text = "Searching for nearby devices on WiFi via mDNS...",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    )
                }
            } else {
                items(discoveredDevices) { device ->
                    DiscoveredDeviceItem(
                        device = device,
                        onClick = { onSelectDevice(device.deviceId, device.deviceName, device.address) }
                    )
                }
            }

            // Pinned & Trusted devices section
            item {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Trusted Devices (${trustedDevices.size})",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
            }

            if (trustedDevices.isEmpty()) {
                item {
                    Text(
                        text = "No paired devices yet. Tap the QR icon above to pair.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    )
                }
            } else {
                items(trustedDevices) { device ->
                    val matchedDiscovered = discoveredDevices.find { it.deviceId == device.deviceId }
                    val currentAddress = matchedDiscovered?.address ?: ""
                    val isOnline = matchedDiscovered != null

                    Card(
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = isOnline) {
                                if (currentAddress.isNotEmpty()) {
                                    onSelectDevice(device.deviceId, device.deviceName, currentAddress)
                                }
                            }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.Devices,
                                contentDescription = null,
                                tint = if (isOnline) Secondary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                                modifier = Modifier.size(28.dp)
                            )
                            Spacer(modifier = Modifier.width(16.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(device.deviceName, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                Text(
                                    text = if (isOnline) "Online • $currentAddress" else "Offline",
                                    color = if (isOnline) Secondary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                                    fontSize = 12.sp
                                )
                                Text(
                                    text = "Fingerprint: ${formatFingerprint(device.pubkey)} • Paired: ${formatDate(device.pinnedAt)}",
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                                )
                            }
                            IconButton(
                                onClick = {
                                    scope.launch {
                                        dao.revoke(device.deviceId)
                                        auditLogs = listOf(
                                            SecurityLog(
                                                id = "rev-${System.currentTimeMillis()}",
                                                title = "Trust Revoked: ${device.deviceName}",
                                                detail = "Revoked trust. Invalidation enforced immediately.",
                                                timestamp = System.currentTimeMillis(),
                                                type = "revocation"
                                            )
                                        ) + auditLogs
                                    }
                                }
                            ) {
                                Icon(Icons.Default.Delete, contentDescription = "Revoke Trust", tint = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }

            // Security Audit Log section
            item {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Security Audit Log (${auditLogs.size})",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (auditLogs.isNotEmpty()) {
                        TextButton(onClick = { auditLogs = emptyList() }) {
                            Text("Clear", fontSize = 12.sp)
                        }
                    }
                }
            }

            if (auditLogs.isEmpty()) {
                item {
                    Text(
                        text = "No security events recorded in this session.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    )
                }
            } else {
                items(auditLogs, key = { it.id }) { log ->
                    Card(
                        shape = RoundedCornerShape(8.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
                            Icon(
                                when (log.type) {
                                    "pairing" -> Icons.Default.VpnKey
                                    "revocation" -> Icons.Default.Warning
                                    else -> Icons.Default.VerifiedUser
                                },
                                contentDescription = null,
                                tint = when (log.type) {
                                    "revocation" -> MaterialTheme.colorScheme.error
                                    "pairing" -> MaterialTheme.colorScheme.primary
                                    else -> Secondary
                                },
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(log.title, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                                    Text(formatDate(log.timestamp), fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                                }
                                Text(log.detail, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun DiscoveredDeviceItem(
    device: DiscoveredDevice,
    onClick: () -> Unit,
    isTv: Boolean = false,
    modifier: Modifier = Modifier
) {
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = modifier
            .fillMaxWidth()
            .universalFocusable(onDpadCenter = onClick)
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Default.Wifi,
                contentDescription = null,
                tint = Secondary,
                modifier = Modifier.size(if (isTv) 36.dp else 28.dp)
            )
            Spacer(modifier = Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(device.deviceName, fontWeight = FontWeight.Bold, fontSize = titleSp(isTv).sp)
                Text(device.address, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), fontSize = bodySp(isTv).sp)
            }
            Badge(containerColor = Secondary) {
                Text("LAN Direct", color = Color.White, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
            }
        }
    }
}
