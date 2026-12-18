package com.nas.app.ui.screens

import android.content.Context
import android.os.Environment
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nas.app.pool.PoolFileEntry
import com.nas.app.pool.PoolHost
import com.nas.app.pool.PoolNamespace
import com.nas.app.pool.PoolResult
import com.nas.app.ui.components.LatticeLoader
import com.nas.app.ui.components.MarkStatus
import com.nas.app.ui.components.ShinyText
import com.nas.app.ui.components.StatusMark
import com.nas.app.ui.adaptive.rememberUniversalPosture
import com.nas.app.ui.adaptive.titleSp
import com.nas.app.ui.adaptive.universalFocusable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PoolScreen(onManageNodes: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val posture = rememberUniversalPosture()

    var path by remember { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<PoolFileEntry>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var query by remember { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<Pair<PoolFileEntry, String>>>(emptyList()) }
    var progress by remember { mutableStateOf<String?>(null) }

    suspend fun load(target: String) {
        loading = true
        error = null
        PoolHost.refresh(context)
        when (val result = PoolHost.router(context).list(target)) {
            is PoolResult.Success -> entries = result.value
            is PoolResult.Failure -> {
                entries = emptyList()
                error = "${result.code}: ${result.message}"
            }
        }
        loading = false
    }

    LaunchedEffect(path) { load(path) }

    suspend fun search(text: String) {
        if (text.isBlank()) {
            searchResults = emptyList()
            return
        }
        loading = true
        val found = mutableListOf<Pair<PoolFileEntry, String>>()
        val failures = mutableListOf<String>()
        val queue = ArrayDeque<Pair<String, Int>>()
        queue.add("" to 0)
        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (nodePath, depth) = queue.removeFirst()
            if (depth > 3 || found.size >= 200) continue
            when (val result = PoolHost.router(context).list(nodePath)) {
                is PoolResult.Success -> result.value.forEach { entry ->
                    val virtual = PoolNamespace.child(nodePath, entry.name)
                    if (entry.name.contains(text, ignoreCase = true)) found += entry to virtual
                    if (entry.entryType == "dir" && entry.transport != "offline") {
                        val child = PoolNamespace.child(nodePath, entry.name)
                        queue.add(child to depth + 1)
                    }
                }
                is PoolResult.Failure -> failures += "${result.code}: ${result.message}"
            }
        }
        searchResults = found
        error = failures.take(3).joinToString(" | ").ifBlank { null }
        loading = false
    }

    // Debounced so typing does not launch a network walk per keystroke.
    var searchJob by remember { mutableStateOf<Job?>(null) }
    fun scheduleSearch(text: String) {
        searchJob?.cancel()
        searchJob = scope.launch {
            delay(350)
            search(text)
        }
    }

    fun download(context: Context, virtualPath: String, entry: PoolFileEntry) {
        scope.launch {
            progress = "Downloading ${entry.name}"
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val destination = File(downloads, entry.name)
            val part = File(downloads, ".${entry.name}.${java.util.UUID.randomUUID()}.pool-part")
            val backup = File(downloads, ".${entry.name}.pool-bak")
            try {
                val expected = when (val meta = PoolHost.router(context).stat(virtualPath)) {
                    is PoolResult.Success -> meta.value.size
                    is PoolResult.Failure -> throw IllegalStateException("${meta.code}: ${meta.message}")
                }
                withContext(Dispatchers.IO) {
                    FileOutputStream(part, false).use { output ->
                        var offset = 0L
                        while (offset < expected) {
                            when (val chunk = PoolHost.router(context).read(virtualPath, offset, 64 * 1024)) {
                                is PoolResult.Success -> {
                                    if (chunk.value.isEmpty()) break
                                    output.write(chunk.value)
                                    offset += chunk.value.size
                                }
                                is PoolResult.Failure -> throw IllegalStateException("${chunk.code}: ${chunk.message}")
                            }
                        }
                        output.fd.sync()
                    }

                    val received = part.length()
                    if (received != expected) {
                        throw IllegalStateException("Incomplete download: $received of $expected bytes")
                    }

                    // Swap atomically and roll back if the final rename fails.
                    if (destination.exists()) {
                        backup.delete()
                        if (!destination.renameTo(backup)) throw IllegalStateException("Could not stage existing file")
                    }
                    if (!part.renameTo(destination)) {
                        if (backup.exists()) backup.renameTo(destination)
                        throw IllegalStateException("Could not save downloaded file")
                    }
                    backup.delete()
                }
                progress = "Saved ${entry.name}"
            } catch (e: Exception) {
                withContext(Dispatchers.IO) {
                    part.delete()
                    if (backup.exists() && !destination.exists()) backup.renameTo(destination)
                }
                progress = "Download failed: ${e.message}. The previous file was kept."
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { ShinyText(text = "Pool", style = MaterialTheme.typography.titleLarge.copy(fontSize = titleSp(posture.isTv).sp, fontWeight = FontWeight.Bold)) },
                navigationIcon = {
                    if (path.isNotEmpty()) {
                        IconButton(
                            onClick = { path = path.substringBeforeLast("/", "").ifEmpty { "" } },
                            modifier = Modifier.universalFocusable()
                        ) { Icon(Icons.Default.ArrowBack, contentDescription = "Up") }
                    }
                },
                actions = {
                    IconButton(onClick = { scope.launch { load(path) } }, modifier = Modifier.universalFocusable()) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh Pool")
                    }
                    IconButton(onClick = onManageNodes, modifier = Modifier.universalFocusable()) {
                        Icon(Icons.Default.Settings, contentDescription = "Manage nodes")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = posture.horizontalPadding)
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { value ->
                    query = value
                    scheduleSearch(value)
                },
                label = { Text("Search reachable Pool devices") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            if (path.isNotEmpty()) {
                Text(path, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), modifier = Modifier.padding(top = 8.dp))
            }

            error?.let { message ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                ) {
                    Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(message, modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.onErrorContainer)
                        Button(onClick = { scope.launch { load(path) } }) { Text("Retry") }
                    }
                }
            }
            progress?.let { Text(it, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 8.dp)) }

            if (loading) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    LatticeLoader(label = "Loading Pool")
                }
            } else {
                val shown: List<Pair<PoolFileEntry, String>> = if (query.isNotBlank()) {
                    searchResults
                } else {
                    entries.map { entry ->
                        entry to if (path.isEmpty()) entry.name else PoolNamespace.child(path, entry.name)
                    }
                }
                if (shown.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(if (query.isNotBlank()) "No matching files" else "No Pool nodes yet. Add a trusted device in node management.")
                    }
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 12.dp)) {
                        items(shown, key = { "${it.first.sourceDeviceId}/${it.first.sourcePath}" }) { pair ->
                            val entry = pair.first
                            val virtual = pair.second
                            val isDir = entry.entryType == "dir"
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .universalFocusable()
                                    .clickable(enabled = entry.transport != "offline") {
                                        if (isDir) {
                                            path = virtual
                                            query = ""
                                        } else {
                                            download(context, virtual, entry)
                                        }
                                    }
                            ) {
                                Row(modifier = Modifier.padding(14.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        if (isDir) Icons.Default.Folder else Icons.Default.InsertDriveFile,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                    Spacer(Modifier.width(12.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(entry.name, fontWeight = FontWeight.SemiBold)
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            StatusMark(
                                                status = when (entry.transport) {
                                                    "offline" -> MarkStatus.Error
                                                    "relay" -> MarkStatus.Running
                                                    else -> MarkStatus.Done
                                                },
                                                size = 12,
                                            )
                                            Spacer(Modifier.width(5.dp))
                                            Text(
                                                listOf(entry.sourceDeviceId, entry.transport).joinToString(" • "),
                                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                            )
                                        }
                                    }
                                    if (entry.transport == "offline") {
                                        Text("Offline", color = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
