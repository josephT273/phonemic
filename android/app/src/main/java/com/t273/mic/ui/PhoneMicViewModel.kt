package com.t273.mic.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.PhoneMicApplication
import com.t273.mic.core.model.AudioCodec
import com.t273.mic.core.model.AudioLevelMetrics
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
    val isLive = uiState.value.micStreamState != MicStreamState.IDLE
    if (isLive) {
      PhoneMicForegroundService.stop(getApplication())
      viewModelScope.launch { container.stopMicrophoneCapture() }
    } else {
      PhoneMicForegroundService.start(getApplication())
    }
  }

  fun toggleMute() {
    viewModelScope.launch {
      val currentMuted = uiState.value.settings.audioConfig.muted
      container.setMuted(!currentMuted)
    }
  }

  fun startDiscoveryScan() {
    viewModelScope.launch {
      _isScanning.value = true
      container.connectionManager.refreshCapabilities()
      container.connectionManager.startDiscovery()
      _isScanning.value = false
    }
  }

  fun connectToEndpoint(endpoint: ReceiverEndpoint) {
    viewModelScope.launch {
      container.settingsRepository.setSelectedReceiverId(endpoint.id)
      container.connectionManager.connect(endpoint)
    }
  }

  fun connectManualWifi(host: String, portText: String, friendlyName: String) {
    val port = portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: ReceiverEndpoint.DEFAULT_PORT
    if (host.isBlank()) {
      _statusBanner.value = "Enter a valid local IP address or hostname."
      return
    }
    viewModelScope.launch {
      val ok = container.connectionManager.connectManualWifi(host, port, friendlyName)
      if (!ok && container.connectionManager.connectionState.value is ConnectionState.Error) {
        _statusBanner.value =
          (container.connectionManager.connectionState.value as ConnectionState.Error).message
      }
    }
  }

  fun disconnectReceiver() {
    viewModelScope.launch { container.connectionManager.disconnect() }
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
    viewModelScope.launch {
      container.settingsRepository.updateAudioConfig { it.copy(inputGainDb = gainDb) }
      container.audioEngine.updateConfig(container.settingsRepository.settings.value.audioConfig)
    }
  }

  fun updateNoiseSuppression(enabled: Boolean) {
    viewModelScope.launch {
      container.settingsRepository.updateAudioConfig {
        it.copy(noiseSuppressionEnabled = enabled)
      }
      container.audioEngine.updateConfig(container.settingsRepository.settings.value.audioConfig)
    }
  }

  fun updateEchoCancellation(enabled: Boolean) {
    viewModelScope.launch {
      container.settingsRepository.updateAudioConfig {
        it.copy(echoCancellationEnabled = enabled)
      }
      container.audioEngine.updateConfig(container.settingsRepository.settings.value.audioConfig)
    }
  }

  fun updateAutomaticGainControl(enabled: Boolean) {
    viewModelScope.launch {
      container.settingsRepository.updateAudioConfig {
        it.copy(automaticGainControlEnabled = enabled)
      }
      container.audioEngine.updateConfig(container.settingsRepository.settings.value.audioConfig)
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
    viewModelScope.launch {
      container.settingsRepository.updateAudioConfig(transform)
      val newConfig = container.settingsRepository.settings.value.audioConfig
      container.connectionManager.notifyAudioReconfigured(newConfig)
      if (uiState.value.micStreamState == MicStreamState.STREAMING) {
        container.audioEngine.start(newConfig)
      }
    }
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

  fun exportDiagnosticReport(): String = container.diagnostics.exportReport()

  fun dismissBanner() {
    _statusBanner.value = null
  }
}
