package com.t273.mic.di

import android.content.Context
import android.os.Build
import com.t273.mic.audio.AndroidAudioCaptureEngine
import com.t273.mic.audio.AudioCaptureEngine
import com.t273.mic.connection.ConnectionManager
import com.t273.mic.core.model.ConnectionState
import com.t273.mic.core.model.MicStreamState
import com.t273.mic.diagnostics.DiagnosticsRecorder
import com.t273.mic.diagnostics.InMemoryDiagnosticsRecorder
import com.t273.mic.security.KeystorePairingTokenStore
import com.t273.mic.security.PairingTokenStore
import com.t273.mic.service.AudioFocusCoordinator
import com.t273.mic.service.FocusEvent
import com.t273.mic.settings.DataStoreSettingsRepository
import com.t273.mic.settings.SettingsRepository
import com.t273.mic.transport.bluetooth.BluetoothAudioTransport
import com.t273.mic.transport.usb.UsbAudioTransport
import com.t273.mic.transport.wifi.WifiAudioTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class PhoneMicContainer(context: Context) {
  private val appContext = context.applicationContext
  private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

  val diagnostics: DiagnosticsRecorder = InMemoryDiagnosticsRecorder()
  val settingsRepository: SettingsRepository = DataStoreSettingsRepository(appContext)
  val tokenStore: KeystorePairingTokenStore = KeystorePairingTokenStore(appContext)

  val usbTransport = UsbAudioTransport(appContext, diagnostics)
  val wifiTransport =
    WifiAudioTransport(
      context = appContext,
      diagnostics = diagnostics,
      localNetworkOnlyProvider = { settingsRepository.settings.value.localNetworkOnly },
      preferUdpAudioProvider = { settingsRepository.settings.value.preferUdpAudioOverWifi },
    )
  val bluetoothTransport = BluetoothAudioTransport(appContext, diagnostics)

  val audioEngine: AudioCaptureEngine = AndroidAudioCaptureEngine(diagnostics)

  val connectionManager =
    ConnectionManager(
      transports = listOf(usbTransport, wifiTransport, bluetoothTransport),
      tokenStore = tokenStore,
      settingsRepository = settingsRepository,
      audioEngine = audioEngine,
      diagnostics = diagnostics,
      clientDisplayName = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
    )

  val audioFocusCoordinator = AudioFocusCoordinator(appContext, diagnostics)

  private val _micStreamState = MutableStateFlow(MicStreamState.IDLE)
  val micStreamState: StateFlow<MicStreamState> = _micStreamState.asStateFlow()

  init {
    appScope.launch {
      tokenStore.initialize()
      connectionManager.refreshCapabilities()
    }
  }

  suspend fun startMicrophoneCapture() {
    if (_micStreamState.value == MicStreamState.STREAMING ||
      _micStreamState.value == MicStreamState.STARTING
    ) {
      return
    }
    _micStreamState.value = MicStreamState.STARTING
    audioFocusCoordinator.requestFocus { event ->
      when (event) {
        FocusEvent.TRANSIENT_LOST -> {
          if (_micStreamState.value == MicStreamState.STREAMING) {
            _micStreamState.value = MicStreamState.PAUSED_AUDIO_FOCUS
            appScope.launch { setMuted(true) }
          }
        }
        FocusEvent.GAINED -> {
          if (_micStreamState.value == MicStreamState.PAUSED_AUDIO_FOCUS) {
            _micStreamState.value = MicStreamState.STREAMING
            appScope.launch { setMuted(false) }
          }
        }
        FocusEvent.PERMANENTLY_LOST -> {
          appScope.launch { stopMicrophoneCapture() }
        }
      }
    }

    try {
      val config = settingsRepository.settings.value.audioConfig
      audioEngine.start(config)
      _micStreamState.value = MicStreamState.STREAMING

      if (connectionManager.connectionState.value is ConnectionState.Disconnected) {
        connectionManager.connectAuto()
      }
    } catch (e: Exception) {
      _micStreamState.value = MicStreamState.ERROR
      diagnostics.error("Audio", "Failed to start microphone capture", e.message)
      audioFocusCoordinator.abandonFocus()
    }
  }

  suspend fun stopMicrophoneCapture() {
    if (_micStreamState.value == MicStreamState.IDLE) return
    _micStreamState.value = MicStreamState.STOPPING
    audioEngine.stop()
    audioFocusCoordinator.abandonFocus()
    _micStreamState.value = MicStreamState.IDLE
    diagnostics.info("Audio", "Microphone capture stopped")
  }

  suspend fun setMuted(muted: Boolean) {
    settingsRepository.updateAudioConfig { it.copy(muted = muted) }
    audioEngine.updateConfig(settingsRepository.settings.value.audioConfig)
    connectionManager.sendMuteControl(muted)
  }
}
