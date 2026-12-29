package com.t273.mic.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.PhoneMicApplication
import com.t273.mic.core.model.AudioCodec
import com.t273.mic.core.model.AudioLevelMetrics
import com.t273.mic.core.model.AudioQualityPreset
import com.t273.mic.core.model.AudioSourceMode
import com.t273.mic.core.model.ConnectionState
import com.t273.mic.core.model.DiagnosticLogEntry
import com.t273.mic.core.model.FrameDurationMs
import com.t273.mic.core.model.MicStreamState
import com.t273.mic.core.model.OpusBitrate
import com.t273.mic.core.model.PairedReceiver
import com.t273.mic.core.model.ReceiverEndpoint
import com.t273.mic.core.model.SampleRate
import com.t273.mic.core.model.StreamTelemetry
import com.t273.mic.core.model.TransportCapability
import com.t273.mic.core.model.TransportSelectionMode
import com.t273.mic.core.model.TransportType
import com.t273.mic.service.PhoneMicForegroundService
import com.t273.mic.settings.PhoneMicSettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class PhoneMicUiState(
  val settings: PhoneMicSettings = PhoneMicSettings(),
  val connectionState: ConnectionState = ConnectionState.Disconnected,
  val micStreamState: MicStreamState = MicStreamState.IDLE,
  val audioLevels: AudioLevelMetrics = AudioLevelMetrics.SILENT,
  val capabilities: Map<TransportType, TransportCapability> = emptyMap(),
  val discoveredEndpoints: List<ReceiverEndpoint> = emptyList(),
  val pairedReceivers: List<PairedReceiver> = emptyList(),
  val telemetry: StreamTelemetry = StreamTelemetry(),
  val logs: List<DiagnosticLogEntry> = emptyList(),
  val isScanning: Boolean = false,
  val statusBannerMessage: String? = null,
) {
  val activeReceiverName: String
    get() =
      when (val c = connectionState) {
        is ConnectionState.Connected -> c.receiver.name
        is ConnectionState.Connecting -> c.receiver.name
        is ConnectionState.Handshaking -> c.receiver.name
        is ConnectionState.PairingRequired -> c.receiver.name
        is ConnectionState.Reconnecting -> c.receiver.name
        else -> {
          val selectedId = settings.selectedReceiverId
          pairedReceivers.firstOrNull { it.id == selectedId }?.name
            ?: discoveredEndpoints.firstOrNull { it.id == selectedId }?.name
            ?: "No computer selected"
        }
      }

  val activeTransport: TransportType?
    get() =
      when (val c = connectionState) {
        is ConnectionState.Connected -> c.transport
        is ConnectionState.Connecting -> c.transport
        is ConnectionState.Handshaking -> c.transport
        is ConnectionState.PairingRequired -> c.transport
        is ConnectionState.Reconnecting -> c.transport
        else -> null
      }
}

class PhoneMicViewModel(application: Application) : AndroidViewModel(application) {
  private val container = (application as PhoneMicApplication).container
  private val _isScanning = MutableStateFlow(false)
  private val _statusBanner = MutableStateFlow<String?>(null)
  private var connectJob: Job? = null
  private var scanJob: Job? = null

