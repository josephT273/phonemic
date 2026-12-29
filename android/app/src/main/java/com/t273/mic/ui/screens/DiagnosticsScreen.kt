package com.t273.mic.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.t273.mic.core.model.ConnectionQuality
import com.t273.mic.core.model.DiagnosticSeverity
import com.t273.mic.designsystem.components.MonoReadoutTile
import com.t273.mic.designsystem.components.SectionHeader
import com.t273.mic.designsystem.components.StatusPill
import com.t273.mic.designsystem.components.StudioCard
import com.t273.mic.designsystem.theme.LocalMonoFontFamily
import com.t273.mic.designsystem.theme.LocalPhoneMicColors
import com.t273.mic.ui.PhoneMicUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

@Composable
fun DiagnosticsScreen(
  state: PhoneMicUiState,
  onClearLogs: () -> Unit,
  onExportReport: () -> String,
  snackbarHostState: SnackbarHostState,
  modifier: Modifier = Modifier,
  onBack: (() -> Unit)? = null,
) {
  val t = state.telemetry
  val semantic = LocalPhoneMicColors.current
  val mono = LocalMonoFontFamily.current
  val context = LocalContext.current
  val scope = rememberCoroutineScope()

  val (qualityColor, qualityBg) =
    when (t.quality) {
      ConnectionQuality.EXCELLENT,
      ConnectionQuality.GOOD -> semantic.liveSignal to semantic.liveSignalContainer
      ConnectionQuality.FAIR -> semantic.warningAmber to semantic.warningContainer
      ConnectionQuality.POOR -> semantic.clipRed to MaterialTheme.colorScheme.errorContainer
      ConnectionQuality.OFFLINE ->
        MaterialTheme.colorScheme.onSurfaceVariant to MaterialTheme.colorScheme.surfaceContainerHigh
    }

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
        if (onBack != null) {
          IconButton(
            onClick = onBack,
            modifier = Modifier.minimumInteractiveComponentSize().testTag("diagnostics_back_button"),
          ) {
            Icon(
              imageVector = Icons.AutoMirrored.Filled.ArrowBack,
              contentDescription = "Back",
            )
          }
        }
        Column(modifier = Modifier.weight(1f)) {
          Text("Diagnostics", style = MaterialTheme.typography.headlineSmall)
          Text(
            "Real-time link telemetry, jitter, buffer health, and event logs",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        Row {
          IconButton(
            onClick = {
              val report = onExportReport()
              val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
              cm.setPrimaryClip(ClipData.newPlainText("PhoneMic Diagnostics", report))
              scope.launch { snackbarHostState.showSnackbar("Diagnostics copied to clipboard") }
            },
            modifier = Modifier.minimumInteractiveComponentSize().testTag("copy_diagnostics_button"),
          ) {
            Icon(
              imageVector = Icons.Filled.ContentCopy,
              contentDescription = "Copy diagnostics snapshot",
            )
          }
          IconButton(
            onClick = onClearLogs,
            modifier = Modifier.minimumInteractiveComponentSize().testTag("clear_logs_button"),
          ) {
            Icon(
              imageVector = Icons.Filled.DeleteSweep,
              contentDescription = "Clear diagnostic logs",
            )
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
          SectionHeader(title = "Stream Telemetry", modifier = Modifier.weight(1f))
          StatusPill(
            label = t.quality.label,
            dotColor = qualityColor,
            containerColor = qualityBg,
            contentColor = qualityColor,
          )
        }
        Spacer(Modifier.height(12.dp))
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          MonoReadoutTile(
            label = "Round-Trip RTT",
            value = t.rttMs?.let { "${"%.1f".format(it)} ms" } ?: "--",
            modifier = Modifier.weight(1f),
          )
          MonoReadoutTile(
            label = "Jitter",
            value = "${"%.2f".format(t.jitterMs)} ms",
            modifier = Modifier.weight(1f),
          )
        }
        Spacer(Modifier.height(10.dp))
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          MonoReadoutTile(
            label = "Bitrate",
            value = "${"%.1f".format(t.bitrateKbps)} kbps",
            modifier = Modifier.weight(1f),
          )
          MonoReadoutTile(
            label = "Packet Loss",
            value = "${"%.2f".format(t.packetLossPercent)}%",
            modifier = Modifier.weight(1f),
            accentColor =
              if (t.packetLossPercent > 1f) semantic.clipRed
              else MaterialTheme.colorScheme.onSurface,
          )
        }
        Spacer(Modifier.height(10.dp))
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          MonoReadoutTile(
            label = "Audio Buffer",
            value = "${t.bufferQueuedFrames}/${t.bufferCapacityFrames} (${t.bufferFillPercent.toInt()}%)",
            modifier = Modifier.weight(1f),
          )
          MonoReadoutTile(
            label = "Transport / Codec",
            value =
              "${t.transportType?.shortLabel ?: "None"} • ${t.activeCodec.displayName}",
            modifier = Modifier.weight(1f),
          )
        }
        Spacer(Modifier.height(10.dp))
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          MonoReadoutTile(
            label = "Frames Sent / Drop",
            value = "${t.framesSent} / ${t.framesDropped}",
            modifier = Modifier.weight(1f),
          )
          MonoReadoutTile(
            label = "Underrun / Overrun",
            value = "${t.underruns} / ${t.overruns}",
            modifier = Modifier.weight(1f),
          )
        }
      }
    }

    item {
      SectionHeader(
        title = "Event & Error Logs",
        trailing = "${state.logs.size} entries",
      )
    }

    if (state.logs.isEmpty()) {
      item {
        StudioCard(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
          Text(
            text = "No diagnostic events recorded yet.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    } else {
      val reversed = state.logs.asReversed()
      items(reversed, key = { it.id }) { entry ->
        val sevColor =
          when (entry.severity) {
            DiagnosticSeverity.INFO -> semantic.linkActive
            DiagnosticSeverity.WARNING -> semantic.warningAmber
            DiagnosticSeverity.ERROR -> semantic.clipRed
          }
        StudioCard {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text(
              text = "[${entry.category}] ${entry.severity.name}",
              style = MaterialTheme.typography.labelMedium,
              fontFamily = mono,
              color = sevColor,
            )
            Text(
              text = formatTime(entry.timestampEpochMs),
              style = MaterialTheme.typography.labelSmall,
              fontFamily = mono,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          Spacer(Modifier.height(4.dp))
          Text(
            text = entry.message,
            style = MaterialTheme.typography.bodyMedium,
          )
          if (!entry.detail.isNullOrBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(
              text = entry.detail.orEmpty(),
              style = MaterialTheme.typography.labelMedium,
              fontFamily = mono,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }
    }
  }
}

private fun formatTime(epochMs: Long): String {
  val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
  return fmt.format(Date(epochMs))
}
