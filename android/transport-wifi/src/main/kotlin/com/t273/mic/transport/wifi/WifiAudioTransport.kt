package com.t273.mic.transport.wifi

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import com.t273.mic.core.model.ReceiverEndpoint
import com.t273.mic.core.model.TransportCapability
import com.t273.mic.core.model.TransportSupportStatus
import com.t273.mic.core.model.TransportType
import com.t273.mic.diagnostics.DiagnosticsRecorder
import com.t273.mic.protocol.DiscoveryBeaconMsg
import com.t273.mic.protocol.DiscoveryResponseMsg
import com.t273.mic.protocol.MessageType
import com.t273.mic.protocol.Phm1Json
import com.t273.mic.protocol.PhoneMicProtocol
import com.t273.mic.protocol.ProtocolPacket
import com.t273.mic.transport.AudioTransport
import com.t273.mic.transport.TransportSession
import com.t273.mic.transport.TransportSessionState
import java.util.UUID
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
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

class WifiAudioTransport(
  private val context: Context,
  private val diagnostics: DiagnosticsRecorder,
  private val localNetworkOnlyProvider: () -> Boolean = { true },
  private val preferUdpAudioProvider: () -> Boolean = { true },
) : AudioTransport {

  override val type: TransportType = TransportType.WIFI

  private val nsdManager: NsdManager? =
    context.getSystemService(Context.NSD_SERVICE) as? NsdManager
  private val connectivityManager: ConnectivityManager? =
    context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
  private val wifiManager: WifiManager? =
    context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
  private var multicastLock: WifiManager.MulticastLock? = null

  private val _capability = MutableStateFlow(buildCapability())
  override val capability: StateFlow<TransportCapability> = _capability.asStateFlow()

  private val _discoveredEndpoints = MutableStateFlow<List<ReceiverEndpoint>>(emptyList())
  override val discoveredEndpoints: StateFlow<List<ReceiverEndpoint>> =
    _discoveredEndpoints.asStateFlow()

  private var discoveryListener: NsdManager.DiscoveryListener? = null
  private val discoveryLock = Any()
  private var udpDiscoveryJob: kotlinx.coroutines.Job? = null
  private val discoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  override fun refreshCapability() {
    _capability.value = buildCapability()
  }

  private fun buildCapability(): TransportCapability {
    val wifiAddress = findLocalWifiOrHotspotIpv4()
    val hasWifiTransport = isWifiNetworkActive() || wifiAddress != null
    val status =
      if (hasWifiTransport) TransportSupportStatus.AVAILABLE else TransportSupportStatus.DISCONNECTED
    val summary =
      if (wifiAddress != null) {
        "Local Wi-Fi / hotspot interface active ($wifiAddress)"
      } else if (hasWifiTransport) {
        "Wi-Fi connected and ready for LAN discovery"
      } else {
        "Connect to the same Wi-Fi network as your PC or enable mobile hotspot"
      }
    return TransportCapability(
      type = TransportType.WIFI,
      status = status,
      title = "Wi-Fi Local Network",
      summary = summary,
      limitations =
        listOf(
          "Requires device and PC on the same LAN or phone hotspot (no internet required)",
          "Router AP isolation or guest Wi-Fi can block mDNS (_phonemic._tcp.) discovery; manual IP always works",
        ),
      lowLatencyCapable = true,
      supportsEncryption = true,
      activeEndpointHint = wifiAddress,
    )
  }

  override suspend fun startDiscovery() {
    refreshCapability()
    val manager = nsdManager ?: run {
      diagnostics.warn("Wi-Fi", "NsdManager unavailable on this device")
      return
    }
    synchronized(discoveryLock) {
      if (discoveryListener != null) return
      val listener =
        object : NsdManager.DiscoveryListener {
          override fun onDiscoveryStarted(regType: String) {
            diagnostics.info("Wi-Fi", "mDNS discovery started for $SERVICE_TYPE")
          }

          override fun onServiceFound(service: NsdServiceInfo) {
            if (!service.serviceType.contains("_phonemic")) return
            resolveService(manager, service)
          }

          override fun onServiceLost(service: NsdServiceInfo) {
            _discoveredEndpoints.value =
              _discoveredEndpoints.value.filterNot { it.name == service.serviceName }
          }

          override fun onDiscoveryStopped(serviceType: String) {
            diagnostics.info("Wi-Fi", "mDNS discovery stopped")
          }

          override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            diagnostics.warn("Wi-Fi", "mDNS discovery start failed (code $errorCode)")
            synchronized(discoveryLock) { discoveryListener = null }
          }

          override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            synchronized(discoveryLock) { discoveryListener = null }
          }
        }
      discoveryListener = listener
      acquireMulticastLock()
      startUdpDiscoveryLoop()
      try {
        manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
      } catch (e: Exception) {
        discoveryListener = null
        udpDiscoveryJob?.cancel()
        udpDiscoveryJob = null
        releaseMulticastLock()
        diagnostics.warn("Wi-Fi", "Could not start mDNS discovery", e.message)
      }
    }
  }

  @Suppress("DEPRECATION")
  private fun resolveService(manager: NsdManager, service: NsdServiceInfo) {
    try {
      manager.resolveService(
        service,
        object : NsdManager.ResolveListener {
          override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
            diagnostics.warn(
              "Wi-Fi",
              "Failed to resolve receiver ${serviceInfo.serviceName}",
              "errorCode=$errorCode",
            )
          }

          override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
            val host = serviceInfo.host?.hostAddress ?: return
            val port = serviceInfo.port.takeIf { it > 0 } ?: ReceiverEndpoint.DEFAULT_PORT
            val id = "wifi:${host}:$port"
            val endpoint =
              ReceiverEndpoint(
                id = id,
                name = serviceInfo.serviceName,
                transportType = TransportType.WIFI,
                host = host,
                port = port,
                lastSeenEpochMs = System.currentTimeMillis(),
              )
            _discoveredEndpoints.value =
              (_discoveredEndpoints.value.filterNot { it.id == id } + endpoint)
            diagnostics.info("Wi-Fi", "Discovered receiver ${endpoint.name} at $host:$port")
          }
        },
      )
    } catch (e: Exception) {
      diagnostics.warn("Wi-Fi", "Resolve error", e.message)
    }
  }

  override suspend fun stopDiscovery() {
    val manager = nsdManager
    val listener =
      synchronized(discoveryLock) {
        udpDiscoveryJob?.cancel()
        udpDiscoveryJob = null
        val current = discoveryListener
        discoveryListener = null
        releaseMulticastLock()
        current
      } ?: return
    try {
      manager?.stopServiceDiscovery(listener)
    } catch (_: Exception) {}
  }

  private fun startUdpDiscoveryLoop() {
    udpDiscoveryJob?.cancel()
    udpDiscoveryJob =
      discoveryScope.launch {
        var sock: DatagramSocket? = null
        try {
          sock = DatagramSocket().apply {
            broadcast = true
            soTimeout = 1_000
          }
          val beacon =
            DiscoveryBeaconMsg(
              deviceId = UUID.randomUUID().toString(),
              deviceName = android.os.Build.MODEL ?: "Android",
              identityPubkeyHex = "",
            )
          val payload = Phm1Json.encodeEnvelope("discovery_beacon", beacon)
          val frame =
            ProtocolPacket(
                type = MessageType.DISCOVERY_BEACON,
                flags = PhoneMicProtocol.FLAG_CONTROL,
                sequence = 1L,
                payload = payload,
              )
              .encodeFrame()
          val bcastTargets = collectBroadcastAddresses()
          val recvBuf = ByteArray(8192)
          var lastBeaconMs = 0L
          while (kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive == true) {
            val now = System.currentTimeMillis()
            if (now - lastBeaconMs >= 1_500L) {
              lastBeaconMs = now
              for (target in bcastTargets) {
                runCatching {
                  sock.send(
                    DatagramPacket(frame, frame.size, target, PhoneMicProtocol.DISCOVERY_PORT)
                  )
                }
              }
            }
            val dp = DatagramPacket(recvBuf, recvBuf.size)
            try {
              sock.receive(dp)
              val pkt = ProtocolPacket.decodeFrame(dp.data.copyOfRange(0, dp.length))
              if (pkt.type == MessageType.DISCOVERY_RESPONSE) {
                val env = Phm1Json.decodeEnvelope(pkt.payload)
                if (env.type == "discovery_response") {
                  val resp = Phm1Json.decodeBody<DiscoveryResponseMsg>(env)
                  val host = dp.address?.hostAddress ?: continue
                  val port = resp.listenPort.takeIf { it > 0 } ?: PhoneMicProtocol.DEFAULT_PORT
                  val endpoint =
                    ReceiverEndpoint(
                      id = resp.receiverId,
                      name = resp.receiverName,
                      transportType = TransportType.WIFI,
                      host = host,
                      port = port,
                      lastSeenEpochMs = System.currentTimeMillis(),
                    )
                  _discoveredEndpoints.value =
                    (_discoveredEndpoints.value.filterNot { it.id == endpoint.id } + endpoint)
                  diagnostics.info(
                    "Wi-Fi",
                    "PHM1 UDP discovered ${resp.receiverName} at $host:$port",
                  )
                }
              }
            } catch (_: java.net.SocketTimeoutException) {
              // continue loop
            } catch (_: Exception) {
              // ignore malformed packets
            }
          }
        } catch (e: Exception) {
          diagnostics.warn("Wi-Fi", "UDP discovery loop ended", e.message)
        } finally {
          runCatching { sock?.close() }
        }
      }
  }

  private fun collectBroadcastAddresses(): List<InetAddress> {
    val out = mutableListOf<InetAddress>()
    runCatching {
      val interfaces = NetworkInterface.getNetworkInterfaces()
      while (interfaces != null && interfaces.hasMoreElements()) {
        val iface = interfaces.nextElement()
        if (!iface.isUp || iface.isLoopback) continue
        for (ia in iface.interfaceAddresses) {
          ia.broadcast?.let { out.add(it) }
        }
      }
    }
    runCatching { out.add(InetAddress.getByName("255.255.255.255")) }
    return out.distinct()
  }

  private fun acquireMulticastLock() {
    runCatching {
      val lock =
        multicastLock
          ?: wifiManager?.createMulticastLock("PhoneMic::MdnsDiscovery")?.apply {
            setReferenceCounted(false)
          }
      multicastLock = lock
      if (lock?.isHeld == false) {
        lock.acquire()
      }
    }
  }

  private fun releaseMulticastLock() {
    runCatching {
      if (multicastLock?.isHeld == true) {
        multicastLock?.release()
      }
    }
  }

  override suspend fun connect(endpoint: ReceiverEndpoint): TransportSession =
    withContext(Dispatchers.IO) {
      val host = endpoint.host?.trim().orEmpty()
      require(host.isNotEmpty()) { "Receiver IP/hostname is required for Wi-Fi connection" }
      val address = InetAddress.getByName(host)
      if (localNetworkOnlyProvider() && !isLocalNetworkAddress(address)) {
        throw SecurityException(
          "Blocked non-local IP $host because local-network-only mode is enabled"
        )
      }

      val socket = Socket()
      socket.tcpNoDelay = true
      socket.keepAlive = true
      socket.connect(InetSocketAddress(address, endpoint.port), CONNECT_TIMEOUT_MS)

      val udpSocket =
        if (preferUdpAudioProvider()) {
          DatagramSocket().apply { trafficClass = 0xB8 } // EF DSCP hint for low-latency audio
        } else {
          null
        }

      diagnostics.info(
        "Wi-Fi",
        "Connected TCP socket to $host:${endpoint.port}" +
          if (udpSocket != null) " (UDP audio ready)" else "",
      )

      WifiTransportSession(
        endpoint = endpoint,
        socket = socket,
        udpSocket = udpSocket,
        remoteAddress = address,
        diagnostics = diagnostics,
      )
    }

  private fun isWifiNetworkActive(): Boolean {
    val cm = connectivityManager ?: return false
    val active = cm.activeNetwork ?: return false
    val caps = cm.getNetworkCapabilities(active) ?: return false
    return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
  }

  private fun findLocalWifiOrHotspotIpv4(): String? {
    return try {
      val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
      for (iface in interfaces) {
        if (!iface.isUp || iface.isLoopback) continue
        val name = iface.name.lowercase()
        if (
          name.startsWith("wlan") ||
            name.startsWith("ap") ||
            name.startsWith("swlan") ||
            name.startsWith("wifi")
        ) {
          for (addr in iface.inetAddresses) {
            if (addr is Inet4Address && !addr.isLoopbackAddress) {
              return addr.hostAddress
            }
          }
        }
      }
      null
    } catch (_: Exception) {
      null
    }
  }

  companion object {
    const val SERVICE_TYPE = "_phonemic._tcp."
    const val CONNECT_TIMEOUT_MS = 4_000

    fun isLocalNetworkAddress(address: InetAddress): Boolean {
      if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress) {
        return true
      }
      val bytes = address.address
      if (bytes.size == 4) {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        // Carrier-grade / local tunnel / hotspot ranges (100.64.0.0/10)
        if (b0 == 100 && b1 in 64..127) return true
      }
      return false
    }
  }
}

