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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.t273.mic.core.model.ConnectionState
import com.t273.mic.core.model.MicStreamState
import com.t273.mic.designsystem.components.AppHeader
import com.t273.mic.designsystem.components.MicrophoneOrb
import com.t273.mic.designsystem.components.PhonemicCard
import com.t273.mic.designsystem.components.PrimaryActionButton
import com.t273.mic.designsystem.components.SecondaryActionButton
import com.t273.mic.designsystem.components.StatusBadge
import com.t273.mic.designsystem.components.WaveformBars
import com.t273.mic.designsystem.components.formatConnectedDuration
import com.t273.mic.designsystem.theme.LocalPhoneMicColors
import com.t273.mic.ui.PhoneMicUiState
import kotlinx.coroutines.delay

@Composable
fun MicrophoneScreen(
  state: PhoneMicUiState,
  hasMicPermission: Boolean,
  onRequestMicPermission: () -> Unit,
  onToggleStreaming: () -> Unit,
  onToggleMute: () -> Unit,
  onOpenComputers: () -> Unit,
  onOpenSettings: () -> Unit,
  onOpenAudioSettings: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val semantic = LocalPhoneMicColors.current
  val connection = state.connectionState
  val connected = connection as? ConnectionState.Connected
  val micState = state.micStreamState
  val live = micState == MicStreamState.STREAMING || micState == MicStreamState.STARTING
  val muted = state.settings.audioConfig.muted || micState == MicStreamState.PAUSED_AUDIO_FOCUS

  val (title, subtitle) =
    when {
      micState == MicStreamState.ERROR ->
        "Microphone needs attention" to
          "Check microphone permission, then try again. Open advanced settings if the problem continues."
      micState == MicStreamState.STARTING ->
        "Starting microphone…" to "Connecting to your audio device."
      micState == MicStreamState.STOPPING ->
        "Stopping microphone…" to "Finishing the current audio stream."
      micState == MicStreamState.PAUSED_AUDIO_FOCUS ->
        "Microphone paused" to "Another app is using audio. Phonemic resumes when audio focus returns."
      muted && live ->
        "Microphone muted" to
          "You are still connected to ${state.activeReceiverName}, but no audio is being sent."
      live ->
        "Microphone is live" to
          "Your voice is streaming clearly to ${state.activeReceiverName}."
      else ->
        "Microphone paused" to
          "Tap Start Microphone to send clear audio to ${state.activeReceiverName}."
    }

  val elapsed by
    produceState(initialValue = "00:00", key1 = connected?.connectedSinceEpochMs) {
      val since = connected?.connectedSinceEpochMs
      if (since == null) {
        value = "00:00"
        return@produceState
      }
      while (true) {
        value = formatConnectedDuration(since)
        delay(1_000L)
      }
    }

  LazyColumn(
    modifier = modifier,
    contentPadding = PaddingValues(bottom = 28.dp),
  ) {
    item {
      AppHeader(
        title = "Phonemic",
        showLogo = true,
        action = {
          Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
          ) {
            IconButton(
              onClick = onOpenSettings,
              modifier = Modifier.size(46.dp).testTag("open_settings_button"),
            ) {
              Icon(
                imageVector = Icons.Filled.Settings,
                contentDescription = "Settings",
                tint = MaterialTheme.colorScheme.onSurface,
              )
            }
          }
        },
      )
    }

    item {
      PhonemicCard(modifier = Modifier.padding(horizontal = 20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.secondaryContainer,
          ) {
            Icon(
              imageVector = Icons.Filled.Computer,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onSecondaryContainer,
              modifier = Modifier.padding(10.dp).size(24.dp),
            )
          }
          Spacer(Modifier.width(12.dp))
          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = state.activeReceiverName,
              style = MaterialTheme.typography.titleLarge,
              color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(3.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
              val (label, dotColor, container, contentColor) =
                when (connection) {
                  is ConnectionState.Connected ->
                    MicStatusQuad("Live", semantic.liveSignal, semantic.liveSignalContainer, semantic.liveSignal)
                  is ConnectionState.PairingRequired ->
                    MicStatusQuad("Pairing", semantic.warningAmber, semantic.warningContainer, semantic.warningAmber)
                  is ConnectionState.Connecting,
                  is ConnectionState.Handshaking ->
                    MicStatusQuad("Connecting", semantic.linkActive, semantic.linkActiveContainer, semantic.linkActive)
                  is ConnectionState.Reconnecting ->
                    MicStatusQuad("Reconnecting", semantic.warningAmber, semantic.warningContainer, semantic.warningAmber)
                  is ConnectionState.Error ->
                    MicStatusQuad(
                      "Attention",
                      MaterialTheme.colorScheme.error,
                      MaterialTheme.colorScheme.errorContainer,
                      MaterialTheme.colorScheme.onErrorContainer,
                    )
                  else ->
                    MicStatusQuad(
                      "Ready",
                      semantic.liveSignal,
                      semantic.liveSignalContainer,
                      semantic.liveSignal,
                    )
                }
              StatusBadge(label = label, color = dotColor, containerColor = container)
              Spacer(Modifier.width(8.dp))
              Text(
                text = state.activeTransport?.shortLabel ?: "No link",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
          SecondaryActionButton(
            text = if (connected != null) "Switch" else "Connect",
            onClick = onOpenComputers,
            modifier = Modifier.testTag("home_select_device_button"),
          )
        }
      }
    }

    if (!hasMicPermission) {
      item {
        PhonemicCard(
          modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
          containerColor = semantic.warningContainer,
          borderColor = semantic.warningAmber.copy(alpha = 0.4f),
        ) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
              imageVector = Icons.Filled.Warning,
              contentDescription = null,
              tint = semantic.warningAmber,
            )
            Spacer(Modifier.width(10.dp))
            Column {
              Text("Microphone access required", style = MaterialTheme.typography.titleMedium)
              Text(
                "Android needs permission before Phonemic can capture audio.",
                style = MaterialTheme.typography.bodyMedium,
              )
            }
          }
          Spacer(Modifier.height(12.dp))
          PrimaryActionButton(
            text = "Grant microphone permission",
            onClick = onRequestMicPermission,
            modifier = Modifier.fillMaxWidth().testTag("grant_mic_permission_button"),
          )
        }
      }
    }

    item {
      Column(
        modifier = Modifier.fillMaxWidth().padding(top = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        MicrophoneOrb(
          micState = micState,
          muted = muted,
          modifier = Modifier.testTag("microphone_orb"),
        )
        Spacer(Modifier.height(18.dp))
        WaveformBars(
          metrics = state.audioLevels,
          active = live && !muted,
          barColor = if (muted) semantic.warningAmber else semantic.liveSignal,
        )
        Spacer(Modifier.height(22.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text(
            text = title,
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground,
          )
          if (connected != null && (live || muted)) {
            Spacer(Modifier.width(8.dp))
            Text(
              text = elapsed,
              style = MaterialTheme.typography.labelLarge,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
        Spacer(Modifier.height(8.dp))
        Text(
          text = subtitle,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          textAlign = TextAlign.Center,
          modifier = Modifier.padding(horizontal = 32.dp),
        )
      }
    }

    item {
      Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 24.dp)) {
        if (live || micState == MicStreamState.PAUSED_AUDIO_FOCUS) {
          Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val muteEnabled = micState != MicStreamState.STARTING
            SecondaryActionButton(
              text = if (muted) "Unmute" else "Mute",
              icon = if (muted) Icons.Filled.Mic else Icons.Filled.MicOff,
              onClick = onToggleMute,
              enabled = muteEnabled,
              modifier = Modifier.weight(1f).testTag("mute_button"),
              contentColor = if (muted) semantic.warningAmber else MaterialTheme.colorScheme.onSurface,
            )
            PrimaryActionButton(
              text = "Stop",
              icon = Icons.Filled.Stop,
              onClick = onToggleStreaming,
              modifier = Modifier.weight(1f).testTag("stream_toggle_button"),
              containerColor = MaterialTheme.colorScheme.errorContainer,
              contentColor = MaterialTheme.colorScheme.onErrorContainer,
            )
          }
        } else {
          PrimaryActionButton(
            text = if (micState == MicStreamState.ERROR) "Try again" else "Start Microphone",
            icon = Icons.Filled.Mic,
            onClick = {
              if (!hasMicPermission) onRequestMicPermission() else onToggleStreaming()
            },
            modifier = Modifier.fillMaxWidth().testTag("stream_toggle_button"),
          )
          Spacer(Modifier.height(12.dp))
          Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SecondaryActionButton(
              text = if (muted) "Unmute" else "Mute",
              icon = if (muted) Icons.Filled.Mic else Icons.Filled.MicOff,
              onClick = onToggleMute,
              modifier = Modifier.weight(1f).testTag("mute_button"),
            )
            SecondaryActionButton(
              text = "Audio preset",
              icon = Icons.Filled.Tune,
              onClick = onOpenAudioSettings,
              modifier = Modifier.weight(1f).testTag("audio_preset_button"),
            )
          }
        }
      }
    }
  }
}

private data class MicStatusQuad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
