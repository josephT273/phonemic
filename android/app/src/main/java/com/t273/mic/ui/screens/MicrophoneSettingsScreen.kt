package com.t273.mic.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.t273.mic.core.model.AudioCodec
import com.t273.mic.core.model.AudioQualityPreset
import com.t273.mic.core.model.FrameDurationMs
import com.t273.mic.core.model.OpusBitrate
import com.t273.mic.core.model.SampleRate
import com.t273.mic.designsystem.components.BackHeader
import com.t273.mic.designsystem.components.MonoText
import com.t273.mic.designsystem.components.PhonemicCard
import com.t273.mic.designsystem.components.PhonemicSwitch
import com.t273.mic.designsystem.components.SettingGroup
import com.t273.mic.designsystem.components.SettingRow
import com.t273.mic.designsystem.theme.LocalPhoneMicColors
import com.t273.mic.ui.PhoneMicUiState
import kotlin.math.roundToInt

@Composable
fun MicrophoneSettingsScreen(
  state: PhoneMicUiState,
  onBack: () -> Unit,
  onGainChange: (Float) -> Unit,
  onNoiseSuppressionChange: (Boolean) -> Unit,
  onEchoCancellationChange: (Boolean) -> Unit,
  onQualityPresetChange: (AudioQualityPreset) -> Unit,
  modifier: Modifier = Modifier,
) {
  val config = state.settings.audioConfig
  val semantic = LocalPhoneMicColors.current
  val volumePercent = (((config.inputGainDb + 12f) / 30f) * 100f).roundToInt().coerceIn(0, 100)
  val selectedPreset =
    when {
      config.sampleRate == SampleRate.HZ_48000 &&
        config.preferredCodec == AudioCodec.OPUS &&
        config.opusBitrate == OpusBitrate.KBPS_64 &&
        config.frameDurationMs == FrameDurationMs.MS_20 &&
        config.noiseSuppressionEnabled &&
        config.automaticGainControlEnabled -> AudioQualityPreset.CLEAR_VOICE
      config.sampleRate == SampleRate.HZ_48000 &&
        config.opusBitrate == OpusBitrate.KBPS_96 &&
        !config.noiseSuppressionEnabled -> AudioQualityPreset.STUDIO
      config.sampleRate == SampleRate.HZ_24000 &&
        config.opusBitrate == OpusBitrate.KBPS_24 -> AudioQualityPreset.BATTERY_SAVER
      else -> null
    }

  LazyColumn(
    modifier = modifier,
    contentPadding = PaddingValues(bottom = 28.dp),
    verticalArrangement = Arrangement.spacedBy(18.dp),
  ) {
    item { BackHeader(title = "Microphone settings", onBack = onBack) }

    item {
      PhonemicCard(modifier = Modifier.padding(horizontal = 20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text(
            "Input volume",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f),
          )
          MonoText(text = "$volumePercent%", color = MaterialTheme.colorScheme.primary)
        }
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
          Icon(
            imageVector = Icons.AutoMirrored.Filled.VolumeDown,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Slider(
            value = config.inputGainDb,
            onValueChange = onGainChange,
            valueRange = -12f..18f,
            steps = 29,
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp).testTag("input_gain_slider"),
            colors =
              SliderDefaults.colors(
                thumbColor = MaterialTheme.colorScheme.primary,
                activeTrackColor = MaterialTheme.colorScheme.primary,
                inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
              ),
          )
          Icon(
            imageVector = Icons.AutoMirrored.Filled.VolumeUp,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        Text(
          "Adjusts how loudly your voice is sent to your computer.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }

    item {
      Column(modifier = Modifier.padding(horizontal = 20.dp)) {
        SettingGroup(title = "Voice clarity") {
          SettingRow(
            title = "Noise reduction",
            subtitle = "Softens background fans, keyboards and room noise.",
            trailing = {
              PhonemicSwitch(
                checked = config.noiseSuppressionEnabled,
                onCheckedChange = onNoiseSuppressionChange,
                contentDescription = "Noise reduction",
                modifier = Modifier.testTag("switch_noise_suppression"),
              )
            },
          )
          SettingRow(
            title = "Echo cancellation",
            subtitle = "Prevents speaker audio from looping back during calls.",
            trailing = {
              PhonemicSwitch(
                checked = config.echoCancellationEnabled,
                onCheckedChange = onEchoCancellationChange,
                contentDescription = "Echo cancellation",
                modifier = Modifier.testTag("switch_echo_cancellation"),
              )
            },
          )
        }
      }
    }

    item {
      Column(modifier = Modifier.padding(horizontal = 20.dp)) {
        Text(
          "Quality preset",
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
        )
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
          AudioQualityPreset.entries.forEach { preset ->
            val selected = selectedPreset == preset
            Surface(
              shape = MaterialTheme.shapes.large,
              color =
                if (selected) MaterialTheme.colorScheme.surfaceContainerLowest
                else MaterialTheme.colorScheme.surfaceContainerLowest,
              border =
                BorderStroke(
                  if (selected) 2.dp else 1.dp,
                  if (selected) MaterialTheme.colorScheme.primary
                  else MaterialTheme.colorScheme.outlineVariant,
                ),
              onClick = { onQualityPresetChange(preset) },
              modifier = Modifier.fillMaxWidth().testTag("quality_preset_${preset.name}"),
            ) {
              Row(
                modifier = Modifier.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Column(modifier = Modifier.weight(1f)) {
                  Text(
                    text = if (preset == AudioQualityPreset.CLEAR_VOICE) "Clear voice (Recommended)" else preset.label,
                    style = MaterialTheme.typography.titleMedium,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                  )
                  Spacer(Modifier.height(3.dp))
                  Text(
                    text = preset.description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                }
                Spacer(Modifier.width(12.dp))
                Icon(
                  imageVector = if (selected) Icons.Filled.CheckCircle else Icons.Filled.GraphicEq,
                  contentDescription = null,
                  tint =
                    if (selected) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.outlineVariant,
                )
              }
            }
          }
        }
        Spacer(Modifier.height(10.dp))
        Text(
          text =
            "${config.sampleRate.label} · ${config.frameDurationMs.label} · ${config.preferredCodec.displayName}",
          style = MaterialTheme.typography.bodySmall,
          color = semantic.monoReadout,
        )
      }
    }
  }
}
