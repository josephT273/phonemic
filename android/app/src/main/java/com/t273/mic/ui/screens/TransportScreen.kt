package com.t273.mic.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.t273.mic.core.model.TransportCapability
import com.t273.mic.core.model.TransportSelectionMode
import com.t273.mic.core.model.TransportSupportStatus
import com.t273.mic.core.model.TransportType
import com.t273.mic.designsystem.components.SectionHeader
import com.t273.mic.designsystem.components.StatusPill
import com.t273.mic.designsystem.components.StudioCard
import com.t273.mic.designsystem.theme.LocalMonoFontFamily
import com.t273.mic.designsystem.theme.LocalPhoneMicColors
import com.t273.mic.ui.PhoneMicUiState

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TransportScreen(
  state: PhoneMicUiState,
  onSelectionModeChange: (TransportSelectionMode) -> Unit,
  onManualTransportChange: (TransportType) -> Unit,
  onMovePriorityUp: (TransportType) -> Unit,
  onAutoReconnectChange: (Boolean) -> Unit,
  onLocalNetworkOnlyChange: (Boolean) -> Unit,
  onPreferUdpChange: (Boolean) -> Unit,
  onBluetoothEnabledChange: (Boolean) -> Unit,
  onRefreshCapabilities: () -> Unit,
  onRequestUsbPermission: () -> Unit,
  onRequestBluetoothPermission: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val settings = state.settings
  val semantic = LocalPhoneMicColors.current
  val mono = LocalMonoFontFamily.current

  LazyColumn(
    modifier = modifier.fillMaxSize(),
    contentPadding = PaddingValues(16.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    item {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text("Transport Settings", style = MaterialTheme.typography.headlineSmall)
          Text(
            "Configure USB, local Wi-Fi, and Bluetooth priority and security",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        IconButton(
          onClick = onRefreshCapabilities,
          modifier = Modifier.minimumInteractiveComponentSize().testTag("refresh_transports_button"),
        ) {
          Icon(
            imageVector = Icons.Filled.Refresh,
            contentDescription = "Refresh transport status",
          )
        }
      }
    }

    item {
      StudioCard {
        SectionHeader(title = "Selection Policy")
        Spacer(Modifier.height(10.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          FilterChip(
            selected = settings.transportSelectionMode == TransportSelectionMode.AUTO,
            onClick = { onSelectionModeChange(TransportSelectionMode.AUTO) },
            label = { Text("Automatic Priority") },
            modifier = Modifier.minimumInteractiveComponentSize().testTag("mode_auto_chip"),
          )
          FilterChip(
            selected = settings.transportSelectionMode == TransportSelectionMode.MANUAL,
            onClick = { onSelectionModeChange(TransportSelectionMode.MANUAL) },
            label = { Text("Manual Override") },
            modifier = Modifier.minimumInteractiveComponentSize().testTag("mode_manual_chip"),
          )
        }

        if (settings.transportSelectionMode == TransportSelectionMode.MANUAL) {
          Spacer(Modifier.height(12.dp))
          Text("Preferred Transport", style = MaterialTheme.typography.titleMedium)
          Spacer(Modifier.height(6.dp))
          FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TransportType.entries.forEach { type ->
              FilterChip(
                selected = settings.manualTransport == type,
                onClick = { onManualTransportChange(type) },
                label = { Text(type.displayName) },
                modifier = Modifier.minimumInteractiveComponentSize().testTag("manual_transport_${type.name}"),
              )
            }
          }
        } else {
          Spacer(Modifier.height(12.dp))
          Text("Automatic Priority Order", style = MaterialTheme.typography.titleMedium)
          Spacer(Modifier.height(6.dp))
          settings.transportPriority.forEachIndexed { index, type ->
            Row(
              modifier = Modifier.fillMaxWidth().minimumInteractiveComponentSize(),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                text = "${index + 1}.",
                style = MaterialTheme.typography.labelLarge,
                fontFamily = mono,
                color = MaterialTheme.colorScheme.primary,
              )
              Spacer(Modifier.width(10.dp))
              Text(
                text = type.displayName,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
              )
              if (index > 0) {
                IconButton(
                  onClick = { onMovePriorityUp(type) },
                  modifier = Modifier.minimumInteractiveComponentSize().testTag("priority_up_${type.name}"),
                ) {
                  Icon(
                    imageVector = Icons.Filled.ArrowUpward,
                    contentDescription = "Move ${type.displayName} higher",
                  )
                }
              }
            }
          }
        }

        Spacer(Modifier.height(8.dp))
        TransportToggleRow(
          title = "Auto-Reconnect",
          subtitle = "Automatically recover if USB or Wi-Fi briefly drops",
          checked = settings.autoReconnect,
          onCheckedChange = onAutoReconnectChange,
          tag = "switch_auto_reconnect",
        )
      }
    }

    TransportType.entries.forEach { type ->
      val capability = state.capabilities[type]
      item(key = type.name) {
        TransportCapabilityCard(
          type = type,
          capability = capability,
          settings = settings,
          onLocalNetworkOnlyChange = onLocalNetworkOnlyChange,
          onPreferUdpChange = onPreferUdpChange,
          onBluetoothEnabledChange = onBluetoothEnabledChange,
          onRequestUsbPermission = onRequestUsbPermission,
          onRequestBluetoothPermission = onRequestBluetoothPermission,
        )
      }
    }
  }
}