private class WifiTransportSession(
  override val endpoint: ReceiverEndpoint,
  private val socket: Socket,
  private var udpSocket: DatagramSocket?,
  private val remoteAddress: InetAddress,
  private val diagnostics: DiagnosticsRecorder,
) : TransportSession {

  override val transportType: TransportType = TransportType.WIFI
  private val openFlag = AtomicBoolean(true)
  private val closeRequested = AtomicBoolean(false)
  private val resourcesReleased = AtomicBoolean(false)
  override val isOpen: Boolean
    get() = openFlag.get() && !socket.isClosed && !socket.isInputShutdown

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val writeMutex = Mutex()
  private val input = BufferedInputStream(socket.getInputStream(), 16_384)
  private val output = BufferedOutputStream(socket.getOutputStream(), 16_384)

  @Volatile private var udpAudioPort: Int = 0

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
          val packet = ProtocolPacket.readFromStream(input)
          _incomingPackets.emit(packet)
        }
      } catch (e: Exception) {
        if (!closeRequested.get()) {
          val reason = e.message ?: e::class.simpleName ?: "Wi-Fi socket read failed"
          diagnostics.warn("Wi-Fi", "Socket read loop terminated", reason)
          publishClosed(reason, expected = false)
        }
      } finally {
        // A reader-loop failure must always release the socket resources, even when close()
        // is never called by the owner.
        if (!closeRequested.get()) {
          releaseResources()
        }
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
      runCatching { udpSocket?.close() }
      udpSocket = null
    }
  }

  override suspend fun sendControlPacket(packet: ProtocolPacket) {
    writeMutex.withLock {
      withContext(Dispatchers.IO) {
        ProtocolPacket.writeToStream(output, packet)
      }
    }
  }

  override suspend fun sendAudioPacket(packet: ProtocolPacket) {
    val activeUdpPort = udpAudioPort
    val udp = udpSocket
    if (udp != null && activeUdpPort > 0 && !udp.isClosed) {
      withContext(Dispatchers.IO) {
        val bytes = packet.encodeFrame()
        udp.send(DatagramPacket(bytes, bytes.size, remoteAddress, activeUdpPort))
      }
    } else {
      sendControlPacket(packet)
    }
  }

  override suspend fun close() {
    closeRequested.set(true)
    publishClosed("Session closed by the app", expected = true)
    releaseResources()
  }
}
