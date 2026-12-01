package com.t273.mic.core.model

enum class TransportType(val displayName: String, val shortLabel: String) {
  USB("USB Data", "USB"),
  WIFI("Wi-Fi Local", "Wi-Fi"),
  BLUETOOTH("Bluetooth SPP", "Bluetooth"),
}

enum class TransportSelectionMode {
  AUTO,
  MANUAL,
}

enum class TransportSupportStatus(val label: String) {
  AVAILABLE("Available"),
  PERMISSION_REQUIRED("Permission Required"),
  HARDWARE_UNAVAILABLE("Hardware Unavailable"),
  UNSUPPORTED_CONFIGURATION("Configuration Limited"),
  DISCONNECTED("Not Connected"),
}

data class TransportCapability(
  val type: TransportType,
  val status: TransportSupportStatus,
  val title: String,
  val summary: String,
  val limitations: List<String> = emptyList(),
  val lowLatencyCapable: Boolean = false,
  val supportsEncryption: Boolean = true,
  val activeEndpointHint: String? = null,
)

data class ReceiverEndpoint(
  val id: String,
  val name: String,
  val transportType: TransportType,
  val host: String? = null,
  val port: Int = DEFAULT_PORT,
  val bluetoothAddress: String? = null,
  val usbAccessoryModel: String? = null,
  val protocolVersion: Int = 1,
  val isTrusted: Boolean = false,
  val lastSeenEpochMs: Long = 0L,
) {
  val addressLabel: String
    get() =
      when (transportType) {
        TransportType.WIFI -> if (!host.isNullOrBlank()) "$host:$port" else "Local Wi-Fi"
        TransportType.USB -> usbAccessoryModel ?: host?.let { "$it:$port" } ?: "USB Link"
        TransportType.BLUETOOTH -> bluetoothAddress ?: "Bluetooth SPP"
      }

  companion object {
    const val DEFAULT_PORT = 47273
  }
}

data class PairedReceiver(
  val id: String,
  val name: String,
  val preferredTransport: TransportType,
  val host: String? = null,
  val port: Int = ReceiverEndpoint.DEFAULT_PORT,
  val bluetoothAddress: String? = null,
  val pairedAtEpochMs: Long,
  val lastConnectedEpochMs: Long = pairedAtEpochMs,
  val keyFingerprint: String,
) {
  fun toEndpoint(): ReceiverEndpoint =
    ReceiverEndpoint(
      id = id,
      name = name,
      transportType = preferredTransport,
      host = host,
      port = port,
      bluetoothAddress = bluetoothAddress,
      isTrusted = true,
      lastSeenEpochMs = lastConnectedEpochMs,
    )
}

sealed interface ConnectionState {
  data object Disconnected : ConnectionState

  data class Discovering(val activeTransports: Set<TransportType>) : ConnectionState

  data class Connecting(
    val receiver: ReceiverEndpoint,
    val transport: TransportType,
  ) : ConnectionState

  data class Handshaking(
    val receiver: ReceiverEndpoint,
    val transport: TransportType,
  ) : ConnectionState

  data class PairingRequired(
    val receiver: ReceiverEndpoint,
    val transport: TransportType,
    val verificationCode: String,
    val challengeHex: String,
  ) : ConnectionState

  data class Connected(
    val receiver: ReceiverEndpoint,
    val transport: TransportType,
    val encrypted: Boolean,
    val negotiatedCodec: AudioCodec,
    val sampleRateHz: Int,
    val connectedSinceEpochMs: Long,
  ) : ConnectionState

  data class Reconnecting(
    val receiver: ReceiverEndpoint,
    val transport: TransportType,
    val attempt: Int,
    val nextRetryDelayMs: Long,
    val reason: String,
  ) : ConnectionState

  data class Error(
    val message: String,
    val recoverable: Boolean = true,
    val receiver: ReceiverEndpoint? = null,
  ) : ConnectionState
}

enum class MicStreamState(val label: String) {
  IDLE("Standby"),
  STARTING("Starting Mic"),
  STREAMING("Live"),
  PAUSED_AUDIO_FOCUS("Paused (Audio Focus)"),
  STOPPING("Stopping"),
  ERROR("Error"),
}
