package com.nas.app.ui.navigation

import android.content.Context

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import com.nas.app.ui.components.MarkStatus
import com.nas.app.ui.components.StatusMark
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.nas.app.pairing.PairingManager
import com.nas.app.pairing.PairingState
import com.nas.app.ui.adaptive.rememberUniversalPosture
import com.nas.app.ui.adaptive.universalFocusable
import com.nas.app.ui.components.PairingDialog
import com.nas.app.ui.screens.DevicesScreen
import com.nas.app.ui.screens.FilesScreen
import com.nas.app.ui.screens.PoolManageScreen
import com.nas.app.ui.screens.PoolScreen
import com.nas.app.ui.screens.ShareScreen
import com.nas.app.ui.screens.SyncScreen
import com.nas.app.ui.screens.TransfersScreen
import kotlinx.coroutines.launch

sealed class Screen(val route: String, val title: String, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
    object Devices : Screen("devices", "Devices", Icons.Default.Devices)
    object Pool : Screen("pool", "Pool", Icons.Default.Layers)
    object Share : Screen("share", "Share", Icons.Default.Share)
    object Sync : Screen("sync", "Sync", Icons.Default.Sync)
    object Transfers : Screen("transfers", "Transfer", Icons.Default.SwapVert)
    object PoolManage : Screen("pool/manage", "Pool Nodes", Icons.Default.Settings)
    object Files : Screen("files/{address}/{deviceName}", "Files", Icons.Default.Folder) {
        fun createRoute(address: String, deviceName: String) =
            "files/${java.net.URLEncoder.encode(address, "UTF-8")}/${java.net.URLEncoder.encode(deviceName, "UTF-8")}"
    }
}

