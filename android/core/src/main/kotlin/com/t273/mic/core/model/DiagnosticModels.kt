package com.t273.mic.core.model

enum class DiagnosticSeverity {
  INFO,
  WARNING,
  ERROR,
}

data class DiagnosticLogEntry(
  val id: Long,
  val timestampEpochMs: Long,
  val category: String,
  val severity: DiagnosticSeverity,
  val message: String,
  val detail: String? = null,
)

enum class ConnectionQuality(val label: String) {
  EXCELLENT("Excellent"),
  GOOD("Good"),
  FAIR("Fair"),
  POOR("Poor"),
  OFFLINE("Offline"),
}

data class StreamTelemetry(
  val rttMs: Double? = null,
  val jitterMs: Double = 0.0,
  val bitrateKbps: Double = 0.0,
  val packetLossPercent: Float = 0f,
  val bufferFillPercent: Float = 0f,
  val bufferCapacityFrames: Int = 16,
  val bufferQueuedFrames: Int = 0,
  val framesSent: Long = 0L,
  val framesDropped: Long = 0L,
  val underruns: Long = 0L,
  val overruns: Long = 0L,
  val activeCodec: AudioCodec = AudioCodec.OPUS,
  val encrypted: Boolean = false,
  val transportType: TransportType? = null,
  val receiverQueueDepth: Int = 0,
  val receiverDroppedFrames: Long = 0L,
) {
  val quality: ConnectionQuality
    get() {
      if (transportType == null) return ConnectionQuality.OFFLINE
      val rtt = rttMs ?: return ConnectionQuality.GOOD
      return when {
        packetLossPercent <= 0.5f && rtt < 15.0 -> ConnectionQuality.EXCELLENT
        packetLossPercent <= 2.0f && rtt < 40.0 -> ConnectionQuality.GOOD
        packetLossPercent <= 5.0f && rtt < 90.0 -> ConnectionQuality.FAIR
        else -> ConnectionQuality.POOR
      }
    }
}
