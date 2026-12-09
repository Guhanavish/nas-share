package com.nas.app.ui.navigation

import android.content.Context

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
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
            topBar = {
                if (posture.useTopTabs) {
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
                    NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                        TABS.forEach { screen ->
                            NavigationBarItem(
                                icon = { Icon(screen.icon, contentDescription = screen.title) },
                                label = { Text(screen.title, maxLines = 1, softWrap = false) },
                                selected = selectedRoute == screen.route,
                                onClick = { navigateTab(screen.route) }
                            )
                        }
                    }
                }
            }
        ) { padding ->
            NavHostContent(Modifier.padding(padding))
        }
        PairingDialogHost()
    }
}
