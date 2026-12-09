package com.nas.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nas.app.server.DriveCredentials
import com.nas.app.server.LocalIp
import com.nas.app.ui.adaptive.bodySp
import com.nas.app.ui.adaptive.titleSp
import com.nas.app.ui.adaptive.universalFocusable
import com.nas.app.ui.components.MarkStatus
import com.nas.app.ui.components.ShinyText
import com.nas.app.ui.components.StatusMark
import com.nas.app.ui.components.generateQrBitmap
import kotlinx.coroutines.delay

/**
 * The flagship "this phone is a storage server" surface.
 * Shows the exact address Explorer needs, a scannable QR, and the password.
 */
@Composable
fun StorageServerCard() {
    val context = LocalContext.current
    val credentials = remember { DriveCredentials(context) }
    var ip by remember { mutableStateOf(LocalIp.current(context)) }
    var passwordVisible by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf(credentials.password()) }
    var batteryExempt by remember {
        mutableStateOf(
            (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
                .isIgnoringBatteryOptimizations(context.packageName)
        )
    }

    LaunchedEffect(Unit) {
        while (true) {
            ip = LocalIp.current(context)
            batteryExempt = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
                .isIgnoringBatteryOptimizations(context.packageName)
            delay(5_000)
        }
    }

    fun copy(label: String, value: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(context, "$label copied", Toast.LENGTH_SHORT).show()
    }

    val url = ip?.let { "http://$it:8743/dav/" } ?: "No LAN address"

    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            ShinyText(
                text = "Storage Server",
                style = MaterialTheme.typography.titleMedium.copy(
                    fontWeight = FontWeight.Bold,
                    fontSize = titleSp(false).sp
                )
            )
            Text(
                "Open this device in Windows File Explorer on the same Wi-Fi.",
                fontSize = bodySp(false).sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
            )

            Spacer(modifier = Modifier.height(12.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                val qr = remember(url) { if (ip != null) generateQrBitmap(url, 256) else null }
                if (qr != null) {
                    Image(
                        bitmap = qr.asImageBitmap(),
                        contentDescription = "QR code for $url",
                        modifier = Modifier.size(96.dp)
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                }

                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusMark(
                            status = if (ip != null) MarkStatus.Done else MarkStatus.Error,
                            size = 12
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text("Explorer address", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                    }
                    Text(
                        url,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        "Map this as a network drive in Windows.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                    if (ip == null) {
                        Text(
                            "Connect to Wi-Fi or Ethernet first. Remote access still works over the relay.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                onClick = { if (ip != null) copy("Explorer address", url) },
                modifier = Modifier.universalFocusable()
            ) {
                Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Copy address")
            }

            Spacer(modifier = Modifier.height(12.dp))
            Text("Drive password", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (passwordVisible) password else "•".repeat(password.length),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = { passwordVisible = !passwordVisible }, modifier = Modifier.universalFocusable()) {
                    Text(if (passwordVisible) "Hide" else "Show", fontSize = 12.sp)
                }
                IconButton(onClick = { copy("Drive password", password) }, modifier = Modifier.universalFocusable()) {
                    Icon(Icons.Default.ContentCopy, contentDescription = "Copy password")
                }
                IconButton(
                    onClick = { password = credentials.rotate() },
                    modifier = Modifier.universalFocusable()
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = "New password")
                }
            }
            Text(
                "Only paired devices can read this password. Changing it disconnects existing drives.",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
            )

            if (!batteryExempt && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Spacer(modifier = Modifier.height(10.dp))
                Button(
                    onClick = {
                        try {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    Uri.parse("package:${context.packageName}")
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        } catch (_: Exception) {
                            Toast.makeText(context, "Enable battery exemption in Settings", Toast.LENGTH_LONG).show()
                        }
                    },
                    modifier = Modifier.universalFocusable()
                ) {
                    Text("Keep server running in background")
                }
            }
        }
    }
}