  val uiState: StateFlow<PhoneMicUiState> =
    combine(
        container.settingsRepository.settings,
        container.connectionManager.connectionState,
        container.micStreamState,
        container.audioEngine.levelMetrics,
        container.connectionManager.capabilities,
        container.connectionManager.discoveredEndpoints,
        container.tokenStore.pairedReceivers,
        container.diagnostics.telemetry,
        container.diagnostics.logs,
        _isScanning,
        _statusBanner,
      ) { values ->
        @Suppress("UNCHECKED_CAST")
        PhoneMicUiState(
          settings = values[0] as PhoneMicSettings,
          connectionState = values[1] as ConnectionState,
          micStreamState = values[2] as MicStreamState,
          audioLevels = values[3] as AudioLevelMetrics,
          capabilities = values[4] as Map<TransportType, TransportCapability>,
          discoveredEndpoints = values[5] as List<ReceiverEndpoint>,
          pairedReceivers = values[6] as List<PairedReceiver>,
          telemetry = values[7] as StreamTelemetry,
          logs = values[8] as List<DiagnosticLogEntry>,
          isScanning = values[9] as Boolean,
          statusBannerMessage = values[10] as String?,
        )
      }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = PhoneMicUiState(),
      )

  fun toggleStreaming() {
    when (uiState.value.micStreamState) {
      MicStreamState.STARTING,
      MicStreamState.STREAMING,
      MicStreamState.PAUSED_AUDIO_FOCUS -> PhoneMicForegroundService.stop(getApplication())
      MicStreamState.STOPPING -> Unit
      MicStreamState.IDLE,
      MicStreamState.ERROR -> PhoneMicForegroundService.start(getApplication())
    }
  }

  fun toggleMute() {
    viewModelScope.launch { container.toggleMuted() }
  }

  fun startDiscoveryScan() {
    if (_isScanning.value) return
    scanJob?.cancel()
    scanJob =
      viewModelScope.launch {
        _isScanning.value = true
        try {
          container.connectionManager.refreshCapabilities()
          container.connectionManager.startDiscovery()
        } catch (e: Exception) {
          _statusBanner.value = "Could not scan for computers: ${e.message ?: "unknown error"}"
        } finally {
          _isScanning.value = false
        }
      }
  }

  fun connectToEndpoint(endpoint: ReceiverEndpoint) {
    // A newer selection wins; the connection manager invalidates stale handshakes.
    connectJob?.cancel()
    connectJob =
      viewModelScope.launch {
        container.settingsRepository.setSelectedReceiverId(endpoint.id)
        val ok = container.connectionManager.connect(endpoint)
        if (!ok) reportConnectionError()
      }
  }

  fun connectManualWifi(host: String, portText: String, friendlyName: String) {
    val trimmedHost = host.trim()
    if (trimmedHost.isBlank()) {
      _statusBanner.value = "Enter a valid local IP address or hostname."
      return
    }
    val port = portText.trim().toIntOrNull()
    if (port == null || port !in 1..65535) {
      _statusBanner.value = "Enter a port between 1 and 65535."
      return
    }
    connectJob?.cancel()
    connectJob =
      viewModelScope.launch {
        val ok = container.connectionManager.connectManualWifi(trimmedHost, port, friendlyName)
        if (!ok) reportConnectionError()
      }
  }

  fun retryConnection() {
    val target =
      when (val current = uiState.value.connectionState) {
        is ConnectionState.Error -> current.receiver
        is ConnectionState.Reconnecting -> current.receiver
        else -> null
      } ?: uiState.value.pairedReceivers.firstOrNull()?.toEndpoint()
    if (target != null) {
      connectToEndpoint(target)
    } else {
      startDiscoveryScan()
    }
  }

  fun disconnectReceiver() {
    connectJob?.cancel()
    viewModelScope.launch { container.connectionManager.disconnect() }
  }

  private fun reportConnectionError() {
    val state = container.connectionManager.connectionState.value
    if (state is ConnectionState.Error) {
      _statusBanner.value = state.message
    }
  }

  fun confirmPairing() {
    container.connectionManager.confirmPairing()
  }

  fun cancelPairing() {
    container.connectionManager.cancelPairing()
  }

  fun removePairedReceiver(receiverId: String) {
    viewModelScope.launch {
      container.tokenStore.removeReceiver(receiverId)
      if (uiState.value.settings.selectedReceiverId == receiverId) {
        container.settingsRepository.setSelectedReceiverId(null)
      }
      container.diagnostics.info("Security", "Removed trusted receiver $receiverId")
    }
  }

  fun updateInputGain(gainDb: Float) {
    viewModelScope.launch { container.updateAudioConfig { it.copy(inputGainDb = gainDb) } }
  }

  fun updateNoiseSuppression(enabled: Boolean) {
    viewModelScope.launch {
      container.updateAudioConfig { it.copy(noiseSuppressionEnabled = enabled) }
    }
  }

  fun updateEchoCancellation(enabled: Boolean) {
    viewModelScope.launch {
      container.updateAudioConfig { it.copy(echoCancellationEnabled = enabled) }
    }
  }

  fun updateAutomaticGainControl(enabled: Boolean) {
    viewModelScope.launch {
      container.updateAudioConfig { it.copy(automaticGainControlEnabled = enabled) }
    }
  }

  fun applyQualityPreset(preset: AudioQualityPreset) {
    viewModelScope.launch {
      container.updateAudioConfig { config ->
        when (preset) {
          AudioQualityPreset.CLEAR_VOICE ->
            config.copy(
              sampleRate = SampleRate.HZ_48000,
              preferredCodec = AudioCodec.OPUS,
              opusBitrate = OpusBitrate.KBPS_64,
              frameDurationMs = FrameDurationMs.MS_20,
              noiseSuppressionEnabled = true,
              echoCancellationEnabled = false,
              automaticGainControlEnabled = true,
            )
          AudioQualityPreset.STUDIO ->
            config.copy(
              sampleRate = SampleRate.HZ_48000,
              preferredCodec = AudioCodec.OPUS,
              opusBitrate = OpusBitrate.KBPS_96,
              frameDurationMs = FrameDurationMs.MS_20,
              noiseSuppressionEnabled = false,
              echoCancellationEnabled = false,
              automaticGainControlEnabled = false,
            )
          AudioQualityPreset.BATTERY_SAVER ->
            config.copy(
              sampleRate = SampleRate.HZ_24000,
              preferredCodec = AudioCodec.OPUS,
              opusBitrate = OpusBitrate.KBPS_24,
              frameDurationMs = FrameDurationMs.MS_20,
              noiseSuppressionEnabled = true,
              echoCancellationEnabled = false,
              automaticGainControlEnabled = true,
            )
        }
      }
    }
  }

  fun updateAudioSourceMode(mode: AudioSourceMode) {
    reconfigureAndRestartCaptureIfLive { it.copy(sourceMode = mode) }
  }

  fun updateSampleRate(rate: SampleRate) {
    reconfigureAndRestartCaptureIfLive { it.copy(sampleRate = rate) }
  }

  fun updatePreferredCodec(codec: AudioCodec) {
    reconfigureAndRestartCaptureIfLive { it.copy(preferredCodec = codec) }
  }

  fun updateOpusBitrate(bitrate: OpusBitrate) {
    reconfigureAndRestartCaptureIfLive { it.copy(opusBitrate = bitrate) }
  }

  fun updateFrameDuration(duration: FrameDurationMs) {
    reconfigureAndRestartCaptureIfLive { it.copy(frameDurationMs = duration) }
  }

  private fun reconfigureAndRestartCaptureIfLive(
    transform: (com.t273.mic.core.model.AudioConfig) -> com.t273.mic.core.model.AudioConfig
  ) {
    viewModelScope.launch { container.updateAudioConfig(transform) }
  }

  fun setTransportSelectionMode(mode: TransportSelectionMode) {
    viewModelScope.launch {
      container.settingsRepository.updateTransportSettings {
        it.copy(transportSelectionMode = mode)
      }
    }
  }

  fun setManualTransport(transport: TransportType) {
    viewModelScope.launch {
      container.settingsRepository.updateTransportSettings { it.copy(manualTransport = transport) }
    }
  }

  fun moveTransportPriorityUp(transport: TransportType) {
    viewModelScope.launch {
      container.settingsRepository.updateTransportSettings { settings ->
        val list = settings.transportPriority.toMutableList()
        val idx = list.indexOf(transport)
        if (idx > 0) {
          list[idx] = list[idx - 1]
          list[idx - 1] = transport
        }
        settings.copy(transportPriority = list)
      }
    }
  }

  fun setAutoReconnect(enabled: Boolean) {
    viewModelScope.launch {
      container.settingsRepository.updateTransportSettings { it.copy(autoReconnect = enabled) }
    }
  }

  fun setLocalNetworkOnly(enabled: Boolean) {
    viewModelScope.launch {
      container.settingsRepository.updateTransportSettings { it.copy(localNetworkOnly = enabled) }
    }
  }

  fun setPreferUdpAudio(enabled: Boolean) {
    viewModelScope.launch {
      container.settingsRepository.updateTransportSettings {
        it.copy(preferUdpAudioOverWifi = enabled)
      }
    }
  }

  fun setBluetoothEnabled(enabled: Boolean) {
    viewModelScope.launch {
      container.settingsRepository.updateTransportSettings { it.copy(bluetoothEnabled = enabled) }
    }
  }

  fun refreshTransportCapabilities() {
    container.connectionManager.refreshCapabilities()
  }

  fun requestUsbPermission() {
    container.usbTransport.requestAccessoryPermission()
  }

  fun clearDiagnosticLogs() {
    container.diagnostics.clearLogs()
  }

  fun clearPairedReceivers() {
    viewModelScope.launch {
      container.clearPairedReceivers()
      _statusBanner.value = "All paired computers were removed."
    }
  }

  fun setThemeMode(mode: com.t273.mic.settings.AppThemeMode) {
    viewModelScope.launch {
      container.settingsRepository.updateTransportSettings { it.copy(themeMode = mode) }
    }
  }

  fun exportDiagnosticReport(): String = container.diagnostics.exportReport()

  fun dismissBanner() {
    _statusBanner.value = null
  }
}
