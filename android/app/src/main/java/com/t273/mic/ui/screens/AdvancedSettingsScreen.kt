package com.t273.mic.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.t273.mic.core.model.AudioCodec
import com.t273.mic.core.model.AudioSourceMode
import com.t273.mic.core.model.FrameDurationMs
import com.t273.mic.core.model.OpusBitrate
import com.t273.mic.core.model.SampleRate
import com.t273.mic.designsystem.components.BackHeader
import com.t273.mic.designsystem.components.PhonemicCard
import com.t273.mic.designsystem.components.PhonemicSwitch
import com.t273.mic.designsystem.components.PrimaryActionButton
import com.t273.mic.designsystem.components.SecondaryActionButton
import com.t273.mic.designsystem.components.SettingGroup
import com.t273.mic.designsystem.components.SettingRow
import com.t273.mic.designsystem.theme.LocalPhoneMicColors
import com.t273.mic.ui.PhoneMicUiState

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AdvancedSettingsScreen(
  state: PhoneMicUiState,
  onBack: () -> Unit,
  onSampleRateChange: (SampleRate) -> Unit,
  onFrameDurationChange: (FrameDurationMs) -> Unit,
  onCodecChange: (AudioCodec) -> Unit,
  onBitrateChange: (OpusBitrate) -> Unit,
  onSourceModeChange: (AudioSourceMode) -> Unit,
  onLocalNetworkOnlyChange: (Boolean) -> Unit,
  onPreferUdpChange: (Boolean) -> Unit,
  onBluetoothEnabledChange: (Boolean) -> Unit,
  onRunConnectionTest: () -> Unit,
  onForgetAllPaired: () -> Unit,
  onOpenDiagnostics: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val config = state.settings.audioConfig
  val semantic = LocalPhoneMicColors.current

  LazyColumn(
    modifier = modifier,
    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp),
    verticalArrangement = Arrangement.spacedBy(18.dp),
  ) {
    item { BackHeader(title = "Advanced & troubleshooting", onBack = onBack) }

    item {
      PhonemicCard(modifier = Modifier.fillMaxWidth()) {
        Text("Audio quality controls", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text(
          "Sample rate",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          SampleRate.entries.forEach { rate ->
            FilterChip(
              selected = config.sampleRate == rate,
              onClick = { onSampleRateChange(rate) },
              label = { Text(rate.label) },
              modifier = Modifier.testTag("sample_rate_${rate.hz}"),
              colors =
                FilterChipDefaults.filterChipColors(
                  selectedContainerColor = semantic.liveSignalContainer,
                  selectedLabelColor = semantic.liveSignal,
                ),
            )
          }
        }
        Spacer(Modifier.height(12.dp))
        Text(
          "Buffer size (frame duration)",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          FrameDurationMs.entries.forEach { duration ->
            FilterChip(
              selected = config.frameDurationMs == duration,
              onClick = { onFrameDurationChange(duration) },
              label = { Text(duration.label) },
              modifier = Modifier.testTag("frame_${duration.ms}"),
              colors =
                FilterChipDefaults.filterChipColors(
                  selectedContainerColor = semantic.liveSignalContainer,
                  selectedLabelColor = semantic.liveSignal,
                ),
            )
          }
        }
        Spacer(Modifier.height(12.dp))
        Text(
          "Codec",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          AudioCodec.entries.forEach { codec ->
            FilterChip(
              selected = config.preferredCodec == codec,
              onClick = { onCodecChange(codec) },
              label = { Text(codec.displayName) },
              modifier = Modifier.testTag("codec_${codec.name}"),
              colors =
                FilterChipDefaults.filterChipColors(
                  selectedContainerColor = semantic.liveSignalContainer,
                  selectedLabelColor = semantic.liveSignal,
                ),
            )
          }
        }
        if (config.preferredCodec == AudioCodec.OPUS) {
          Spacer(Modifier.height(12.dp))
          Text(
            "Opus bitrate",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Spacer(Modifier.height(6.dp))
          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            OpusBitrate.entries.forEach { bitrate ->
              FilterChip(
                selected = config.opusBitrate == bitrate,
                onClick = { onBitrateChange(bitrate) },
                label = { Text(bitrate.label) },
                modifier = Modifier.testTag("bitrate_${bitrate.bps}"),
                colors =
                  FilterChipDefaults.filterChipColors(
                    selectedContainerColor = semantic.liveSignalContainer,
                    selectedLabelColor = semantic.liveSignal,
                  ),
              )
            }
          }
        }
        Spacer(Modifier.height(12.dp))
        Text(
          "Capture source",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          AudioSourceMode.entries.forEach { mode ->
            FilterChip(
              selected = config.sourceMode == mode,
              onClick = { onSourceModeChange(mode) },
              label = { Text(mode.label) },
              modifier = Modifier.testTag("source_chip_${mode.name}"),
              colors =
                FilterChipDefaults.filterChipColors(
                  selectedContainerColor = semantic.liveSignalContainer,
                  selectedLabelColor = semantic.liveSignal,
                ),
            )
          }
        }
      }
    }

    item {
      SettingGroup(title = "Technical preferences") {
        SettingRow(
          title = "Local network only",
          subtitle = "Block public IP addresses for Wi-Fi streaming.",
          trailing = {
            PhonemicSwitch(
              checked = state.settings.localNetworkOnly,
              onCheckedChange = onLocalNetworkOnlyChange,
              contentDescription = "Local network only",
              modifier = Modifier.testTag("switch_local_network_only"),
            )
          },
        )
        SettingRow(
          title = "Prefer UDP audio",
          subtitle = "Lower delay than TCP when the receiver supports it.",
          trailing = {
            PhonemicSwitch(
              checked = state.settings.preferUdpAudioOverWifi,
              onCheckedChange = onPreferUdpChange,
              contentDescription = "Prefer UDP audio",
              modifier = Modifier.testTag("switch_prefer_udp"),
            )
          },
        )
        SettingRow(
          title = "Bluetooth transport",
          subtitle = "Include bonded RFCOMM receivers when choosing a connection.",
          trailing = {
            PhonemicSwitch(
              checked = state.settings.bluetoothEnabled,
              onCheckedChange = onBluetoothEnabledChange,
              contentDescription = "Bluetooth transport",
              modifier = Modifier.testTag("switch_bt_enabled"),
            )
          },
        )
      }
    }

    item {
      PhonemicCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
      ) {
        Text("Troubleshooting", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(10.dp))
        SecondaryActionButton(
          text = "Run connection test",
          icon = Icons.Filled.NetworkCheck,
          onClick = onRunConnectionTest,
          modifier = Modifier.fillMaxWidth().testTag("run_connection_test_button"),
        )
        Spacer(Modifier.height(8.dp))
        SecondaryActionButton(
          text = "Open diagnostics",
          icon = Icons.Filled.BugReport,
          onClick = onOpenDiagnostics,
          modifier = Modifier.fillMaxWidth().testTag("open_diagnostics_button"),
        )
        Spacer(Modifier.height(8.dp))
        PrimaryActionButton(
          text = "Forget all paired computers",
          icon = Icons.Filled.DeleteForever,
          onClick = onForgetAllPaired,
          containerColor = MaterialTheme.colorScheme.errorContainer,
          contentColor = MaterialTheme.colorScheme.onErrorContainer,
          modifier = Modifier.fillMaxWidth().testTag("forget_all_paired_button"),
        )
      }
    }

    item {
      PhonemicCard(
        modifier = Modifier.fillMaxWidth(),
        borderColor = MaterialTheme.colorScheme.outlineVariant,
      ) {
        Text(
          "Phonemic for Android · Version 1.0.0",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))
        Text(
          "Encrypted local audio over USB, Wi-Fi, and Bluetooth. No cloud services.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}
