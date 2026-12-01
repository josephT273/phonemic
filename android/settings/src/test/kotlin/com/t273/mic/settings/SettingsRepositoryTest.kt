package com.t273.mic.settings

import com.t273.mic.core.model.SampleRate
import com.t273.mic.core.model.TransportSelectionMode
import com.t273.mic.core.model.TransportType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsRepositoryTest {

  @Test
  fun `default priority order is USB then Wi-Fi then Bluetooth`() {
    val repo = InMemorySettingsRepository()
    assertEquals(
      listOf(TransportType.USB, TransportType.WIFI, TransportType.BLUETOOTH),
      repo.settings.value.transportPriority,
    )
    assertTrue(repo.settings.value.localNetworkOnly)
    assertTrue(repo.settings.value.autoReconnect)
  }

  @Test
  fun `updating audio and transport settings updates state flow`() = runBlocking {
    val repo = InMemorySettingsRepository()
    repo.updateAudioConfig { it.copy(sampleRate = SampleRate.HZ_24000, muted = true) }
    repo.updateTransportSettings {
      it.copy(
        transportSelectionMode = TransportSelectionMode.MANUAL,
        manualTransport = TransportType.WIFI,
      )
    }

    assertEquals(SampleRate.HZ_24000, repo.settings.value.audioConfig.sampleRate)
    assertTrue(repo.settings.value.audioConfig.muted)
    assertEquals(TransportSelectionMode.MANUAL, repo.settings.value.transportSelectionMode)
    assertEquals(TransportType.WIFI, repo.settings.value.manualTransport)
  }
}
