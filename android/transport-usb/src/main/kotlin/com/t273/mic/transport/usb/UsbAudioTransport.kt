package com.t273.mic.transport.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.ParcelFileDescriptor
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
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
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
 * USB transport supporting non-ADB desktop data channels:
 * 1. Android Open Accessory (AOA) bulk channel when desktop `phonemic` puts device in accessory mode.
 * 2. USB Tethering / RNDIS / CDC-NCM local link (rndis0 / usb0 / ncm0) over TCP_NODELAY without ADB.
 */
class UsbAudioTransport(
  private val context: Context,
  private val diagnostics: DiagnosticsRecorder,
) : AudioTransport {

  override val type: TransportType = TransportType.USB

  private val usbManager: UsbManager? =
    context.getSystemService(Context.USB_SERVICE) as? UsbManager

  private val _capability = MutableStateFlow(evaluateCapability())
  override val capability: StateFlow<TransportCapability> = _capability.asStateFlow()

  private val _discoveredEndpoints = MutableStateFlow<List<ReceiverEndpoint>>(emptyList())
  override val discoveredEndpoints: StateFlow<List<ReceiverEndpoint>> =
    _discoveredEndpoints.asStateFlow()

  private var receiverRegistered = false
  private val usbReceiver =
    object : BroadcastReceiver() {
      override fun onReceive(ctx: Context?, intent: Intent?) {
        when (intent?.action) {
          UsbManager.ACTION_USB_ACCESSORY_ATTACHED,
          UsbManager.ACTION_USB_ACCESSORY_DETACHED,
          ACTION_USB_PERMISSION -> {
            refreshCapability()
            scanEndpoints()
          }
        }
      }
    }

  override fun refreshCapability() {
    _capability.value = evaluateCapability()
  }

  private fun evaluateCapability(): TransportCapability {
    val accessory = findPhoneMicAccessory()
    val usbNetInfo = findUsbNetworkInterface()

    val status =
      when {
        accessory != null && usbManager?.hasPermission(accessory) == true ->
          TransportSupportStatus.AVAILABLE
        accessory != null -> TransportSupportStatus.PERMISSION_REQUIRED
        usbNetInfo != null -> TransportSupportStatus.AVAILABLE
        else -> TransportSupportStatus.DISCONNECTED
      }

    val summary =
      when {
        accessory != null && usbManager?.hasPermission(accessory) == true ->
          "USB Open Accessory ready (${accessory.model})"
        accessory != null ->
          "USB Open Accessory attached (${accessory.model}) — grant USB permission"
        usbNetInfo != null ->
          "USB RNDIS/NCM link active (${usbNetInfo.interfaceName}: ${usbNetInfo.localIp})"
        else ->
          "Connect USB cable with USB Tethering (RNDIS/NCM) or desktop AOA mode (no ADB needed)"
      }

    return TransportCapability(
      type = TransportType.USB,
      status = status,
      title = "USB Data Link (AOA / RNDIS)",
      summary = summary,
      limitations =
        listOf(
          "Charge-only USB cables cannot carry audio data",
          "Supports USB Tethering (RNDIS/CDC-NCM) or Android Open Accessory (AOA) without ADB",
        ),
      lowLatencyCapable = true,
      supportsEncryption = true,
      activeEndpointHint = usbNetInfo?.peerCandidateIp ?: accessory?.model,
    )
  }

  override suspend fun startDiscovery() {
    registerReceiverIfNeeded()
    refreshCapability()
    withContext(Dispatchers.IO) {
      scanEndpoints()
    }
  }

  override suspend fun stopDiscovery() {
    if (receiverRegistered) {
      runCatching { context.unregisterReceiver(usbReceiver) }
      receiverRegistered = false
    }
  }

  fun requestAccessoryPermission(): Boolean {
    val manager = usbManager ?: return false
    val accessory = findPhoneMicAccessory() ?: return false
    if (manager.hasPermission(accessory)) return true
    val flags =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
      } else {
        PendingIntent.FLAG_UPDATE_CURRENT
      }
    val permIntent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
    val pi = PendingIntent.getBroadcast(context, 0, permIntent, flags)
    manager.requestPermission(accessory, pi)
    return false
  }

  private fun scanEndpoints() {
    val found = mutableListOf<ReceiverEndpoint>()
    findPhoneMicAccessory()?.let { acc ->
      found.add(
        ReceiverEndpoint(
          id = "usb:aoa:${acc.manufacturer}:${acc.model}",
          name = "${acc.model} (USB AOA)",
          transportType = TransportType.USB,
          usbAccessoryModel = acc.model,
          lastSeenEpochMs = System.currentTimeMillis(),
        )
      )
    }
    findUsbNetworkInterface()?.let { net ->
      found.add(
        ReceiverEndpoint(
          id = "usb:net:${net.interfaceName}:${net.peerCandidateIp}",
          name = "USB Host (${net.interfaceName})",
          transportType = TransportType.USB,
          host = net.peerCandidateIp,
          port = com.t273.mic.protocol.PhoneMicProtocol.DEFAULT_PORT,
          lastSeenEpochMs = System.currentTimeMillis(),
        )
      )
    }
    if (isLoopbackReceiverReachable(com.t273.mic.protocol.PhoneMicProtocol.DEFAULT_PORT)) {
      found.add(
        ReceiverEndpoint(
          id = "usb:adb:127.0.0.1:${com.t273.mic.protocol.PhoneMicProtocol.DEFAULT_PORT}",
          name = "USB Host (ADB Tunnel)",
          transportType = TransportType.USB,
          host = "127.0.0.1",
          port = com.t273.mic.protocol.PhoneMicProtocol.DEFAULT_PORT,
          lastSeenEpochMs = System.currentTimeMillis(),
        )
      )
    }
    _discoveredEndpoints.value = found
  }

  private fun isLoopbackReceiverReachable(port: Int): Boolean {
    return try {
      Socket().use { sock ->
        sock.connect(InetSocketAddress("127.0.0.1", port), 250)
        true
      }
    } catch (_: Exception) {
      false
    }
  }

  override suspend fun connect(endpoint: ReceiverEndpoint): TransportSession =
    withContext(Dispatchers.IO) {
      val accessory = findPhoneMicAccessory()
      if (accessory != null && endpoint.usbAccessoryModel != null) {
        val manager =
          usbManager ?: throw IllegalStateException("UsbManager unavailable on this device")
        if (!manager.hasPermission(accessory)) {
          requestAccessoryPermission()
          throw SecurityException("USB accessory permission required — confirm prompt and retry")
        }
        val pfd =
          manager.openAccessory(accessory)
            ?: throw IllegalStateException("Failed to open USB accessory file descriptor")
        diagnostics.info("USB", "Opened AOA accessory channel for ${accessory.model}")
        return@withContext UsbAccessorySession(endpoint, pfd, diagnostics)
      }

      val usbNet = findUsbNetworkInterface()
      val targetHost =
        endpoint.host?.takeIf { it.isNotBlank() }
          ?: usbNet?.peerCandidateIp
          ?: throw IllegalStateException(
            "No USB AOA accessory or USB RNDIS/NCM network link is active"
          )

      val socket = Socket()
      socket.tcpNoDelay = true
      socket.connect(InetSocketAddress(targetHost, endpoint.port), 3_000)
      diagnostics.info("USB", "Connected USB RNDIS/NCM socket to $targetHost:${endpoint.port}")
      UsbSocketSession(endpoint.copy(host = targetHost), socket, diagnostics)
    }

  private fun findPhoneMicAccessory(): UsbAccessory? {
    val list = usbManager?.accessoryList ?: return null
    return list.firstOrNull {
      it.model.contains("PhoneMic", ignoreCase = true) ||
        it.manufacturer.contains("PhoneMic", ignoreCase = true)
    } ?: list.firstOrNull()
  }

  private data class UsbNetInfo(
    val interfaceName: String,
    val localIp: String,
    val peerCandidateIp: String,
  )

  private fun findUsbNetworkInterface(): UsbNetInfo? {
    return try {
      val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
      for (iface in interfaces) {
        if (!iface.isUp || iface.isLoopback) continue
        val name = iface.name.lowercase()
        if (
          name.startsWith("rndis") ||
            name.startsWith("usb") ||
            name.startsWith("ncm")
        ) {
          for (addr in iface.inetAddresses) {
            if (addr is Inet4Address && !addr.isLoopbackAddress) {
              val ip = addr.hostAddress ?: continue
              val prefix = ip.substringBeforeLast('.')
              val peerGuess =
                if (ip.endsWith(".1")) "$prefix.2" else "$prefix.1"
              return UsbNetInfo(iface.name, ip, peerGuess)
            }
          }
        }
      }
      null
    } catch (_: Exception) {
      null
    }
  }

  private fun registerReceiverIfNeeded() {
    if (receiverRegistered) return
    val filter =
      IntentFilter().apply {
        addAction(UsbManager.ACTION_USB_ACCESSORY_ATTACHED)
        addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
        addAction(ACTION_USB_PERMISSION)
      }
    ContextCompat.registerReceiver(
      context,
      usbReceiver,
      filter,
      ContextCompat.RECEIVER_NOT_EXPORTED,
    )
    receiverRegistered = true
  }

  companion object {
    const val ACTION_USB_PERMISSION = "com.t273.mic.USB_ACCESSORY_PERMISSION"
  }
}

