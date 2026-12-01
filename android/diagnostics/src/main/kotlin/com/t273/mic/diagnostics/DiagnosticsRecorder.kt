package com.t273.mic.diagnostics

import com.t273.mic.core.model.DiagnosticLogEntry
import com.t273.mic.core.model.DiagnosticSeverity
import com.t273.mic.core.model.StreamTelemetry
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

interface DiagnosticsRecorder {
  val logs: StateFlow<List<DiagnosticLogEntry>>
  val telemetry: StateFlow<StreamTelemetry>

  fun log(
    category: String,
    severity: DiagnosticSeverity,
    message: String,
    detail: String? = null,
  )

  fun info(category: String, message: String, detail: String? = null) =
    log(category, DiagnosticSeverity.INFO, message, detail)

  fun warn(category: String, message: String, detail: String? = null) =
    log(category, DiagnosticSeverity.WARNING, message, detail)

  fun error(category: String, message: String, detail: String? = null) =
    log(category, DiagnosticSeverity.ERROR, message, detail)

  fun updateTelemetry(transform: (StreamTelemetry) -> StreamTelemetry)

  fun resetTelemetry()

  fun clearLogs()

  fun exportReport(): String
}

class InMemoryDiagnosticsRecorder(
  private val maxEntries: Int = 400,
  private val timeProvider: () -> Long = { System.currentTimeMillis() },
) : DiagnosticsRecorder {

  private val idCounter = AtomicLong(0L)
  private val _logs = MutableStateFlow<List<DiagnosticLogEntry>>(emptyList())
  override val logs: StateFlow<List<DiagnosticLogEntry>> = _logs.asStateFlow()

  private val _telemetry = MutableStateFlow(StreamTelemetry())
  override val telemetry: StateFlow<StreamTelemetry> = _telemetry.asStateFlow()

  override fun log(
    category: String,
    severity: DiagnosticSeverity,
    message: String,
    detail: String?,
  ) {
    val entry =
      DiagnosticLogEntry(
        id = idCounter.incrementAndGet(),
        timestampEpochMs = timeProvider(),
        category = category,
        severity = severity,
        message = message,
        detail = detail,
      )
    _logs.update { current ->
      val updated = current + entry
      if (updated.size > maxEntries) updated.takeLast(maxEntries) else updated
    }
  }

  override fun updateTelemetry(transform: (StreamTelemetry) -> StreamTelemetry) {
    _telemetry.update(transform)
  }

  override fun resetTelemetry() {
    _telemetry.value = StreamTelemetry()
  }

  override fun clearLogs() {
    _logs.value = emptyList()
  }

  override fun exportReport(): String {
    val t = _telemetry.value
    val builder = StringBuilder()
    builder.appendLine("=== PhoneMic Diagnostics Snapshot ===")
    builder.appendLine("Transport: ${t.transportType?.displayName ?: "Offline"}")
    builder.appendLine("Quality: ${t.quality.label}")
    builder.appendLine("Codec: ${t.activeCodec.displayName}")
    builder.appendLine("Encrypted: ${t.encrypted}")
    builder.appendLine("RTT (ms): ${t.rttMs?.let { "%.1f".format(it) } ?: "N/A"}")
    builder.appendLine("Jitter (ms): ${"%.2f".format(t.jitterMs)}")
    builder.appendLine("Bitrate (kbps): ${"%.1f".format(t.bitrateKbps)}")
    builder.appendLine("Packet Loss (%): ${"%.2f".format(t.packetLossPercent)}")
    builder.appendLine(
      "Buffer: ${t.bufferQueuedFrames}/${t.bufferCapacityFrames} frames (${"%.0f".format(t.bufferFillPercent)}%)"
    )
    builder.appendLine("Frames Sent: ${t.framesSent}, Dropped: ${t.framesDropped}")
    builder.appendLine("Underruns: ${t.underruns}, Overruns: ${t.overruns}")
    builder.appendLine("Receiver Queue: ${t.receiverQueueDepth}, Receiver Dropped: ${t.receiverDroppedFrames}")
    builder.appendLine("--- Recent Events ---")
    _logs.value.takeLast(50).forEach { entry ->
      val detailSuffix = entry.detail?.let { " | $it" } ?: ""
      builder.appendLine("[${entry.severity}] [${entry.category}] ${entry.message}$detailSuffix")
    }
    return builder.toString()
  }
}
