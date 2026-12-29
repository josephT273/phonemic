package com.t273.mic.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.t273.mic.core.model.ConnectionState
import com.t273.mic.core.model.MicStreamState
import com.t273.mic.core.model.TransportType
import com.t273.mic.designsystem.components.MonoReadoutTile
import com.t273.mic.designsystem.components.SectionHeader
import com.t273.mic.designsystem.components.SegmentedAudioMeter
import com.t273.mic.designsystem.components.StatusPill
import com.t273.mic.designsystem.components.StudioCard
import com.t273.mic.designsystem.theme.LocalMonoFontFamily
import com.t273.mic.designsystem.theme.LocalPhoneMicColors
import com.t273.mic.ui.PhoneMicUiState

@Composable
fun HomeScreen(
  state: PhoneMicUiState,
  hasMicPermission: Boolean,
  onRequestMicPermission: () -> Unit,
  onToggleStreaming: () -> Unit,
  onToggleMute: () -> Unit,
  onConfirmPairing: () -> Unit,
  onCancelPairing: () -> Unit,
  onOpenDevices: () -> Unit,
  onDisconnect: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val semantic = LocalPhoneMicColors.current
  val mono = LocalMonoFontFamily.current
  // ERROR and STOPPING are not live states. Only capture states that own the microphone.
  val isStreaming =
    state.micStreamState == MicStreamState.STREAMING ||
      state.micStreamState == MicStreamState.STARTING ||
      state.micStreamState == MicStreamState.PAUSED_AUDIO_FOCUS
  val isMuted = state.settings.audioConfig.muted
  val conn = state.connectionState

  val (statusLabel, dotColor, containerColor, contentColor) =
    when (conn) {
      is ConnectionState.Connected ->
        Quad(
          "Connected",
          semantic.liveSignal,
          semantic.liveSignalContainer,
          semantic.liveSignal,
        )
      is ConnectionState.PairingRequired ->
        Quad(
          "Pairing Required",
          semantic.warningAmber,
          semantic.warningContainer,
          semantic.warningAmber,
        )
      is ConnectionState.Connecting,
      is ConnectionState.Handshaking ->
        Quad(
          "Connecting",
          semantic.linkActive,
          semantic.linkActiveContainer,
          semantic.linkActive,
        )
      is ConnectionState.Reconnecting ->
        Quad(
          "Reconnecting #${conn.attempt}",
          semantic.warningAmber,
          semantic.warningContainer,
          semantic.warningAmber,
        )
      is ConnectionState.Discovering ->
        Quad(
          "Scanning",
          semantic.linkActive,
          semantic.linkActiveContainer,
          semantic.linkActive,
        )
      is ConnectionState.Error ->
        Quad(
          "Attention",
          semantic.clipRed,
          MaterialTheme.colorScheme.errorContainer,
          MaterialTheme.colorScheme.onErrorContainer,
        )
      is ConnectionState.Disconnected ->
        Quad(
          "Disconnected",
          MaterialTheme.colorScheme.onSurfaceVariant,
          MaterialTheme.colorScheme.surfaceContainerHigh,
          MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

  LazyColumn(
    modifier = modifier.fillMaxSize(),
    contentPadding = PaddingValues(16.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    if (!hasMicPermission) {
      item {
        StudioCard(
          containerColor = semantic.warningContainer,
          borderColor = semantic.warningAmber.copy(alpha = 0.5f),
        ) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
              imageVector = Icons.Filled.Warning,
              contentDescription = "Microphone permission required",
              tint = semantic.warningAmber,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = "Microphone Access Required",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text = "PhoneMic captures audio only when you start streaming.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
          Spacer(Modifier.height(12.dp))
          Button(
            onClick = onRequestMicPermission,
            modifier = Modifier.testTag("grant_mic_permission_button"),
          ) {
            Text("Grant Microphone Permission")
          }
        }
      }
    }

    item {
      AnimatedVisibility(visible = conn is ConnectionState.PairingRequired) {
        if (conn is ConnectionState.PairingRequired) {
          StudioCard(
            containerColor = semantic.warningContainer,
            borderColor = semantic.warningAmber,
          ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
              Icon(
                imageVector = Icons.Filled.VerifiedUser,
                contentDescription = "Pairing verification",
                tint = semantic.warningAmber,
              )
              Spacer(Modifier.width(10.dp))
              Text(
                text = "Pair with ${conn.receiver.name}",
                style = MaterialTheme.typography.titleMedium,
              )
            }
            Spacer(Modifier.height(8.dp))
            Text(
              text = "Verify this 6-digit code matches the `phonemic` CLI output on your computer:",
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))
            Text(
              text = conn.verificationCode,
              style = MaterialTheme.typography.headlineLarge,
              fontFamily = mono,
              color = MaterialTheme.colorScheme.onSurface,
              fontWeight = FontWeight.Bold,
            )
            Text(
              text = "Key fingerprint: ${conn.challengeHex}",
              style = MaterialTheme.typography.labelMedium,
              fontFamily = mono,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
              Button(
                onClick = onConfirmPairing,
                modifier = Modifier.weight(1f).testTag("confirm_pairing_button"),
              ) {
                Text("Trust & Pair")
              }
              OutlinedButton(
                onClick = onCancelPairing,
                modifier = Modifier.weight(1f).testTag("cancel_pairing_button"),
              ) {
                Text("Reject")
              }
            }
          }
        }
      }
    }

    item {
      StudioCard {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          SectionHeader(
            title = "Session Link",
            modifier = Modifier.weight(1f),
          )
          StatusPill(
            label = statusLabel,
            dotColor = dotColor,
            containerColor = containerColor,
            contentColor = contentColor,
          )
        }

        Spacer(Modifier.height(14.dp))

        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Icon(
            imageVector = Icons.Filled.Computer,
            contentDescription = "Selected computer",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
          )
          Spacer(Modifier.width(12.dp))
          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = state.activeReceiverName,
              style = MaterialTheme.typography.titleLarge,
              color = MaterialTheme.colorScheme.onSurface,
            )
            val subText =
              when (conn) {
                is ConnectionState.Connected ->
                  "${conn.transport.displayName} • ${conn.negotiatedCodec.displayName} ${conn.sampleRateHz / 1000} kHz"
                is ConnectionState.Error -> conn.message
                is ConnectionState.Reconnecting -> conn.reason
                else -> "Tap Devices to discover or enter local IP"
              }
            Text(
              text = subText,
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          if (conn is ConnectionState.Connected && conn.encrypted) {
            Icon(
              imageVector = Icons.Filled.Lock,
              contentDescription = "AES-256-GCM encrypted",
              tint = semantic.liveSignal,
              modifier = Modifier.size(18.dp),
            )
          }
        }

        Spacer(Modifier.height(14.dp))

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          val transportText = state.activeTransport?.shortLabel ?: state.settings.transportSelectionMode.name
          val transportIcon =
            when (state.activeTransport) {
              TransportType.USB -> Icons.Filled.Usb
              TransportType.WIFI -> Icons.Filled.Wifi
              TransportType.BLUETOOTH -> Icons.Filled.Bluetooth
              null -> Icons.Filled.Wifi
            }
          MonoReadoutTile(
            label = "Transport",
            value = transportText,
            modifier = Modifier.weight(1f),
            accentColor =
              if (state.activeTransport != null) semantic.linkActive
              else MaterialTheme.colorScheme.onSurfaceVariant,
          )
          MonoReadoutTile(
            label = "Microphone",
            value =
              when {
                !isStreaming -> "Standby"
                isMuted -> "Muted"
                else -> "Live"
              },
            modifier = Modifier.weight(1f),
            accentColor =
              when {
                !isStreaming -> MaterialTheme.colorScheme.onSurfaceVariant
                isMuted -> semantic.warningAmber
                else -> semantic.liveSignal
              },
          )
          MonoReadoutTile(
            label = "RTT",
            value = state.telemetry.rttMs?.let { "${"%.1f".format(it)} ms" } ?: "--",
            modifier = Modifier.weight(1f),
          )
        }

        Spacer(Modifier.height(12.dp))
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          OutlinedButton(
            onClick = onOpenDevices,
            modifier = Modifier.weight(1f).minimumInteractiveComponentSize().testTag("home_select_device_button"),
          ) {
            Text("Select Computer")
          }
          if (conn !is ConnectionState.Disconnected) {
            OutlinedButton(
              onClick = onDisconnect,
              modifier = Modifier.minimumInteractiveComponentSize().testTag("home_disconnect_button"),
            ) {
              Text("Disconnect")
            }
          }
        }
      }
    }

    item {
      StudioCard {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          SectionHeader(title = "Signal Monitor", modifier = Modifier.weight(1f))
          Text(
            text =
              "${state.settings.audioConfig.sampleRate.label} • ${state.settings.audioConfig.preferredCodec.displayName}",
            style = MaterialTheme.typography.labelMedium,
            fontFamily = mono,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        Spacer(Modifier.height(14.dp))
        SegmentedAudioMeter(
          metrics = state.audioLevels,
          isMuted = isMuted || !isStreaming,
        )
        Spacer(Modifier.height(18.dp))

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          FilledTonalButton(
            onClick = onToggleMute,
            modifier =
              Modifier
                .weight(1f)
                .height(54.dp)
                .testTag("mute_button"),
            colors =
              ButtonDefaults.filledTonalButtonColors(
                containerColor =
                  if (isMuted) semantic.warningContainer
                  else MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor =
                  if (isMuted) semantic.warningAmber
                  else MaterialTheme.colorScheme.onSurface,
              ),
          ) {
            Icon(
              imageVector = if (isMuted) Icons.Filled.MicOff else Icons.Filled.Mic,
              contentDescription = if (isMuted) "Unmute microphone" else "Mute microphone",
            )
            Spacer(Modifier.width(8.dp))
            Text(if (isMuted) "Unmute" else "Mute")
          }

          Button(
            onClick = {
              if (!hasMicPermission && !isStreaming) {
                onRequestMicPermission()
              } else {
                onToggleStreaming()
              }
            },
            modifier =
              Modifier
                .weight(1.4f)
                .height(54.dp)
                .testTag("stream_toggle_button"),
            colors =
              ButtonDefaults.buttonColors(
                containerColor =
                  if (isStreaming) MaterialTheme.colorScheme.error
                  else MaterialTheme.colorScheme.primary,
                contentColor =
                  if (isStreaming) MaterialTheme.colorScheme.onError
                  else MaterialTheme.colorScheme.onPrimary,
              ),
          ) {
            Icon(
              imageVector = if (isStreaming) Icons.Filled.Stop else Icons.Filled.PlayArrow,
              contentDescription = if (isStreaming) "Stop streaming" else "Start streaming",
            )
            Spacer(Modifier.width(8.dp))
            Text(if (isStreaming) "Stop Streaming" else "Start Streaming")
          }
        }
      }
    }

    item {
      StudioCard(
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        borderColor = MaterialTheme.colorScheme.outlineVariant,
      ) {
        SectionHeader(title = "Desktop Receiver Compatibility")
        Spacer(Modifier.height(8.dp))
        Text(
          text =
            "Run `phonemic` on your computer (Windows, macOS, or Linux) to expose this phone as a virtual system microphone for Discord, OBS Studio, Zoom, Meet, and browsers.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}

private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