private class UsbAccessorySession(
  override val endpoint: ReceiverEndpoint,
  private val pfd: ParcelFileDescriptor,
  private val diagnostics: DiagnosticsRecorder,
) : TransportSession {
  override val transportType: TransportType = TransportType.USB
  private val openFlag = AtomicBoolean(true)
  private val closeRequested = AtomicBoolean(false)
  private val resourcesReleased = AtomicBoolean(false)
  override val isOpen: Boolean
    get() = openFlag.get()

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val writeMutex = Mutex()
  private val input = BufferedInputStream(FileInputStream(pfd.fileDescriptor), 16_384)
  private val output = BufferedOutputStream(FileOutputStream(pfd.fileDescriptor), 16_384)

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
        while (openFlag.get()) {
          _incomingPackets.emit(ProtocolPacket.readFromStream(input))
        }
      } catch (e: Exception) {
        if (!closeRequested.get()) {
          val reason = e.message ?: e::class.simpleName ?: "USB accessory read failed"
          diagnostics.warn("USB", "AOA read loop ended", reason)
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
      runCatching { pfd.close() }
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

private class UsbSocketSession(
  override val endpoint: ReceiverEndpoint,
  private val socket: Socket,
  private val diagnostics: DiagnosticsRecorder,
) : TransportSession {
  override val transportType: TransportType = TransportType.USB
  private val openFlag = AtomicBoolean(true)
  private val closeRequested = AtomicBoolean(false)
  private val resourcesReleased = AtomicBoolean(false)
  override val isOpen: Boolean
    get() = openFlag.get() && !socket.isClosed

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val writeMutex = Mutex()
  private val input = BufferedInputStream(socket.getInputStream(), 16_384)
  private val output = BufferedOutputStream(socket.getOutputStream(), 16_384)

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
        while (openFlag.get() && !socket.isClosed) {
          _incomingPackets.emit(ProtocolPacket.readFromStream(input))
        }
      } catch (e: Exception) {
        if (!closeRequested.get()) {
          val reason = e.message ?: e::class.simpleName ?: "USB socket read failed"
          diagnostics.warn("USB", "USB socket read loop ended", reason)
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