@Composable
private fun TransportCapabilityCard(
  type: TransportType,
  capability: TransportCapability?,
  settings: com.t273.mic.settings.PhoneMicSettings,
  onLocalNetworkOnlyChange: (Boolean) -> Unit,
  onPreferUdpChange: (Boolean) -> Unit,
  onBluetoothEnabledChange: (Boolean) -> Unit,
  onRequestUsbPermission: () -> Unit,
  onRequestBluetoothPermission: () -> Unit,
) {
  val semantic = LocalPhoneMicColors.current
  val status = capability?.status ?: TransportSupportStatus.DISCONNECTED
  val (dotColor, bgColor, fgColor) =
    when (status) {
      TransportSupportStatus.AVAILABLE ->
        Triple(semantic.liveSignal, semantic.liveSignalContainer, semantic.liveSignal)
      TransportSupportStatus.PERMISSION_REQUIRED ->
        Triple(semantic.warningAmber, semantic.warningContainer, semantic.warningAmber)
      TransportSupportStatus.HARDWARE_UNAVAILABLE,
      TransportSupportStatus.UNSUPPORTED_CONFIGURATION ->
        Triple(
          semantic.clipRed,
          MaterialTheme.colorScheme.errorContainer,
          MaterialTheme.colorScheme.onErrorContainer,
        )
      TransportSupportStatus.DISCONNECTED ->
        Triple(
          MaterialTheme.colorScheme.onSurfaceVariant,
          MaterialTheme.colorScheme.surfaceContainerHigh,
          MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

  val icon =
    when (type) {
      TransportType.USB -> Icons.Filled.Usb
      TransportType.WIFI -> Icons.Filled.Wifi
      TransportType.BLUETOOTH -> Icons.Filled.Bluetooth
    }

  StudioCard {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Icon(
        imageVector = icon,
        contentDescription = type.displayName,
        tint = semantic.linkActive,
      )
      Spacer(Modifier.width(10.dp))
      Text(
        text = capability?.title ?: type.displayName,
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.weight(1f),
      )
      StatusPill(
        label = status.label,
        dotColor = dotColor,
        containerColor = bgColor,
        contentColor = fgColor,
      )
    }

    Spacer(Modifier.height(8.dp))
    Text(
      text = capability?.summary ?: "Checking hardware availability…",
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurface,
    )

    if (capability != null && capability.limitations.isNotEmpty()) {
      Spacer(Modifier.height(8.dp))
      capability.limitations.forEach { note ->
        Text(
          text = "• $note",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }

    if (type == TransportType.USB && status == TransportSupportStatus.PERMISSION_REQUIRED) {
      Spacer(Modifier.height(10.dp))
      Button(
        onClick = onRequestUsbPermission,
        modifier = Modifier.testTag("grant_usb_permission_button"),
      ) {
        Text("Grant USB Accessory Permission")
      }
    }

    if (type == TransportType.WIFI) {
      Spacer(Modifier.height(8.dp))
      TransportToggleRow(
        title = "Local Network Only",
        subtitle = "Block public/internet IPs and restrict streaming to private LAN/hotspot",
        checked = settings.localNetworkOnly,
        onCheckedChange = onLocalNetworkOnlyChange,
        tag = "switch_local_network_only",
      )
      TransportToggleRow(
        title = "Prefer UDP Audio Datagrams",
        subtitle = "Lower latency than TCP when receiver enables UDP audio port",
        checked = settings.preferUdpAudioOverWifi,
        onCheckedChange = onPreferUdpChange,
        tag = "switch_prefer_udp",
      )
    }

    if (type == TransportType.BLUETOOTH) {
      Spacer(Modifier.height(8.dp))
      if (status == TransportSupportStatus.PERMISSION_REQUIRED) {
        OutlinedButton(
          onClick = onRequestBluetoothPermission,
          modifier = Modifier.minimumInteractiveComponentSize().testTag("grant_bt_permission_button"),
        ) {
          Text("Grant Bluetooth Permission")
        }
        Spacer(Modifier.height(6.dp))
      }
      TransportToggleRow(
        title = "Enable Bluetooth SPP Transport",
        subtitle = "Include bonded RFCOMM desktop receivers in auto-selection",
        checked = settings.bluetoothEnabled,
        onCheckedChange = onBluetoothEnabledChange,
        tag = "switch_bt_enabled",
      )
    }
  }
}

@Composable
private fun TransportToggleRow(
  title: String,
  subtitle: String,
  checked: Boolean,
  onCheckedChange: (Boolean) -> Unit,
  tag: String,
) {
  Row(
    modifier = Modifier.fillMaxWidth().minimumInteractiveComponentSize(),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(modifier = Modifier.weight(1f)) {
      Text(title, style = MaterialTheme.typography.titleMedium)
      Text(
        subtitle,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
    Spacer(Modifier.width(12.dp))
    Switch(
      checked = checked,
      onCheckedChange = onCheckedChange,
      modifier = Modifier.testTag(tag),
    )
  }
}
