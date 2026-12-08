package com.nas.app.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nas.app.NasApplication
import com.nas.app.pool.PoolAddResult
import com.nas.app.pool.PoolHost
import com.nas.app.pool.PoolMembership
import com.nas.app.ui.adaptive.rememberUniversalPosture
import com.nas.app.ui.adaptive.titleSp
import com.nas.app.ui.adaptive.universalFocusable
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PoolManageScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val posture = rememberUniversalPosture()
    val dao = remember { NasApplication.instance.database.trustedDeviceDao() }
    val trusted by dao.getAllTrusted().collectAsState(initial = emptyList())
    var members by remember { mutableStateOf(PoolMembership.list(PoolHost.membershipStore(context))) }
    var message by remember { mutableStateOf<String?>(null) }

    fun reload() {
        members = PoolMembership.list(PoolHost.membershipStore(context))
    }

    fun add(deviceId: String, name: String) {
        scope.launch {
            val result = PoolMembership.add(PoolHost.membershipStore(context), trusted, deviceId, name)
            message = when (result) {
                PoolAddResult.Added -> "$name added to the Pool"
                PoolAddResult.AlreadyMember -> "$name is already in the Pool"
                PoolAddResult.UnknownDevice -> "Only trusted devices can join the Pool"
                PoolAddResult.Revoked -> "$name is revoked and cannot join"
            }
            reload()
            PoolHost.refresh(context)
        }
    }

    fun remove(deviceId: String, name: String) {
        scope.launch {
            PoolMembership.remove(PoolHost.membershipStore(context), deviceId)
            message = "$name removed from the Pool. Pairing and files are untouched."
            reload()
            PoolHost.refresh(context)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Pool Nodes", fontSize = titleSp(posture.isTv).sp) },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.universalFocusable()) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = posture.horizontalPadding),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                Text(
                    "Pair a device first. Then add it here to include its shared folders in the Pool.",
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                )
            }
            message?.let { text ->
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                        Text(text, modifier = Modifier.padding(14.dp))
                    }
                }
            }
            item { Text("Pool members (${members.size})", color = MaterialTheme.colorScheme.primary) }
            if (members.isEmpty()) {
                item { Text("No devices in the Pool yet. Add a trusted device below.") }
            } else {
                items(members, key = { it.deviceId }) { node ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.padding(14.dp).fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(node.displayName, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                                Text(node.status, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                            }
                            Button(
                                onClick = { remove(node.deviceId, node.displayName) },
                                modifier = Modifier.universalFocusable()
                            ) { Text("Remove") }
                        }
                    }
                }
            }
            item { Text("Trusted devices", color = MaterialTheme.colorScheme.primary) }
            items(trusted, key = { it.deviceId }) { device ->
                val isMember = members.any { it.deviceId == device.deviceId }
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(14.dp).fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(device.deviceName, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                            Text(device.deviceId.take(12), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                        }
                        Button(
                            onClick = { add(device.deviceId, device.deviceName) },
                            enabled = !isMember,
                            modifier = Modifier.universalFocusable()
                        ) { Text(if (isMember) "In Pool" else "Add") }
                    }
                }
            }
        }
    }
}
