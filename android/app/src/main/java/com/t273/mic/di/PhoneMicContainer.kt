package com.t273.mic.di

import android.content.Context
import android.os.Build
import com.t273.mic.audio.AndroidAudioCaptureEngine
import com.t273.mic.audio.AudioCaptureEngine
import com.t273.mic.audio.AudioCaptureState
import com.t273.mic.connection.ConnectionManager
import com.t273.mic.core.model.AudioConfig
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns all microphone hardware access. The foreground service is the only component that issues
 * start/stop commands; the ViewModel observes state and sends service intents.
 */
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

  private val microphoneMutex = Mutex()

  private val _micStreamState = MutableStateFlow(MicStreamState.IDLE)
  val micStreamState: StateFlow<MicStreamState> = _micStreamState.asStateFlow()

  /** Temporary interruption state used while another app holds audio focus. */
  @Volatile private var focusPaused = false

  init {
    appScope.launch {
      tokenStore.initialize()
      connectionManager.refreshCapabilities()
    }
    appScope.launch {
      audioEngine.captureState.collect { capture ->
        val current = _micStreamState.value
        val activeStates =
          current == MicStreamState.STREAMING || current == MicStreamState.STARTING
        when (capture) {
          is AudioCaptureState.Failed -> {
            if (activeStates || current == MicStreamState.PAUSED_AUDIO_FOCUS) {
              _micStreamState.value = MicStreamState.ERROR
              audioFocusCoordinator.abandonFocus()
              focusPaused = false
            }
          }
          // Idle transitions are produced by intentional start/stop work. The capture engine
          // always reports Failed when a worker terminates on its own, so Idle is not an error.
          else -> Unit
        }
      }
    }
  }

  val captureState: StateFlow<AudioCaptureState> = audioEngine.captureState

  suspend fun startMicrophoneCapture(): Boolean =
    microphoneMutex.withLock {
      val current = _micStreamState.value
      if (current == MicStreamState.STARTING ||
        current == MicStreamState.STREAMING ||
        current == MicStreamState.PAUSED_AUDIO_FOCUS
      ) {
        return@withLock true
      }

      _micStreamState.value = MicStreamState.STARTING

      val granted = audioFocusCoordinator.requestFocus(::onFocusEvent)
      if (!granted) {
        _micStreamState.value = MicStreamState.ERROR
        diagnostics.error(
          "Audio",
          "Audio focus was denied. Close other calling or recording apps and try again.",
        )
        return@withLock false
      }

      return@withLock try {
        audioEngine.start(settingsRepository.settings.value.audioConfig)
        applyEffectiveAudioConfig()
        _micStreamState.value =
          if (focusPaused) MicStreamState.PAUSED_AUDIO_FOCUS else MicStreamState.STREAMING
        diagnostics.info("Audio", "Microphone capture is live")
        appScope.launch {
          if (connectionManager.connectionState.value is ConnectionState.Disconnected) {
            connectionManager.connectAuto()
          }
        }
        true
      } catch (e: Exception) {
        _micStreamState.value = MicStreamState.ERROR
        audioFocusCoordinator.abandonFocus()
        diagnostics.error("Audio", "Failed to start microphone capture", e.message)
        false
      }
    }

  suspend fun stopMicrophoneCapture() {
    microphoneMutex.withLock {
      if (_micStreamState.value == MicStreamState.IDLE) return@withLock
      _micStreamState.value = MicStreamState.STOPPING
      focusPaused = false
      runCatching { audioEngine.stop() }
        .onFailure { diagnostics.warn("Audio", "Capture stop reported an error", it.message) }
      audioFocusCoordinator.abandonFocus()
      _micStreamState.value = MicStreamState.IDLE
      diagnostics.info("Audio", "Microphone capture stopped")
    }
  }

  /** Called from Service.onDestroy; ensures capture is really stopped before the service dies. */
  fun stopMicrophoneCaptureBlocking() {
    runBlocking {
      withTimeoutOrNull(3_000L) { stopMicrophoneCapture() }
    }
  }

  /** Applies an audio setting. Restarts capture when live, preserving the connection. */
  suspend fun updateAudioConfig(transform: (AudioConfig) -> AudioConfig) {
    val previous = settingsRepository.settings.value.audioConfig
    settingsRepository.updateAudioConfig(transform)
    val updated = settingsRepository.settings.value.audioConfig

    microphoneMutex.withLock {
      val live =
        _micStreamState.value == MicStreamState.STREAMING ||
          _micStreamState.value == MicStreamState.PAUSED_AUDIO_FOCUS
      if (!live) {
        audioEngine.updateConfig(updated)
        connectionManager.notifyAudioReconfigured(updated)
        return@withLock
      }

      _micStreamState.value = MicStreamState.STARTING
      try {
        audioEngine.start(updated)
        applyEffectiveAudioConfig()
        _micStreamState.value =
          if (focusPaused) MicStreamState.PAUSED_AUDIO_FOCUS else MicStreamState.STREAMING
        connectionManager.notifyAudioReconfigured(updated)
        diagnostics.info("Audio", "Applied audio configuration while live")
      } catch (e: Exception) {
        diagnostics.error(
          "Audio",
          "Audio configuration change failed; restoring previous settings",
          e.message,
        )
        settingsRepository.updateAudioConfig { previous }
        try {
          audioEngine.start(previous)
          applyEffectiveAudioConfig()
          _micStreamState.value =
            if (focusPaused) MicStreamState.PAUSED_AUDIO_FOCUS else MicStreamState.STREAMING
        } catch (restoreError: Exception) {
          _micStreamState.value = MicStreamState.ERROR
          audioFocusCoordinator.abandonFocus()
          diagnostics.error("Audio", "Could not restore previous audio settings", restoreError.message)
        }
      }
    }
  }

  suspend fun setMuted(muted: Boolean) {
    if (settingsRepository.settings.value.audioConfig.muted == muted) return
    settingsRepository.updateAudioConfig { it.copy(muted = muted) }
    if (_micStreamState.value == MicStreamState.STREAMING ||
      _micStreamState.value == MicStreamState.PAUSED_AUDIO_FOCUS
    ) {
      audioEngine.updateConfig(settingsRepository.settings.value.audioConfig)
    }
    connectionManager.sendMuteControl(muted)
  }

  suspend fun toggleMuted() {
    setMuted(!settingsRepository.settings.value.audioConfig.muted)
  }

  suspend fun clearPairedReceivers() {
    tokenStore.clearAll()
    settingsRepository.setSelectedReceiverId(null)
  }

  fun requestAudioFocusNow(): Boolean =
    audioFocusCoordinator.requestFocus(::onFocusEvent)

  private fun onFocusEvent(event: FocusEvent) {
    when (event) {
      FocusEvent.TRANSIENT_LOST -> {
        val current = _micStreamState.value
        if (current == MicStreamState.STREAMING) {
          focusPaused = true
          _micStreamState.value = MicStreamState.PAUSED_AUDIO_FOCUS
          applyEffectiveAudioConfig()
          diagnostics.warn("Audio", "Microphone paused while another app uses audio")
        }
      }
      FocusEvent.GAINED -> {
        if (focusPaused) {
          focusPaused = false
          applyEffectiveAudioConfig()
          if (_micStreamState.value == MicStreamState.PAUSED_AUDIO_FOCUS) {
            _micStreamState.value = MicStreamState.STREAMING
          }
          diagnostics.info("Audio", "Microphone resumed after audio focus returned")
        }
      }
      FocusEvent.PERMANENTLY_LOST -> {
        if (_micStreamState.value != MicStreamState.IDLE &&
          _micStreamState.value != MicStreamState.STOPPING
        ) {
          appScope.launch { stopMicrophoneCapture() }
        }
      }
    }
  }

  private fun applyEffectiveAudioConfig() {
    val config = settingsRepository.settings.value.audioConfig
    audioEngine.updateConfig(config.copy(muted = config.muted || focusPaused))
  }
}
