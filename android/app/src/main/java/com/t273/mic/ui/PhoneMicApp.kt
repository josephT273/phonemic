package com.t273.mic.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.t273.mic.core.model.ConnectionState
import com.t273.mic.designsystem.components.BackHeader
import com.t273.mic.designsystem.components.PhonemicLogoMark
import com.t273.mic.designsystem.components.PrimaryActionButton
import com.t273.mic.designsystem.components.SecondaryActionButton
import com.t273.mic.designsystem.theme.LocalMonoFontFamily
import com.t273.mic.designsystem.theme.LocalPhoneMicColors
import com.t273.mic.designsystem.theme.PhoneMicTheme
import com.t273.mic.settings.AppThemeMode
import com.t273.mic.ui.screens.AdvancedSettingsScreen
import com.t273.mic.ui.screens.ComputersScreen
import com.t273.mic.ui.screens.DiagnosticsScreen
import com.t273.mic.ui.screens.MicrophoneScreen
import com.t273.mic.ui.screens.MicrophoneSettingsScreen
import com.t273.mic.ui.screens.SettingsScreen
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Serializable data object MicrophoneRoute
@Serializable data object ComputersRoute
@Serializable data object SettingsRoute
@Serializable data object MicrophoneSettingsRoute
@Serializable data object AdvancedSettingsRoute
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
      route = MicrophoneRoute,
      label = "Microphone",
      selectedIcon = Icons.Filled.Mic,
      unselectedIcon = Icons.Outlined.Mic,
      tag = "nav_microphone",
    ),
    TopLevelDestination(
      route = ComputersRoute,
      label = "Computers",
      selectedIcon = Icons.Filled.Computer,
      unselectedIcon = Icons.Outlined.Computer,
      tag = "nav_computers",
    ),
    TopLevelDestination(
      route = SettingsRoute,
      label = "Settings",
      selectedIcon = Icons.Filled.Settings,
      unselectedIcon = Icons.Outlined.Settings,
      tag = "nav_settings",
    ),
  )

@Composable
fun PhoneMicApp(
  displayFontFamily: FontFamily = FontFamily.SansSerif,
  bodyFontFamily: FontFamily = FontFamily.SansSerif,
  monoFontFamily: FontFamily = FontFamily.Monospace,
  viewModel: PhoneMicViewModel = viewModel(),
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val darkTheme =
    when (uiState.settings.themeMode) {
      AppThemeMode.LIGHT -> false
      AppThemeMode.DARK -> true
      AppThemeMode.SYSTEM -> androidx.compose.foundation.isSystemInDarkTheme()
    }

  PhoneMicTheme(
    darkTheme = darkTheme,
    displayFontFamily = displayFontFamily,
    bodyFontFamily = bodyFontFamily,
    monoFontFamily = monoFontFamily,
  ) {
    ApplySystemBarAppearance(darkTheme = darkTheme)
    PhoneMicAppContent(state = uiState, viewModel = viewModel)
  }
}

/**
 * Keeps the status and navigation bar icons readable when the in-app theme differs from the
 * system theme. Edge-to-edge makes both bars transparent, so the app background shows through.
 */
@Composable
private fun ApplySystemBarAppearance(darkTheme: Boolean) {
  val view = LocalView.current
  if (view.isInEditMode) return
  val window = (view.context as? Activity)?.window ?: return
  SideEffect {
    val controller = WindowCompat.getInsetsController(window, view)
    controller.isAppearanceLightStatusBars = !darkTheme
    // Light navigation bar icons need API 29; older versions keep a dark system scrim.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      controller.isAppearanceLightNavigationBars = !darkTheme
    }
  }
}

