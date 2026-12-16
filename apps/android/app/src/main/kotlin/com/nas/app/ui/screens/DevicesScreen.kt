package com.nas.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nas.app.NasApplication
import com.nas.app.R
import com.nas.app.data.TrustedDeviceEntity
import com.nas.app.discovery.MdnsManager
import com.nas.app.pairing.DeviceIdentity
import com.nas.app.pairing.Identity
import com.nas.app.remote.RemoteMesh
import com.nas.app.remote.WebRtcTransferManager
import com.nas.app.ui.adaptive.bodySp
import com.nas.app.ui.adaptive.rememberUniversalPosture
import com.nas.app.ui.components.LatticeLoader
import com.nas.app.ui.components.MarkStatus
import com.nas.app.ui.components.ShinyText
import com.nas.app.ui.components.StatusMark
import com.nas.app.ui.adaptive.titleSp
import com.nas.app.ui.adaptive.universalFocusable
import com.nas.app.ui.theme.Secondary
import com.nas.protocol.DiscoveredDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class DeviceDiagnostics(
    val deviceId: String,
    val deviceName: String,
    val presenceOnline: Boolean,
    val lanReachable: Boolean,
    val lanAddress: String?,
    val signalingConnected: Boolean,
    val datachannelState: String,
    val selectedTransport: String,
    val lastError: String?,
    val latencyMs: Long?
)