private val TABS = listOf(Screen.Devices, Screen.Pool, Screen.Share, Screen.Sync, Screen.Transfers)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainAppNavigation() {
    val navController = rememberNavController()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val pairingManager = remember { PairingManager(context) }
    val posture = rememberUniversalPosture()

    var isPairingDialogOpen by remember { mutableStateOf(false) }
    var activePairingCode by remember { mutableStateOf<String?>(null) }
    var prefillPairingCode by remember { mutableStateOf<String?>(null) }
    var pairingState by remember { mutableStateOf<PairingState>(PairingState.Idle) }
    var lastSelectedTab by remember { mutableStateOf(Screen.Devices.route) }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    val isPrimaryTab = TABS.any { it.route == currentRoute }
    val selectedRoute = if (isPrimaryTab) currentRoute ?: Screen.Devices.route else lastSelectedTab
    val firstTabFocus = remember { FocusRequester() }

    fun navigateTab(route: String) {
        lastSelectedTab = route
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    fun requestNewShowCode() {
        val code = pairingManager.generateCode()
        activePairingCode = code
        pairingState = PairingState.Idle
        scope.launch {
            pairingManager.cancelSession()
            pairingManager.startInitiatorSession(code) { state -> pairingState = state }
        }
    }

    fun openPairingWithCode(code: String) {
        activePairingCode = code
        prefillPairingCode = null
        pairingState = PairingState.Idle
        isPairingDialogOpen = true
        scope.launch { pairingManager.startInitiatorSession(code) { state -> pairingState = state } }
    }

    fun dismissPairing() {
        isPairingDialogOpen = false
        pairingManager.cancelSession()
        activePairingCode = null
        prefillPairingCode = null
        context.getSharedPreferences("nasend_pairing", Context.MODE_PRIVATE)
            .edit().remove("pending_code").apply()
        pairingState = PairingState.Idle
    }

    // Give TV focus once on entry, not on every tab change.
    LaunchedEffect(Unit) {
        if (posture.isTv) {
            try { firstTabFocus.requestFocus() } catch (_: Exception) { }
        }
    }

    // Hardware/system Back must walk up the folder tree instead of exiting.
    BackHandler(enabled = currentRoute == Screen.Files.route) {
        navController.popBackStack()
    }

    @Composable
    fun PairingDialogHost() {
        if (isPairingDialogOpen) {
            PairingDialog(
                initialCode = activePairingCode,
                prefillCode = prefillPairingCode,
                pairingState = pairingState,
                onRequestNewCode = { requestNewShowCode() },
                onJoinCode = { enteredCode ->
                    scope.launch { pairingManager.startJoinerSession(enteredCode) { state -> pairingState = state } }
                },
                onDismiss = { dismissPairing() }
            )
        }
    }

    @Composable
    fun NavHostContent(modifier: Modifier) {
        NavHost(
            navController = navController,
            startDestination = Screen.Devices.route,
            modifier = modifier
        ) {
            composable(Screen.Devices.route) {
                DevicesScreen(
                    onSelectDevice = { _, name, address ->
                        navController.navigate(Screen.Files.createRoute(address, name))
                    },
                    onOpenPairing = {
                        activePairingCode = null
                        prefillPairingCode = context
                            .getSharedPreferences("nasend_pairing", Context.MODE_PRIVATE)
                            .getString("pending_code", null)
                        pairingState = PairingState.Idle
                        isPairingDialogOpen = true
                    }
                )
            }
            composable(Screen.Share.route) {
                ShareScreen(onOpenPairingWithCode = { openPairingWithCode(it) })
            }
            composable(Screen.Sync.route) { SyncScreen() }
            composable(Screen.Transfers.route) { TransfersScreen() }
            composable(Screen.Pool.route) {
                PoolScreen(onManageNodes = { navController.navigate(Screen.PoolManage.route) })
            }
            composable(Screen.PoolManage.route) {
                PoolManageScreen(onBack = { navController.popBackStack() })
            }
            composable(Screen.Files.route) { entry ->
                val address = entry.arguments?.getString("address")?.let {
                    java.net.URLDecoder.decode(it, "UTF-8")
                } ?: ""
                val deviceName = entry.arguments?.getString("deviceName")?.let {
                    java.net.URLDecoder.decode(it, "UTF-8")
                } ?: "Device"
                FilesScreen(
                    peerAddress = address,
                    peerDeviceName = deviceName,
                    onBack = { navController.popBackStack() }
                )
            }
        }
    }

    if (posture.useTwoPane) {
        Row(modifier = Modifier.fillMaxSize()) {
            NavigationRail {
                TABS.forEach { screen ->
                    NavigationRailItem(
                        icon = { Icon(screen.icon, contentDescription = screen.title) },
                        label = { Text(screen.title) },
                        selected = selectedRoute == screen.route,
                        onClick = { navigateTab(screen.route) },
                        modifier = Modifier.universalFocusable()
                    )
                }
            }
            NavHostContent(Modifier.weight(1f))
        }
        PairingDialogHost()
    } else {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                if (!posture.useTopTabs) {
                    NasendCommandHeader()
                } else {
                    SecondaryScrollableTabRow(
                        selectedTabIndex = TABS.indexOfFirst { it.route == selectedRoute }.coerceAtLeast(0),
                        modifier = Modifier.padding(horizontal = posture.horizontalPadding)
                    ) {
                        TABS.forEachIndexed { index, screen ->
                            Tab(
                                selected = selectedRoute == screen.route,
                                onClick = { navigateTab(screen.route) },
                                text = { Text(screen.title) },
                                icon = { Icon(screen.icon, contentDescription = screen.title) },
                                modifier = if (index == 0) {
                                    Modifier
                                        .focusRequester(firstTabFocus)
                                        .universalFocusable()
                                } else {
                                    Modifier.universalFocusable()
                                }
                            )
                        }
                    }
                }
            },
            bottomBar = {
                if (!posture.useTopTabs && isPrimaryTab) {
                    NasendDock(
                        tabs = TABS,
                        selectedRoute = selectedRoute,
                        onSelect = { navigateTab(it) }
                    )
                }
            }
        ) { padding ->
            NavHostContent(Modifier.padding(padding))
        }
        PairingDialogHost()
    }
}

@Composable
private fun NasendCommandHeader() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                "N",
                fontWeight = FontWeight.Black,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Spacer(Modifier.width(9.dp))
        // Plain text: the animated sheen ran an infinite 20 fps loop on every screen.
        Text(
            text = "Nasend",
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.weight(1f))
        // Real state only: no rotating slogans or permanent green check.
        val serving = com.nas.app.service.NasService.serverInstance != null
        Text(
            text = if (serving) "Serving" else "Stopped",
            style = MaterialTheme.typography.labelSmall.copy(
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
            )
        )
        Spacer(Modifier.width(8.dp))
        StatusMark(
            status = if (serving) MarkStatus.Done else MarkStatus.Idle,
            size = 12
        )
    }
}

@Composable
private fun NasendDock(tabs: List<Screen>, selectedRoute: String?, onSelect: (String) -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
            shadowElevation = 10.dp
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                tabs.forEach { screen ->
                    val active = selectedRoute == screen.route
                    val bg by animateColorAsState(
                        if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f) else Color.Transparent,
                        label = "dock-bg"
                    )
                    val fg by animateColorAsState(
                        if (active) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                        label = "dock-fg"
                    )
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(bg)
                            .clickable { onSelect(screen.route) }
                            .padding(horizontal = 13.dp, vertical = 8.dp)
                            // Minimum 48dp touch target.
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    ) {
                        Icon(
                            screen.icon,
                            contentDescription = screen.title,
                            tint = fg,
                            modifier = Modifier.size(20.dp)
                        )
                        if (active) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                screen.title,
                                color = fg,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
    }
}
