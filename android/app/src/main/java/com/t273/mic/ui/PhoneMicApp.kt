package com.t273.mic.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MonitorHeart
import androidx.compose.material.icons.filled.SettingsInputComponent
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MonitorHeart
import androidx.compose.material.icons.outlined.SettingsInputComponent
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.t273.mic.ui.screens.DiagnosticsScreen
import com.t273.mic.ui.screens.DiscoveryScreen
import com.t273.mic.ui.screens.HomeScreen
import com.t273.mic.ui.screens.StudioScreen
import com.t273.mic.ui.screens.TransportScreen
import kotlinx.serialization.Serializable

@Serializable data object HomeRoute
@Serializable data object DiscoveryRoute
@Serializable data object StudioRoute
@Serializable data object TransportRoute
@Serializable data object DiagnosticsRoute

private data class TopLevelDestination(
  val route: Any,
  val label: String,
  val selectedIcon: ImageVector,
  val unselectedIcon: ImageVector,
  val tag: String,
)

private val Destinations =
  listOf(
    TopLevelDestination(
      route = HomeRoute,
      label = "Mic",
      selectedIcon = Icons.Filled.Mic,
      unselectedIcon = Icons.Outlined.Mic,
      tag = "nav_home",
    ),
    TopLevelDestination(
      route = DiscoveryRoute,
      label = "Devices",
      selectedIcon = Icons.Filled.Devices,
      unselectedIcon = Icons.Outlined.Devices,
      tag = "nav_devices",
    ),
    TopLevelDestination(
      route = StudioRoute,
      label = "Studio",
      selectedIcon = Icons.Filled.GraphicEq,
      unselectedIcon = Icons.Outlined.GraphicEq,
      tag = "nav_studio",
    ),
    TopLevelDestination(
      route = TransportRoute,
      label = "Transport",
      selectedIcon = Icons.Filled.SettingsInputComponent,
      unselectedIcon = Icons.Outlined.SettingsInputComponent,
      tag = "nav_transport",
    ),
    TopLevelDestination(
      route = DiagnosticsRoute,
      label = "Diag",
      selectedIcon = Icons.Filled.MonitorHeart,
      unselectedIcon = Icons.Outlined.MonitorHeart,
      tag = "nav_diagnostics",
    ),
  )

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhoneMicApp(
  viewModel: PhoneMicViewModel = viewModel(),
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val navController = rememberNavController()
  val navBackStackEntry by navController.currentBackStackEntryAsState()
  val currentDestination = navBackStackEntry?.destination
  val snackbarHostState = remember { SnackbarHostState() }
  val context = LocalContext.current

  var hasMicPermission by remember {
    mutableStateOf(
      ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED
    )
  }

  val micPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
      hasMicPermission = results[Manifest.permission.RECORD_AUDIO] == true ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED
    }

  val btPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
      viewModel.refreshTransportCapabilities()
      viewModel.startDiscoveryScan()
    }

  val requestMicAndNotifPermissions: () -> Unit = {
    val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      perms.add(Manifest.permission.POST_NOTIFICATIONS)
    }
    micPermissionLauncher.launch(perms.toTypedArray())
  }

  val requestBluetoothPermission: () -> Unit = {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
    } else {
      viewModel.refreshTransportCapabilities()
    }
  }

  LaunchedEffect(uiState.statusBannerMessage) {
    val msg = uiState.statusBannerMessage
    if (msg != null) {
      snackbarHostState.showSnackbar(msg)
      viewModel.dismissBanner()
    }
  }

  val navigateToTab: (Any) -> Unit = { route ->
    navController.navigate(route) {
      popUpTo(navController.graph.findStartDestination().id) { saveState = true }
      launchSingleTop = true
      restoreState = true
    }
  }

  BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
    val useNavigationRail = maxWidth >= 600.dp

    Scaffold(
      contentWindowInsets = WindowInsets.safeDrawing,
      snackbarHost = { SnackbarHost(snackbarHostState) },
      topBar = {
        TopAppBar(
          title = {
            Text(
              text = "PhoneMic",
              style = MaterialTheme.typography.titleLarge,
            )
          },
          colors =
            TopAppBarDefaults.topAppBarColors(
              containerColor = MaterialTheme.colorScheme.background,
              titleContentColor = MaterialTheme.colorScheme.onBackground,
            ),
        )
      },
      bottomBar = {
        if (!useNavigationRail) {
          NavigationBar {
            Destinations.forEach { dest ->
              val selected = currentDestination?.hasRoute(dest.route::class) == true
              NavigationBarItem(
                selected = selected,
                onClick = { navigateToTab(dest.route) },
                icon = {
                  Icon(
                    imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                    contentDescription = dest.label,
                  )
                },
                label = { Text(dest.label) },
                modifier = Modifier.testTag(dest.tag),
              )
            }
          }
        }
      },
    ) { innerPadding ->
      Row(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
        if (useNavigationRail) {
          NavigationRail {
            Destinations.forEach { dest ->
              val selected = currentDestination?.hasRoute(dest.route::class) == true
              NavigationRailItem(
                selected = selected,
                onClick = { navigateToTab(dest.route) },
                icon = {
                  Icon(
                    imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                    contentDescription = dest.label,
                  )
                },
                label = { Text(dest.label) },
                modifier = Modifier.testTag(dest.tag),
              )
            }
          }
        }

        Box(
          modifier = Modifier.fillMaxSize(),
          contentAlignment = Alignment.TopCenter,
        ) {
          NavHost(
            navController = navController,
            startDestination = HomeRoute,
            modifier = Modifier.widthIn(max = 840.dp).fillMaxSize(),
          ) {
            composable<HomeRoute> {
              HomeScreen(
                state = uiState,
                hasMicPermission = hasMicPermission,
                onRequestMicPermission = requestMicAndNotifPermissions,
                onToggleStreaming = viewModel::toggleStreaming,
                onToggleMute = viewModel::toggleMute,
                onConfirmPairing = viewModel::confirmPairing,
                onCancelPairing = viewModel::cancelPairing,
                onOpenDevices = { navigateToTab(DiscoveryRoute) },
                onDisconnect = viewModel::disconnectReceiver,
              )
            }
            composable<DiscoveryRoute> {
              DiscoveryScreen(
                state = uiState,
                onScan = viewModel::startDiscoveryScan,
                onConnectEndpoint = viewModel::connectToEndpoint,
                onConnectManualWifi = viewModel::connectManualWifi,
                onRemovePaired = viewModel::removePairedReceiver,
              )
            }
            composable<StudioRoute> {
              StudioScreen(
                state = uiState,
                onToggleMute = viewModel::toggleMute,
                onGainChange = viewModel::updateInputGain,
                onNoiseSuppressionChange = viewModel::updateNoiseSuppression,
                onEchoCancellationChange = viewModel::updateEchoCancellation,
                onAutoGainChange = viewModel::updateAutomaticGainControl,
                onSourceModeChange = viewModel::updateAudioSourceMode,
                onSampleRateChange = viewModel::updateSampleRate,
                onCodecChange = viewModel::updatePreferredCodec,
                onBitrateChange = viewModel::updateOpusBitrate,
                onFrameDurationChange = viewModel::updateFrameDuration,
              )
            }
            composable<TransportRoute> {
              TransportScreen(
                state = uiState,
                onSelectionModeChange = viewModel::setTransportSelectionMode,
                onManualTransportChange = viewModel::setManualTransport,
                onMovePriorityUp = viewModel::moveTransportPriorityUp,
                onAutoReconnectChange = viewModel::setAutoReconnect,
                onLocalNetworkOnlyChange = viewModel::setLocalNetworkOnly,
                onPreferUdpChange = viewModel::setPreferUdpAudio,
                onBluetoothEnabledChange = viewModel::setBluetoothEnabled,
                onRefreshCapabilities = viewModel::refreshTransportCapabilities,
                onRequestUsbPermission = viewModel::requestUsbPermission,
                onRequestBluetoothPermission = requestBluetoothPermission,
              )
            }
            composable<DiagnosticsRoute> {
              DiagnosticsScreen(
                state = uiState,
                onClearLogs = viewModel::clearDiagnosticLogs,
                onExportReport = viewModel::exportDiagnosticReport,
                snackbarHostState = snackbarHostState,
              )
            }
          }
        }
      }
    }
  }
}