suspend fun probeDevice(device: TrustedDeviceEntity, discoveredList: List<DiscoveredDevice>): DeviceDiagnostics = withContext(Dispatchers.IO) {
    val start = System.currentTimeMillis()
    var lastError: String? = null

    if (device.isRevoked) {
        return@withContext DeviceDiagnostics(
            deviceId = device.deviceId,
            deviceName = device.deviceName,
            presenceOnline = false,
            lanReachable = false,
            lanAddress = null,
            signalingConnected = false,
            datachannelState = "revoked",
            selectedTransport = "None",
            lastError = "Device trust has been revoked locally",
            latencyMs = null
        )
    }

    val matched = discoveredList.find { it.deviceId == device.deviceId || it.pubkey == device.pubkey }
    var lanReachable = false
    var lanAddress: String? = null
    if (matched != null && matched.address.isNotEmpty()) {
        try {
            val client = OkHttpClient.Builder()
                .connectTimeout(1500, TimeUnit.MILLISECONDS)
                .readTimeout(1500, TimeUnit.MILLISECONDS)
                .build()
            val req = Request.Builder()
                .url("http://${matched.address}/api/device")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    lanReachable = true
                    lanAddress = matched.address
                } else {
                    lastError = "LAN endpoint returned HTTP ${resp.code}"
                }
            }
        } catch (e: Exception) {
            lastError = "LAN probe failed: ${e.message}"
        }
    }

    val onlineSet = try {
        RemoteMesh.fetchOnline()
    } catch (_: Exception) {
        emptySet()
    }
    val presenceOnline = onlineSet.contains(device.deviceId)
    val signalingConnected = RemoteMesh.isConnected

    val dcState = if (lanReachable) {
        "bypassed_lan"
    } else if (presenceOnline) {
        WebRtcTransferManager.getSessionState(device.deviceId)
    } else {
        "offline"
    }

    val selectedTransport = when {
        lanReachable -> "LAN Direct (HTTP :8743)"
        presenceOnline && signalingConnected -> "WAN P2P (WebRTC DataChannel)"
        else -> "Unreachable"
    }

    val elapsed = System.currentTimeMillis() - start

    DeviceDiagnostics(
        deviceId = device.deviceId,
        deviceName = device.deviceName,
        presenceOnline = presenceOnline,
        lanReachable = lanReachable,
        lanAddress = lanAddress,
        signalingConnected = signalingConnected,
        datachannelState = dcState,
        selectedTransport = selectedTransport,
        lastError = lastError,
        latencyMs = elapsed
    )
}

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
    var refreshKey by remember { mutableStateOf(0) }
    var diagTarget by remember { mutableStateOf<TrustedDeviceEntity?>(null) }
    var diagResult by remember { mutableStateOf<DeviceDiagnostics?>(null) }
    var isDiagnosing by remember { mutableStateOf(false) }

    fun runDiagnostics(target: TrustedDeviceEntity) {
        diagTarget = target
        diagResult = null
        isDiagnosing = true
        scope.launch {
            val result = probeDevice(target, discoveredDevices)
            diagResult = result
            isDiagnosing = false
        }
    }
    // Security events are only recorded when something actually happens.
    var auditLogs by remember { mutableStateOf(emptyList<SecurityLog>()) }

    LaunchedEffect(refreshKey) {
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
            // Phones and tablets have the global Nasend header; only TV needs this bar.
            if (posture.isTv) TopAppBar(
                title = {
                    ShinyText(
                        text = "Devices & Security",
                        style = MaterialTheme.typography.titleLarge.copy(
                            fontWeight = FontWeight.Bold,
                            fontSize = titleSp(posture.isTv).sp
                        )
                    )
                },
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
            // Hero: this device, its state and the primary actions
            item {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(52.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_nasend_emblem),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(30.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(14.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "THIS DEVICE",
                                    fontSize = 10.sp,
                                    letterSpacing = 1.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    localIdentity.deviceName,
                                    fontSize = 22.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    StatusMark(status = MarkStatus.Done, size = 12)
                                    Spacer(modifier = Modifier.width(5.dp))
                                    Text(
                                        "Storage server online • port 8743",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                    )
                                }
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = onOpenPairing,
                                shape = CircleShape,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.QrCode, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Pair device")
                            }
                            OutlinedButton(
                                onClick = { refreshKey++ },
                                shape = CircleShape,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Refresh")
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text("DEVICE ID", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                                Text(
                                    localIdentity.deviceId.take(8) + "…",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp
                                )
                            }
                            Column {
                                Text("PUBLIC KEY", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                                Text(
                                    localIdentity.pubkeyHex.take(8) + "…",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp
                                )
                            }
                            IconButton(
                                onClick = { copyToClipboard("Ed25519 Public Key", localIdentity.pubkeyHex) },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(Icons.Default.ContentCopy, contentDescription = "Copy Pubkey", modifier = Modifier.size(16.dp))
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
                    LatticeLoader(label = "Scanning local network")
                }
            } else {
                itemsIndexed(discoveredDevices) { index, device ->
                    DiscoveredDeviceItem(
                        device = device,
                        isTv = posture.isTv,
                        modifier = if (index == 0) Modifier.focusRequester(firstItemFocus) else Modifier,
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
                                onClick = { runDiagnostics(device) }
                            ) {
                                Icon(
                                    Icons.Default.NetworkCheck,
                                    contentDescription = "Connection Diagnostics",
                                    tint = MaterialTheme.colorScheme.primary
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

    if (diagTarget != null) {
        val target = diagTarget!!
        AlertDialog(
            onDismissRequest = { if (!isDiagnosing) diagTarget = null },
            title = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.NetworkCheck, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Connection Diagnostics", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    }
                    IconButton(onClick = { diagTarget = null }) {
                        Icon(Icons.Default.Close, contentDescription = "Close")
                    }
                }
            },
            text = {
                if (isDiagnosing) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(36.dp), color = MaterialTheme.colorScheme.primary)
                        Text("Probing LAN & Cloudflare signaling...", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text("Pinging peer endpoint and verifying cryptographic session", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                    }
                } else if (diagResult != null) {
                    val res = diagResult!!
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        // Selected Transport Banner
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column {
                                    Text("Selected Transport", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
                                    Text(res.selectedTransport, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                }
                                if (res.latencyMs != null) {
                                    Badge(containerColor = MaterialTheme.colorScheme.primaryContainer) {
                                        Text("${res.latencyMs} ms", fontSize = 11.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(4.dp))
                                    }
                                }
                            }
                        }

                        // Status grid items
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                // LAN
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            if (res.lanReachable) Icons.Default.CheckCircle else Icons.Default.Cancel,
                                            contentDescription = null,
                                            tint = if (res.lanReachable) Secondary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text("LAN Reachability", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                    Text(
                                        if (res.lanReachable) (res.lanAddress ?: "Direct") else "Not on LAN",
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                                    )
                                }
                                HorizontalDivider()

                                // Cloudflare Presence
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            if (res.presenceOnline) Icons.Default.Sensors else Icons.Default.SensorsOff,
                                            contentDescription = null,
                                            tint = if (res.presenceOnline) Secondary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text("Cloudflare Presence", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                    Text(
                                        if (res.presenceOnline) "Online" else "Offline",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = if (res.presenceOnline) Secondary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                                    )
                                }
                                HorizontalDivider()

                                // Signaling
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            if (res.signalingConnected) Icons.Default.CloudQueue else Icons.Default.CloudOff,
                                            contentDescription = null,
                                            tint = if (res.signalingConnected) Secondary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text("Signaling Relay", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                    Text(
                                        if (res.signalingConnected) "Connected (WSS)" else "Disconnected",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                                    )
                                }
                                HorizontalDivider()

                                // WebRTC DataChannel
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            Icons.Default.Security,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text("WebRTC DataChannel", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                    Text(
                                        res.datachannelState.uppercase(),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }

                        if (res.lastError != null) {
                            Card(
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        Icons.Default.Warning,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        res.lastError,
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { runDiagnostics(target) },
                    enabled = !isDiagnosing
                ) {
                    if (isDiagnosing) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), color = MaterialTheme.colorScheme.onPrimary)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Testing...")
                    } else {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Test Connection")
                    }
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { diagTarget = null },
                    enabled = !isDiagnosing
                ) {
                    Text("Close")
                }
            }
        )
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusMark(status = MarkStatus.Done, size = 14)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(device.deviceName, fontWeight = FontWeight.Bold, fontSize = titleSp(isTv).sp)
                }
                Text(device.address, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), fontSize = bodySp(isTv).sp)
            }
            Badge(containerColor = Secondary) {
                Text("LAN Direct", color = Color(0xFF0C0D0C), modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
            }
        }
    }
}
