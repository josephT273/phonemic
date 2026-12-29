package com.t273.mic.transport.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.t273.mic.core.model.ReceiverEndpoint
import com.t273.mic.core.model.TransportCapability
import com.t273.mic.core.model.TransportSupportStatus
import com.t273.mic.core.model.TransportType
import com.t273.mic.diagnostics.DiagnosticsRecorder
import com.t273.mic.protocol.ProtocolPacket
import com.t273.mic.transport.AudioTransport
import com.t273.mic.transport.TransportSession
import com.t273.mic.transport.TransportSessionState
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Bluetooth Classic RFCOMM / SPP transport for PhoneMic.
 *
 * Important platform constraint:
 * Standard Android Bluetooth profiles (A2DP sink / HFP AG) do NOT expose an Android phone's
 * microphone as a native OS PC microphone. This transport streams encrypted PMIC Opus packets
 * over RFCOMM SPP directly to the `phonemic` desktop receiver when the desktop registers the
 * PhoneMic SPP service UUID.
 */
class BluetoothAudioTransport(
  private val context: Context,
  private val diagnostics: DiagnosticsRecorder,
) : AudioTransport {

  override val type: TransportType = TransportType.BLUETOOTH

  private val bluetoothManager: BluetoothManager? =
    context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
  private val adapter: BluetoothAdapter?
    get() = bluetoothManager?.adapter

  private val _capability = MutableStateFlow(evaluateCapability())
  override val capability: StateFlow<TransportCapability> = _capability.asStateFlow()

  private val _discoveredEndpoints = MutableStateFlow<List<ReceiverEndpoint>>(emptyList())
  override val discoveredEndpoints: StateFlow<List<ReceiverEndpoint>> =
    _discoveredEndpoints.asStateFlow()

  override fun refreshCapability() {
    _capability.value = evaluateCapability()
  }

  private fun hasBluetoothConnectPermission(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
        PackageManager.PERMISSION_GRANTED
    } else {
      ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH) ==
        PackageManager.PERMISSION_GRANTED
    }
  }

  private fun evaluateCapability(): TransportCapability {
    val btAdapter = adapter
    val status =
      when {
        btAdapter == null -> TransportSupportStatus.HARDWARE_UNAVAILABLE
        !hasBluetoothConnectPermission() -> TransportSupportStatus.PERMISSION_REQUIRED
        !btAdapter.isEnabled -> TransportSupportStatus.DISCONNECTED
        else -> TransportSupportStatus.UNSUPPORTED_CONFIGURATION
      }
    val summary =
      when (status) {
        TransportSupportStatus.HARDWARE_UNAVAILABLE -> "Bluetooth hardware not present"
        TransportSupportStatus.PERMISSION_REQUIRED ->
          "Bluetooth permission needed to inspect bonded devices"
        TransportSupportStatus.DISCONNECTED -> "Bluetooth is turned off"
        TransportSupportStatus.AVAILABLE,
        TransportSupportStatus.UNSUPPORTED_CONFIGURATION ->
          "Desktop RFCOMM SPP listener not yet implemented; use USB or Wi-Fi"
      }
    return TransportCapability(
      type = TransportType.BLUETOOTH,
      status = status,
      title = "Bluetooth SPP (Experimental)",
      summary = summary,
      limitations =
        listOf(
          "Ordinary Android Bluetooth (HFP/A2DP) does NOT make the phone a native PC mic",
          "Requires the `phonemic` desktop receiver listening on RFCOMM SPP UUID",
          "Higher jitter (15–45 ms) and lower bandwidth than USB or Wi-Fi; best at 24–48 kbps Opus",
        ),
      lowLatencyCapable = false,
      supportsEncryption = true,
    )
  }

  @SuppressLint("MissingPermission")
  override suspend fun startDiscovery() {
    refreshCapability()
    val btAdapter = adapter ?: return
    if (!hasBluetoothConnectPermission() || !btAdapter.isEnabled) {
      _discoveredEndpoints.value = emptyList()
      return
    }
    val bonded =
      btAdapter.bondedDevices.orEmpty().map { device ->
        ReceiverEndpoint(
          id = "bt:${device.address}",
          name = device.name ?: device.address,
          transportType = TransportType.BLUETOOTH,
          bluetoothAddress = device.address,
          lastSeenEpochMs = System.currentTimeMillis(),
        )
      }
    _discoveredEndpoints.value = bonded
    diagnostics.info("Bluetooth", "Loaded ${bonded.size} bonded Bluetooth devices")
  }

  override suspend fun stopDiscovery() {
    // Bonded device query does not require continuous radio scan.
  }

  @SuppressLint("MissingPermission")
  override suspend fun connect(endpoint: ReceiverEndpoint): TransportSession =
    withContext(Dispatchers.IO) {
      val btAdapter =
        adapter ?: throw IllegalStateException("Bluetooth adapter is unavailable")
      if (!hasBluetoothConnectPermission()) {
        throw SecurityException("BLUETOOTH_CONNECT permission is required")
      }
      if (!btAdapter.isEnabled) {
        throw IllegalStateException("Bluetooth is turned off")
      }
      val address =
        endpoint.bluetoothAddress
          ?: throw IllegalArgumentException("Missing Bluetooth MAC address")
      val device = btAdapter.getRemoteDevice(address)

      val socket =
        runCatching {
          device.createRfcommSocketToServiceRecord(PHONEMIC_SPP_UUID).apply { connect() }
        }.getOrElse { firstErr ->
          diagnostics.warn(
            "Bluetooth",
            "Custom PhoneMic UUID failed, retrying standard SPP UUID",
            firstErr.message,
          )
          device.createRfcommSocketToServiceRecord(STANDARD_SPP_UUID).apply { connect() }
        }

      diagnostics.info("Bluetooth", "RFCOMM SPP connected to ${device.name ?: address}")
      BluetoothRfcommSession(endpoint, socket, diagnostics)
    }

  companion object {
    val PHONEMIC_SPP_UUID: UUID = UUID.fromString("70686f6e-656d-6963-0001-100080000080")
    val STANDARD_SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
  }
}

