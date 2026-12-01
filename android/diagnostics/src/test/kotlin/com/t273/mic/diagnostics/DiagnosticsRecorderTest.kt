package com.t273.mic.diagnostics

import com.t273.mic.core.model.AudioCodec
import com.t273.mic.core.model.ConnectionQuality
import com.t273.mic.core.model.DiagnosticSeverity
import com.t273.mic.core.model.TransportType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsRecorderTest {

  @Test
  fun `ring buffer caps entries and exports telemetry report`() {
    val recorder = InMemoryDiagnosticsRecorder(maxEntries = 3)
    recorder.info("Audio", "Start")
    recorder.warn("Wi-Fi", "Jitter spike")
    recorder.error("USB", "Cable unplugged")
    recorder.info("Audio", "Recovered")

    assertEquals(3, recorder.logs.value.size)
    assertEquals(DiagnosticSeverity.WARNING, recorder.logs.value.first().severity)

    recorder.updateTelemetry {
      it.copy(
        transportType = TransportType.USB,
        activeCodec = AudioCodec.OPUS,
        rttMs = 6.2,
        packetLossPercent = 0f,
        encrypted = true,
      )
    }
    assertEquals(ConnectionQuality.EXCELLENT, recorder.telemetry.value.quality)
    val report = recorder.exportReport()
    assertTrue(report.contains("USB Data"))
    assertTrue(report.contains("Excellent"))
  }
}
