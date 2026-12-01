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
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.t273.mic.core.model.AudioCodec
import com.t273.mic.core.model.AudioSourceMode
import com.t273.mic.core.model.FrameDurationMs
import com.t273.mic.core.model.MicStreamState
import com.t273.mic.core.model.OpusBitrate
import com.t273.mic.core.model.SampleRate
import com.t273.mic.designsystem.components.SectionHeader
import com.t273.mic.designsystem.components.SegmentedAudioMeter
import com.t273.mic.designsystem.components.StudioCard
import com.t273.mic.designsystem.theme.LocalMonoFontFamily
import com.t273.mic.ui.PhoneMicUiState
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StudioScreen(
  state: PhoneMicUiState,
  onToggleMute: () -> Unit,
  onGainChange: (Float) -> Unit,
  onNoiseSuppressionChange: (Boolean) -> Unit,
  onEchoCancellationChange: (Boolean) -> Unit,
  onAutoGainChange: (Boolean) -> Unit,
  onSourceModeChange: (AudioSourceMode) -> Unit,
  onSampleRateChange: (SampleRate) -> Unit,
  onCodecChange: (AudioCodec) -> Unit,
  onBitrateChange: (OpusBitrate) -> Unit,
  onFrameDurationChange: (FrameDurationMs) -> Unit,
  modifier: Modifier = Modifier,
) {
  val cfg = state.settings.audioConfig
  val mono = LocalMonoFontFamily.current
  val isLive = state.micStreamState != MicStreamState.IDLE

  LazyColumn(
    modifier = modifier.fillMaxSize(),
    contentPadding = PaddingValues(16.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    item {
      StudioCard {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          SectionHeader(title = "Microphone Studio", modifier = Modifier.weight(1f))
          FilledTonalButton(
            onClick = onToggleMute,
            modifier = Modifier.minimumInteractiveComponentSize().testTag("studio_mute_button"),
          ) {
            Icon(
              imageVector = if (cfg.muted) Icons.Filled.MicOff else Icons.Filled.Mic,
              contentDescription = if (cfg.muted) "Unmute" else "Mute",
            )
            Spacer(Modifier.width(6.dp))
            Text(if (cfg.muted) "Muted" else "Active")
          }
        }
        Spacer(Modifier.height(12.dp))
        SegmentedAudioMeter(
          metrics = state.audioLevels,
          isMuted = cfg.muted || !isLive,
        )
        Spacer(Modifier.height(14.dp))
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = "Input Gain",
            style = MaterialTheme.typography.titleMedium,
          )
          Row(verticalAlignment = Alignment.CenterVertically) {
            val formattedGain =
              if (cfg.inputGainDb >= 0f) "+${cfg.inputGainDb.roundToInt()} dB"
              else "${cfg.inputGainDb.roundToInt()} dB"
            Text(
              text = formattedGain,
              style = MaterialTheme.typography.titleMedium,
              fontFamily = mono,
              color = MaterialTheme.colorScheme.primary,
            )
            IconButton(
              onClick = { onGainChange(0f) },
              modifier = Modifier.minimumInteractiveComponentSize().testTag("reset_gain_button"),
            ) {
              Icon(
                imageVector = Icons.Filled.Refresh,
                contentDescription = "Reset gain to 0 dB",
              )
            }
          }
        }
        Slider(
          value = cfg.inputGainDb,
          onValueChange = onGainChange,
          valueRange = -12f..18f,
          steps = 29,
          modifier = Modifier.fillMaxWidth().testTag("input_gain_slider"),
        )
      }
    }

    item {
      StudioCard {
        SectionHeader(title = "Capture Source & Hardware DSP")
        Spacer(Modifier.height(8.dp))
        Text(
          text = "Uses single-stage Android hardware DSP where available so audio isn't double-processed.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          AudioSourceMode.entries.forEach { mode ->
            FilterChip(
              selected = cfg.sourceMode == mode,
              onClick = { onSourceModeChange(mode) },
              label = { Text(mode.label) },
              modifier = Modifier.minimumInteractiveComponentSize().testTag("source_chip_${mode.name}"),
            )
          }
        }
        Spacer(Modifier.height(10.dp))
        StudioToggleRow(
          title = "Noise Suppression",
          subtitle = "Hardware steady-noise reduction for fans and AC",
          checked = cfg.noiseSuppressionEnabled,
          onCheckedChange = onNoiseSuppressionChange,
          tag = "switch_noise_suppression",
        )
        StudioToggleRow(
          title = "Echo Cancellation",
          subtitle = "Recommended only when desktop speakers are used without headphones",
          checked = cfg.echoCancellationEnabled,
          onCheckedChange = onEchoCancellationChange,
          tag = "switch_echo_cancellation",
        )
        StudioToggleRow(
          title = "Automatic Gain Control",
          subtitle = "Normalizes speaking volume; disable for manual studio gain control",
          checked = cfg.automaticGainControlEnabled,
          onCheckedChange = onAutoGainChange,
          tag = "switch_agc",
        )
      }
    }

    item {
      StudioCard {
        SectionHeader(title = "Audio Encoding & Latency")
        Spacer(Modifier.height(10.dp))

        Text("Sample Rate (Mono)", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          SampleRate.entries.forEach { rate ->
            FilterChip(
              selected = cfg.sampleRate == rate,
              onClick = { onSampleRateChange(rate) },
              label = { Text(rate.label) },
              modifier = Modifier.minimumInteractiveComponentSize().testTag("sample_rate_${rate.hz}"),
            )
          }
        }

        Spacer(Modifier.height(12.dp))
        Text("Codec", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          AudioCodec.entries.forEach { codec ->
            FilterChip(
              selected = cfg.preferredCodec == codec,
              onClick = { onCodecChange(codec) },
              label = { Text(codec.displayName) },
              modifier = Modifier.minimumInteractiveComponentSize().testTag("codec_${codec.name}"),
            )
          }
        }

        if (cfg.preferredCodec == AudioCodec.OPUS) {
          Spacer(Modifier.height(12.dp))
          Text("Opus Bitrate", style = MaterialTheme.typography.titleMedium)
          Spacer(Modifier.height(6.dp))
          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            OpusBitrate.entries.forEach { bitrate ->
              FilterChip(
                selected = cfg.opusBitrate == bitrate,
                onClick = { onBitrateChange(bitrate) },
                label = { Text(bitrate.label) },
                modifier = Modifier.minimumInteractiveComponentSize().testTag("bitrate_${bitrate.bps}"),
              )
            }
          }
        }

        Spacer(Modifier.height(12.dp))
        Text("Frame Size", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          FrameDurationMs.entries.forEach { duration ->
            FilterChip(
              selected = cfg.frameDurationMs == duration,
              onClick = { onFrameDurationChange(duration) },
              label = { Text(duration.label) },
              modifier = Modifier.minimumInteractiveComponentSize().testTag("frame_${duration.ms}"),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun StudioToggleRow(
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