private class BluetoothRfcommSession(
  override val endpoint: ReceiverEndpoint,
  private val socket: BluetoothSocket,
  private val diagnostics: DiagnosticsRecorder,
) : TransportSession {
  override val transportType: TransportType = TransportType.BLUETOOTH
  private val openFlag = AtomicBoolean(true)
  private val closeRequested = AtomicBoolean(false)
  private val resourcesReleased = AtomicBoolean(false)
  override val isOpen: Boolean
    get() = openFlag.get() && socket.isConnected

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val writeMutex = Mutex()
  private val input = BufferedInputStream(socket.inputStream, 8_192)
  private val output = BufferedOutputStream(socket.outputStream, 8_192)

  private val _sessionState = MutableStateFlow<TransportSessionState>(TransportSessionState.Connected)
  override val sessionState: StateFlow<TransportSessionState> = _sessionState.asStateFlow()

  private val _incomingPackets =
    MutableSharedFlow<ProtocolPacket>(
      replay = 0,
      extraBufferCapacity = 64,
      onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
  override val incomingPackets: Flow<ProtocolPacket> = _incomingPackets.asSharedFlow()

  init {
    scope.launch {
      try {
        while (openFlag.get() && socket.isConnected) {
          _incomingPackets.emit(ProtocolPacket.readFromStream(input))
        }
      } catch (e: Exception) {
        if (!closeRequested.get()) {
          val reason = e.message ?: e::class.simpleName ?: "Bluetooth RFCOMM read failed"
          diagnostics.warn("Bluetooth", "RFCOMM read loop ended", reason)
          publishClosed(reason, expected = false)
        }
      } finally {
        if (!closeRequested.get()) releaseResources()
      }
    }
  }

  private fun publishClosed(reason: String?, expected: Boolean) {
    openFlag.set(false)
    val previous = _sessionState.value
    if (previous is TransportSessionState.Closed && previous.expected) return
    _sessionState.value = TransportSessionState.Closed(reason, expected)
  }

  private suspend fun releaseResources() {
    if (!resourcesReleased.compareAndSet(false, true)) return
    withContext(Dispatchers.IO) {
      runCatching { input.close() }
      runCatching { output.close() }
      runCatching { socket.close() }
    }
  }

  override suspend fun sendControlPacket(packet: ProtocolPacket) {
    writeMutex.withLock {
      withContext(Dispatchers.IO) {
        ProtocolPacket.writeToStream(output, packet)
      }
    }
  }

  override suspend fun sendAudioPacket(packet: ProtocolPacket) = sendControlPacket(packet)

  override suspend fun close() {
    closeRequested.set(true)
    publishClosed("Session closed by the app", expected = true)
    releaseResources()
  }
}
