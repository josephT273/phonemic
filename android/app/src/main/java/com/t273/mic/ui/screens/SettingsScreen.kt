package com.t273.mic.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.t273.mic.core.model.TransportType
import com.t273.mic.designsystem.components.AppHeader
import com.t273.mic.designsystem.components.PhonemicSwitch
import com.t273.mic.designsystem.components.SettingGroup
import com.t273.mic.designsystem.components.SettingRow
import com.t273.mic.designsystem.theme.LocalPhoneMicColors
import com.t273.mic.settings.AppThemeMode
import com.t273.mic.ui.PhoneMicUiState

@Composable
fun SettingsScreen(
  state: PhoneMicUiState,
  onOpenMicrophoneSettings: () -> Unit,
  onAutoReconnectChange: (Boolean) -> Unit,
  onPreferredTransportChange: (TransportType) -> Unit,
  onThemeModeChange: (AppThemeMode) -> Unit,
  onOpenAdvanced: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val semantic = LocalPhoneMicColors.current
  val audio = state.settings.audioConfig

  LazyColumn(
    modifier = modifier,
    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp),
    verticalArrangement = Arrangement.spacedBy(20.dp),
  ) {
    item {
      AppHeader(
        title = "Settings",
        subtitle = "Sound quality, connections, and appearance",
      )
    }

    item {
      SettingGroup(title = "Microphone") {
        SettingRow(
          title = "Microphone & sound",
          subtitle =
            "Input volume ${audio.inputGainDb.toInt()} dB · " +
              if (audio.noiseSuppressionEnabled) "Noise reduction on" else "Noise reduction off",
          onClick = onOpenMicrophoneSettings,
          trailing = {
            Icon(
              imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          },
        )
      }
    }

    item {
      SettingGroup(title = "Connection") {
        SettingRow(
          title = "Automatic reconnection",
          subtitle = "Reconnect to your last trusted computer",
          trailing = {
            PhonemicSwitch(
              checked = state.settings.autoReconnect,
              onCheckedChange = onAutoReconnectChange,
              contentDescription = "Automatic reconnection",
              modifier = Modifier.testTag("switch_auto_reconnect"),
            )
          },
        )
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
          Text(
            "Preferred connection",
            style = MaterialTheme.typography.titleMedium,
          )
          Spacer(Modifier.height(10.dp))
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TransportType.entries.forEach { type ->
              val selected = state.settings.manualTransport == type
              Surface(
                shape = RoundedCornerShape(12.dp),
                color =
                  if (selected) semantic.liveSignalContainer
                  else MaterialTheme.colorScheme.surfaceContainerLow,
                border =
                  BorderStroke(
                    1.dp,
                    if (selected) semantic.liveSignal.copy(alpha = 0.5f)
                    else MaterialTheme.colorScheme.outlineVariant,
                  ),
                modifier =
                  Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onPreferredTransportChange(type) }
                    .testTag("preferred_transport_${type.name}"),
              ) {
                Column(
                  modifier = Modifier.padding(vertical = 10.dp),
                  horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                  Icon(
                    imageVector = transportIcon(type),
                    contentDescription = null,
                    tint =
                      if (selected) semantic.liveSignal
                      else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                  )
                  Spacer(Modifier.height(4.dp))
                  Text(
                    text = type.shortLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color =
                      if (selected) semantic.liveSignal
                      else MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                }
              }
            }
          }
        }
      }
    }

    item {
      SettingGroup(title = "Appearance") {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
          Text("App theme", style = MaterialTheme.typography.titleMedium)
          Spacer(Modifier.height(10.dp))
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemeChoice(
              label = "Light",
              icon = Icons.Filled.LightMode,
              selected = state.settings.themeMode == AppThemeMode.LIGHT,
              onClick = { onThemeModeChange(AppThemeMode.LIGHT) },
              modifier = Modifier.weight(1f),
            )
            ThemeChoice(
              label = "Dark",
              icon = Icons.Filled.DarkMode,
              selected = state.settings.themeMode == AppThemeMode.DARK,
              onClick = { onThemeModeChange(AppThemeMode.DARK) },
              modifier = Modifier.weight(1f),
            )
            ThemeChoice(
              label = "System",
              icon = Icons.Filled.PhoneAndroid,
              selected = state.settings.themeMode == AppThemeMode.SYSTEM,
              onClick = { onThemeModeChange(AppThemeMode.SYSTEM) },
              modifier = Modifier.weight(1f),
            )
          }
        }
      }
    }

    item {
      SettingGroup(title = "Advanced") {
        SettingRow(
          title = "Audio & troubleshooting",
          subtitle = "Sample rate, diagnostics, and connection logs",
          onClick = onOpenAdvanced,
          trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
              Icon(
                imageVector = Icons.Filled.Tune,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
              )
              Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          },
        )
      }
    }
  }
}

@Composable
private fun ThemeChoice(
  label: String,
  icon: ImageVector,
  selected: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val semantic = LocalPhoneMicColors.current
  Surface(
    shape = RoundedCornerShape(12.dp),
    color =
      if (selected) semantic.liveSignalContainer
      else MaterialTheme.colorScheme.surfaceContainerLow,
    border =
      BorderStroke(
        1.dp,
        if (selected) semantic.liveSignal else MaterialTheme.colorScheme.outlineVariant,
      ),
    modifier = modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick),
  ) {
    Row(
      modifier = Modifier.padding(vertical = 12.dp),
      horizontalArrangement = Arrangement.Center,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Icon(
        imageVector = icon,
        contentDescription = null,
        tint = if (selected) semantic.liveSignal else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(16.dp),
      )
      Spacer(Modifier.size(6.dp))
      Text(
        text = label,
        style = MaterialTheme.typography.labelLarge,
        color =
          if (selected) semantic.liveSignal else MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

private fun transportIcon(type: TransportType): ImageVector =
  when (type) {
    TransportType.USB -> Icons.Filled.Usb
    TransportType.WIFI -> Icons.Filled.Wifi
    TransportType.BLUETOOTH -> Icons.Filled.Bluetooth
  }