@Composable
private fun PhoneMicAppContent(
  state: PhoneMicUiState,
  viewModel: PhoneMicViewModel,
) {
  val navController = rememberNavController()
  val navBackStackEntry by navController.currentBackStackEntryAsState()
  val currentDestination = navBackStackEntry?.destination
  val snackbarHostState = remember { SnackbarHostState() }
  val context = LocalContext.current
  val scope = rememberCoroutineScope()

  var hasMicPermission by remember {
    mutableStateOf(
      ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED
    )
  }

  val micPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
      hasMicPermission =
        results[Manifest.permission.RECORD_AUDIO] == true ||
          ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
          PackageManager.PERMISSION_GRANTED
    }

  val btPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
      viewModel.refreshTransportCapabilities()
      viewModel.startDiscoveryScan()
    }

  val requestMicAndNotificationPermissions: () -> Unit = {
    val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      permissions.add(Manifest.permission.POST_NOTIFICATIONS)
    }
    micPermissionLauncher.launch(permissions.toTypedArray())
  }

  val requestBluetoothPermission: () -> Unit = {
    val needsPermission =
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
        PackageManager.PERMISSION_GRANTED
    if (needsPermission) {
      btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
    } else {
      viewModel.refreshTransportCapabilities()
    }
  }

  LaunchedEffect(state.statusBannerMessage) {
    val message = state.statusBannerMessage
    if (message != null) {
      snackbarHostState.showSnackbar(message)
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

  val pairing = state.connectionState as? ConnectionState.PairingRequired
  var awaitingPairingSuccess by rememberSaveable { mutableStateOf(false) }
  var showPairingSuccess by rememberSaveable { mutableStateOf(false) }
  var pairingReceiverName by rememberSaveable { mutableStateOf("") }

  LaunchedEffect(state.connectionState) {
    val current = state.connectionState
    if (awaitingPairingSuccess && current is ConnectionState.Connected) {
      pairingReceiverName = current.receiver.name
      awaitingPairingSuccess = false
      showPairingSuccess = true
    } else if (awaitingPairingSuccess &&
      (current is ConnectionState.Error || current is ConnectionState.Disconnected)
    ) {
      awaitingPairingSuccess = false
    }
  }

  Scaffold(
    contentWindowInsets = WindowInsets.safeDrawing,
    containerColor = MaterialTheme.colorScheme.background,
    snackbarHost = { SnackbarHost(snackbarHostState) },
    bottomBar = {
      NavigationBar(
        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
        tonalElevation = 0.dp,
      ) {
        Destinations.forEach { destination ->
          val selected = currentDestination?.hasRoute(destination.route::class) == true
          NavigationBarItem(
            selected = selected,
            onClick = { navigateToTab(destination.route) },
            icon = {
              Icon(
                imageVector = if (selected) destination.selectedIcon else destination.unselectedIcon,
                contentDescription = destination.label,
              )
            },
            label = { Text(destination.label, style = MaterialTheme.typography.labelMedium) },
            colors =
              NavigationBarItemDefaults.colors(
                selectedIconColor = MaterialTheme.colorScheme.onSecondaryContainer,
                selectedTextColor = MaterialTheme.colorScheme.primary,
                indicatorColor = MaterialTheme.colorScheme.secondaryContainer,
                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
              ),
            modifier = Modifier.testTag(destination.tag),
          )
        }
      }
    },
  ) { innerPadding ->
    Box(
      modifier = Modifier.fillMaxSize().padding(innerPadding),
      contentAlignment = Alignment.TopCenter,
    ) {
      NavHost(
        navController = navController,
        startDestination = MicrophoneRoute,
        modifier = Modifier.widthIn(max = 840.dp).fillMaxSize(),
      ) {
        composable<MicrophoneRoute> {
          MicrophoneScreen(
            state = state,
            hasMicPermission = hasMicPermission,
            onRequestMicPermission = requestMicAndNotificationPermissions,
            onToggleStreaming = viewModel::toggleStreaming,
            onToggleMute = viewModel::toggleMute,
            onOpenComputers = { navigateToTab(ComputersRoute) },
            onOpenSettings = { navigateToTab(SettingsRoute) },
            onOpenAudioSettings = { navController.navigate(MicrophoneSettingsRoute) },
            modifier = Modifier.fillMaxSize(),
          )
        }
        composable<ComputersRoute> {
          ComputersScreen(
            state = state,
            onScan = {
              requestBluetoothPermission()
              viewModel.startDiscoveryScan()
            },
            onConnectEndpoint = viewModel::connectToEndpoint,
            onConnectManualWifi = viewModel::connectManualWifi,
            onRemovePaired = viewModel::removePairedReceiver,
            onDisconnect = viewModel::disconnectReceiver,
            onRetry = viewModel::retryConnection,
            modifier = Modifier.fillMaxSize(),
          )
        }
        composable<SettingsRoute> {
          SettingsScreen(
            state = state,
            onOpenMicrophoneSettings = { navController.navigate(MicrophoneSettingsRoute) },
            onAutoReconnectChange = viewModel::setAutoReconnect,
            onPreferredTransportChange = { type ->
              viewModel.setManualTransport(type)
              viewModel.setTransportSelectionMode(
                com.t273.mic.core.model.TransportSelectionMode.MANUAL
              )
            },
            onThemeModeChange = viewModel::setThemeMode,
            onOpenAdvanced = { navController.navigate(AdvancedSettingsRoute) },
            modifier = Modifier.fillMaxSize(),
          )
        }
        composable<MicrophoneSettingsRoute> {
          MicrophoneSettingsScreen(
            state = state,
            onBack = { navController.popBackStack() },
            onGainChange = viewModel::updateInputGain,
            onNoiseSuppressionChange = viewModel::updateNoiseSuppression,
            onEchoCancellationChange = viewModel::updateEchoCancellation,
            onQualityPresetChange = viewModel::applyQualityPreset,
            modifier = Modifier.fillMaxSize(),
          )
        }
        composable<AdvancedSettingsRoute> {
          AdvancedSettingsScreen(
            state = state,
            onBack = { navController.popBackStack() },
            onSampleRateChange = viewModel::updateSampleRate,
            onFrameDurationChange = viewModel::updateFrameDuration,
            onCodecChange = viewModel::updatePreferredCodec,
            onBitrateChange = viewModel::updateOpusBitrate,
            onSourceModeChange = viewModel::updateAudioSourceMode,
            onLocalNetworkOnlyChange = viewModel::setLocalNetworkOnly,
            onPreferUdpChange = viewModel::setPreferUdpAudio,
            onBluetoothEnabledChange = viewModel::setBluetoothEnabled,
            onRunConnectionTest = {
              viewModel.refreshTransportCapabilities()
              viewModel.startDiscoveryScan()
              scope.launch { snackbarHostState.showSnackbar("Connection test started") }
            },
            onForgetAllPaired = viewModel::clearPairedReceivers,
            onOpenDiagnostics = { navController.navigate(DiagnosticsRoute) },
            modifier = Modifier.fillMaxSize(),
          )
        }
        composable<DiagnosticsRoute> {
          DiagnosticsScreen(
            state = state,
            onClearLogs = viewModel::clearDiagnosticLogs,
            onExportReport = viewModel::exportDiagnosticReport,
            snackbarHostState = snackbarHostState,
            onBack = { navController.popBackStack() },
            modifier = Modifier.fillMaxSize(),
          )
        }
      }
    }
  }

  if (pairing != null) {
    PhonemicPairingDialog(
      pairing = pairing,
      onConfirm = {
        awaitingPairingSuccess = true
        viewModel.confirmPairing()
      },
      onCancel = { viewModel.cancelPairing() },
    )
  }

  if (showPairingSuccess) {
    PairingSuccessDialog(
      receiverName = pairingReceiverName.ifBlank { state.activeReceiverName },
      transportLabel = state.activeTransport?.displayName ?: "Local connection",
      onContinue = {
        showPairingSuccess = false
        navigateToTab(MicrophoneRoute)
      },
    )
  }
}

@Composable
fun PhonemicPairingDialog(
  pairing: ConnectionState.PairingRequired,
  onConfirm: () -> Unit,
  onCancel: () -> Unit,
) {
  val semantic = LocalPhoneMicColors.current
  var submitting by rememberSaveable(pairing.challengeHex) { mutableStateOf(false) }
  val code = pairing.verificationCode
  val grouped = if (code.length == 6) "${code.take(3)}  ${code.takeLast(3)}" else code

  Dialog(
    onDismissRequest = { if (!submitting) onCancel() },
    properties = DialogProperties(usePlatformDefaultWidth = false),
  ) {
    Surface(
      shape = RoundedCornerShape(24.dp),
      color = MaterialTheme.colorScheme.surfaceContainerLowest,
      modifier = Modifier.padding(horizontal = 24.dp).fillMaxWidth().testTag("pairing_dialog"),
    ) {
      Column(modifier = Modifier.padding(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
            Icon(
              imageVector = Icons.Filled.Shield,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.padding(12.dp).size(24.dp),
            )
          }
          Spacer(Modifier.width(12.dp))
          Column(modifier = Modifier.weight(1f)) {
            Text("Confirm pairing", style = MaterialTheme.typography.headlineSmall)
            Text(
              "${pairing.receiver.name} · ${pairing.transport.shortLabel}",
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          IconButton(onClick = { if (!submitting) onCancel() }) {
            Icon(
              imageVector = Icons.Filled.Close,
              contentDescription = "Close pairing dialog",
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }

        Spacer(Modifier.height(16.dp))
        Surface(
          shape = RoundedCornerShape(16.dp),
          color = MaterialTheme.colorScheme.surfaceContainerLow,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
          modifier = Modifier.fillMaxWidth(),
        ) {
          Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
          ) {
            Text(
              "Verification code",
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            Text(
              text = grouped,
              style = MaterialTheme.typography.displayLarge,
              fontFamily = LocalMonoFontFamily.current,
              color = semantic.liveSignal,
            )
          }
        }

        Spacer(Modifier.height(14.dp))
        Text(
          text = "Check that this code also appears on your computer. Confirm only when both codes match.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          textAlign = TextAlign.Center,
          modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.height(16.dp))
        PrimaryActionButton(
          text = "Confirm and Connect",
          onClick = {
            if (!submitting) {
              submitting = true
              onConfirm()
            }
          },
          enabled = !submitting,
          modifier = Modifier.fillMaxWidth().testTag("confirm_pairing_button"),
        )
        Spacer(Modifier.height(10.dp))
        SecondaryActionButton(
          text = "Cancel",
          onClick = onCancel,
          modifier = Modifier.fillMaxWidth().testTag("cancel_pairing_button"),
        )
      }
    }
  }
}

@Composable
private fun PairingSuccessDialog(
  receiverName: String,
  transportLabel: String,
  onContinue: () -> Unit,
) {
  val semantic = LocalPhoneMicColors.current
  Dialog(
    onDismissRequest = onContinue,
    properties = DialogProperties(usePlatformDefaultWidth = false),
  ) {
    Surface(
      shape = RoundedCornerShape(24.dp),
      color = MaterialTheme.colorScheme.surfaceContainerLowest,
      modifier = Modifier.padding(horizontal = 24.dp).fillMaxWidth().testTag("pairing_success_dialog"),
    ) {
      Column(
        modifier = Modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Box(
          modifier = Modifier.size(96.dp).background(semantic.liveSignalContainer, CircleShape),
          contentAlignment = Alignment.Center,
        ) {
          Box(
            modifier = Modifier.size(68.dp).background(semantic.liveSignal, CircleShape),
            contentAlignment = Alignment.Center,
          ) {
            Icon(
              imageVector = Icons.Filled.Check,
              contentDescription = null,
              tint = Color.White,
              modifier = Modifier.size(34.dp),
            )
          }
        }
        Spacer(Modifier.height(20.dp))
        Text(
          text = "Paired with $receiverName",
          style = MaterialTheme.typography.headlineMedium,
          textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
          text = "Your phone is now trusted and ready to use as a microphone.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        Surface(
          shape = RoundedCornerShape(16.dp),
          color = MaterialTheme.colorScheme.surfaceContainerLow,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
          modifier = Modifier.fillMaxWidth(),
        ) {
          Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
              Icon(
                imageVector = Icons.Filled.DesktopWindows,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(10.dp).size(20.dp),
              )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
              Text("$transportLabel connection", style = MaterialTheme.typography.titleMedium)
              Text(
                "Saved to Previously connected",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Icon(
              imageVector = Icons.Filled.VerifiedUser,
              contentDescription = null,
              tint = semantic.liveSignal,
              modifier = Modifier.size(20.dp),
            )
          }
        }
        Spacer(Modifier.height(24.dp))
        PrimaryActionButton(
          text = "Continue to Microphone",
          icon = Icons.Filled.Mic,
          onClick = onContinue,
          modifier = Modifier.fillMaxWidth().testTag("pairing_success_continue_button"),
        )
      }
    }
  }
}
