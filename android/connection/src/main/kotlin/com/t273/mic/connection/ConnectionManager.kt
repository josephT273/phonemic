package com.t273.mic.connection

import com.t273.mic.audio.AudioCaptureEngine
import com.t273.mic.core.model.AudioCodec
import com.t273.mic.core.model.AudioConfig
import com.t273.mic.core.model.ConnectionState
import com.t273.mic.core.model.PairedReceiver
import com.t273.mic.core.model.ReceiverEndpoint
import com.t273.mic.core.model.TransportCapability
import com.t273.mic.core.model.TransportSelectionMode
import com.t273.mic.core.model.TransportSupportStatus
import com.t273.mic.core.model.TransportType
import com.t273.mic.diagnostics.DiagnosticsRecorder
import com.t273.mic.protocol.AudioFramePayload
import com.t273.mic.protocol.AuthProofPayload
import com.t273.mic.protocol.AuthResultPayload
import com.t273.mic.protocol.ControlCommand
import com.t273.mic.protocol.ControlPayload
import com.t273.mic.protocol.HelloAckPayload
import com.t273.mic.protocol.HelloPayload
import com.t273.mic.protocol.PacketType
import com.t273.mic.protocol.PairRequestPayload
import com.t273.mic.protocol.PairResponsePayload
import com.t273.mic.protocol.PhoneMicProtocol
import com.t273.mic.protocol.PingPayload
import com.t273.mic.protocol.PongPayload
import com.t273.mic.protocol.ProtocolPacket
import com.t273.mic.security.PairingTokenStore
import com.t273.mic.security.SessionCrypto
import com.t273.mic.settings.PhoneMicSettings
import com.t273.mic.settings.SettingsRepository
import com.t273.mic.transport.AudioTransport
import com.t273.mic.transport.TransportSession
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class ConnectionManager(
  private val transports: List<AudioTransport>,
  private val tokenStore: PairingTokenStore,
  private val settingsRepository: SettingsRepository,
  private val audioEngine: AudioCaptureEngine,
  private val diagnostics: DiagnosticsRecorder,
  private val clientDisplayName: String,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
  private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
  private val transportByType = transports.associateBy { it.type }

  private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
  val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

  private val _capabilities = MutableStateFlow<Map<TransportType, TransportCapability>>(emptyMap())
  val capabilities: StateFlow<Map<TransportType, TransportCapability>> = _capabilities.asStateFlow()

  private val _discoveredEndpoints = MutableStateFlow<List<ReceiverEndpoint>>(emptyList())
  val discoveredEndpoints: StateFlow<List<ReceiverEndpoint>> = _discoveredEndpoints.asStateFlow()

  private var activeSession: TransportSession? = null
  private var activeCipher: SessionCrypto.SessionCipher? = null
  private var pendingPairingContext: PendingPairing? = null

  private var sessionJob: Job? = null
  private var streamPumpJob: Job? = null
  private var heartbeatJob: Job? = null
  private var reconnectJob: Job? = null

  @Volatile private var userDisconnected = false
  @Volatile private var lastTargetEndpoint: ReceiverEndpoint? = null

  private val controlSeq = AtomicLong(0L)
  private val pingCounter = AtomicInteger(0)
  private var lastPingSentNanos = 0L
  private var previousRttMs: Double? = null
  private var bitrateWindowBytes = 0L
  private var bitrateWindowStartMs = System.currentTimeMillis()
  private var framesSentCount = 0L
  private var framesDroppedCount = 0L

  private data class PendingPairing(
    val session: TransportSession,
    val endpoint: ReceiverEndpoint,
    val ack: HelloAckPayload,
    val cipher: SessionCrypto.SessionCipher,
    val verificationCode: String,
    val clientKeyFingerprint: String,
    val clientNonce: ByteArray,
    val pairingCompleteSignal: CompletableDeferred<Boolean>,
  )

  init {
    _capabilities.value = transports.associate { it.type to it.capability.value }
    refreshDiscoveredSnapshot()
    scope.launch {
      combine(transports.map { it.capability }) { caps ->
          caps.associateBy { it.type }
        }
        .collect { _capabilities.value = it }
    }
    scope.launch {
      combine(transports.map { it.discoveredEndpoints }) { lists ->
          lists.flatMap { it }.distinctBy { it.id }
        }
        .collect { endpoints ->
          val trustedIds = tokenStore.pairedReceivers.value.map { it.id }.toSet()
          _discoveredEndpoints.value =
            endpoints.map { ep -> ep.copy(isTrusted = ep.id in trustedIds) }
        }
    }
  }

  private fun refreshDiscoveredSnapshot() {
    val trustedIds = tokenStore.pairedReceivers.value.map { it.id }.toSet()
    _discoveredEndpoints.value =
      transports
        .flatMap { it.discoveredEndpoints.value }
        .distinctBy { it.id }
        .map { ep -> ep.copy(isTrusted = ep.id in trustedIds) }
  }

  fun refreshCapabilities() {
    transports.forEach { it.refreshCapability() }
    _capabilities.value = transports.associate { it.type to it.capability.value }
  }

  suspend fun startDiscovery() {
    if (_connectionState.value is ConnectionState.Disconnected) {
      _connectionState.value = ConnectionState.Discovering(transports.map { it.type }.toSet())
    }
    transports.forEach { transport ->
      runCatching { transport.startDiscovery() }
        .onFailure {
          diagnostics.warn("Discovery", "${transport.type.shortLabel} discovery failed", it.message)
        }
    }
    refreshDiscoveredSnapshot()
  }

  suspend fun stopDiscovery() {
    transports.forEach { runCatching { it.stopDiscovery() } }
    if (_connectionState.value is ConnectionState.Discovering) {
      _connectionState.value = ConnectionState.Disconnected
    }
  }

  fun selectEndpointByPriority(
    settings: PhoneMicSettings = settingsRepository.settings.value,
    pairedReceivers: List<PairedReceiver> = tokenStore.pairedReceivers.value,
  ): ReceiverEndpoint? {
    val liveEndpoints = transports.flatMap { it.discoveredEndpoints.value }
    val candidates = (liveEndpoints + _discoveredEndpoints.value + pairedReceivers.map { it.toEndpoint() }).distinctBy {
      it.id
    }
    val caps = transports.associate { it.type to it.capability.value }
    val transportOrder =
      when (settings.transportSelectionMode) {
        TransportSelectionMode.MANUAL -> listOf(settings.manualTransport)
        TransportSelectionMode.AUTO -> settings.transportPriority
      }

    for (type in transportOrder) {
      if (type == TransportType.BLUETOOTH && !settings.bluetoothEnabled) continue
      val cap = caps[type]
      if (cap != null && cap.status != TransportSupportStatus.AVAILABLE) continue

      val matching = candidates.filter { it.transportType == type }
      if (matching.isEmpty()) continue

      val selectedMatch =
        settings.selectedReceiverId?.let { id -> matching.firstOrNull { it.id == id } }
      if (selectedMatch != null) return selectedMatch

      val trustedMatch = matching.firstOrNull { it.isTrusted }
      if (trustedMatch != null) return trustedMatch

      return matching.first()
    }
    return null
  }

  suspend fun connectAuto(): Boolean {
    val endpoint = selectEndpointByPriority()
    if (endpoint == null) {
      _connectionState.value =
        ConnectionState.Error(
          message = "No reachable USB, Wi-Fi, or Bluetooth receiver found",
          recoverable = true,
        )
      diagnostics.warn("Connection", "Auto-connect found no available receiver")
      return false
    }
    return connect(endpoint)
  }

  suspend fun connectManualWifi(host: String, port: Int, name: String? = null): Boolean {
    val trimmedHost = host.trim()
    val endpoint =
      ReceiverEndpoint(
        id = "wifi:$trimmedHost:$port",
        name = name?.takeIf { it.isNotBlank() } ?: trimmedHost,
        transportType = TransportType.WIFI,
        host = trimmedHost,
        port = port,
        lastSeenEpochMs = System.currentTimeMillis(),
      )
    return connect(endpoint)
  }

  suspend fun connect(endpoint: ReceiverEndpoint): Boolean {
    userDisconnected = false
    lastTargetEndpoint = endpoint
    reconnectJob?.cancel()
    return establishSession(endpoint, attempt = 1)
  }

  private suspend fun establishSession(endpoint: ReceiverEndpoint, attempt: Int): Boolean {
    closeActiveSessionOnly()
    val transport = transportByType[endpoint.transportType]
    if (transport == null) {
      _connectionState.value =
        ConnectionState.Error("Unsupported transport ${endpoint.transportType.displayName}")
      return false
    }

    _connectionState.value = ConnectionState.Connecting(endpoint, endpoint.transportType)
    diagnostics.info(
      "Connection",
      "Connecting to ${endpoint.name} via ${endpoint.transportType.displayName} (attempt $attempt)",
    )

    val session =
      try {
        transport.connect(endpoint)
      } catch (e: Exception) {
        diagnostics.error("Connection", "Transport connect failed", e.message)
        handleConnectionDrop(endpoint, e.message ?: "Transport failed", attempt)
        return false
      }

    activeSession = session
    _connectionState.value = ConnectionState.Handshaking(endpoint, endpoint.transportType)

    return try {
      val config = settingsRepository.settings.value.audioConfig
      val ecdhKeyPair = SessionCrypto.generateEphemeralKeyPair()
      val clientPubDer = ecdhKeyPair.public.encoded
      val clientNonce = SessionCrypto.randomBytes(16)
      val clientId = settingsRepository.settings.value.deviceId

      val hello =
        HelloPayload(
          clientId = clientId,
          clientName = clientDisplayName,
          sampleRateHz = config.sampleRate.hz,
          channelCount = config.channelCount,
          frameDurationMs = config.frameDurationMs.ms,
          bitrateBps = config.opusBitrate.bps,
          preferredCodec = config.preferredCodec,
          supportedCodecs = listOf(AudioCodec.OPUS, AudioCodec.PCM_16),
          clientPublicKeyDer = clientPubDer,
          clientNonce = clientNonce,
        )

      val ackDeferred = CompletableDeferred<HelloAckPayload>()
      val authDeferred = CompletableDeferred<AuthResultPayload>()
      val pairDeferred = CompletableDeferred<PairResponsePayload>()

      sessionJob =
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
          session.incomingPackets.collect { packet ->
            when (packet.type) {
              PacketType.HELLO_ACK ->
                runCatching { ackDeferred.complete(HelloAckPayload.decode(packet.payload)) }
              PacketType.AUTH_RESULT ->
                runCatching {
                  val cipher = activeCipher ?: throw SecurityException("AUTH_RESULT without cipher")
                  val decrypted = decryptPacket(cipher, packet)
                  authDeferred.complete(AuthResultPayload.decode(decrypted))
                }.onFailure { err ->
                  authDeferred.completeExceptionally(err)
                }
              PacketType.PAIR_RESPONSE ->
                runCatching {
                  val cipher = activeCipher ?: throw SecurityException("PAIR_RESPONSE without cipher")
                  val decrypted = decryptPacket(cipher, packet)
                  pairDeferred.complete(PairResponsePayload.decode(decrypted))
                }.onFailure { err ->
                  pairDeferred.completeExceptionally(err)
                }
              PacketType.PONG -> handlePongPacket(packet)
              PacketType.BYE -> {
                val cipher = activeCipher
                val verified =
                  cipher == null || runCatching { decryptPacket(cipher, packet) }.isSuccess
                if (verified) {
                  diagnostics.info("Connection", "Receiver closed session gracefully")
                  if (!userDisconnected) {
                    handleConnectionDrop(endpoint, "Receiver closed session", 1)
                  }
                } else {
                  diagnostics.warn("Security", "Rejected unauthenticated BYE packet")
                }
              }
              else -> Unit
            }
          }
        }

      session.sendControlPacket(
        ProtocolPacket(
          type = PacketType.HELLO,
          flags = 0,
          sequence = controlSeq.incrementAndGet(),
          payload = hello.encode(),
        )
      )

      val ack = withTimeout(HANDSHAKE_TIMEOUT_MS) { ackDeferred.await() }
      val sharedSecret =
        SessionCrypto.computeSharedSecret(ecdhKeyPair.private, ack.receiverPublicKeyDer)
      val cipher =
        SessionCrypto.deriveSessionKey(sharedSecret, clientNonce, ack.receiverNonce)
      activeCipher = cipher

      val verificationCode =
        SessionCrypto.generateShortVerificationCode(sharedSecret, clientNonce, ack.receiverNonce)
      val receiverFingerprint = SessionCrypto.fingerprintHex(ack.receiverPublicKeyDer)
      val clientFingerprint = SessionCrypto.fingerprintHex(clientPubDer)

      val storedToken = tokenStore.getToken(ack.receiverId)
      if (ack.pairingRequired || storedToken == null) {
        val pairingSignal = CompletableDeferred<Boolean>()
        pendingPairingContext =
          PendingPairing(
            session = session,
            endpoint = endpoint.copy(id = ack.receiverId, name = ack.receiverName),
            ack = ack,
            cipher = cipher,
            verificationCode = verificationCode,
            clientKeyFingerprint = clientFingerprint,
            clientNonce = clientNonce,
            pairingCompleteSignal = pairingSignal,
          )
        _connectionState.value =
          ConnectionState.PairingRequired(
            receiver = endpoint.copy(id = ack.receiverId, name = ack.receiverName),
            transport = endpoint.transportType,
            verificationCode = verificationCode,
            challengeHex = receiverFingerprint,
          )
        diagnostics.info(
          "Security",
          "Pairing confirmation required for ${ack.receiverName}",
        )

        val approved = pairingSignal.await()
        if (!approved) {
          disconnect()
          return false
        }

        val pairRequest =
          PairRequestPayload(
            verificationCode = verificationCode,
            clientPublicKeyFingerprint = clientFingerprint,
          )
        session.sendControlPacket(
          encryptPacket(
            cipher = cipher,
            type = PacketType.PAIR_REQUEST,
            baseFlags = 0,
            sequence = controlSeq.incrementAndGet(),
            plaintext = pairRequest.encode(),
          )
        )
        val pairResp = withTimeout(HANDSHAKE_TIMEOUT_MS) { pairDeferred.await() }
        if (!pairResp.accepted || pairResp.pairingToken.isEmpty()) {
          throw SecurityException("Pairing rejected: ${pairResp.reason}")
        }

        val now = System.currentTimeMillis()
        val trusted =
          PairedReceiver(
            id = ack.receiverId,
            name = ack.receiverName,
            preferredTransport = endpoint.transportType,
            host = endpoint.host,
            port = endpoint.port,
            bluetoothAddress = endpoint.bluetoothAddress,
            pairedAtEpochMs = now,
            lastConnectedEpochMs = now,
            keyFingerprint = receiverFingerprint,
          )
        tokenStore.savePairedReceiver(trusted, pairResp.pairingToken)
        settingsRepository.setSelectedReceiverId(trusted.id)
        diagnostics.info("Security", "Paired and encrypted token saved for ${trusted.name}")
      } else {
        val proof =
          SessionCrypto.computeAuthProof(
            pairingToken = storedToken,
            clientId = clientId,
            clientNonce = clientNonce,
            receiverNonce = ack.receiverNonce,
          )
        session.sendControlPacket(
          encryptPacket(
            cipher = cipher,
            type = PacketType.AUTH_PROOF,
            baseFlags = 0,
            sequence = controlSeq.incrementAndGet(),
            plaintext = AuthProofPayload(clientId, proof).encode(),
          )
        )
        val authRes = withTimeout(HANDSHAKE_TIMEOUT_MS) { authDeferred.await() }
        if (!authRes.authenticated) {
          tokenStore.removeReceiver(ack.receiverId)
          throw SecurityException("Authentication rejected: ${authRes.message}")
        }
        tokenStore.updateLastConnected(ack.receiverId, System.currentTimeMillis())
        settingsRepository.setSelectedReceiverId(ack.receiverId)
        diagnostics.info("Security", "Authenticated with trusted receiver ${ack.receiverName}")
      }

      pendingPairingContext = null
      val connectedEndpoint =
        endpoint.copy(id = ack.receiverId, name = ack.receiverName, isTrusted = true)
      lastTargetEndpoint = connectedEndpoint
      onSessionAuthenticated(session, connectedEndpoint, ack, cipher)
      true
    } catch (e: Exception) {
      pendingPairingContext = null
      diagnostics.error("Connection", "Handshake failed", e.message)
      handleConnectionDrop(endpoint, e.message ?: "Handshake error", attempt)
      false
    }
  }

  fun confirmPairing() {
    pendingPairingContext?.pairingCompleteSignal?.complete(true)
  }

  fun cancelPairing() {
    pendingPairingContext?.pairingCompleteSignal?.complete(false)
    scope.launch { disconnect() }
  }

  private fun onSessionAuthenticated(
    session: TransportSession,
    endpoint: ReceiverEndpoint,
    ack: HelloAckPayload,
    cipher: SessionCrypto.SessionCipher,
  ) {
    framesSentCount = 0L
    framesDroppedCount = 0L
    bitrateWindowBytes = 0L
    bitrateWindowStartMs = System.currentTimeMillis()
    previousRttMs = null

    _connectionState.value =
      ConnectionState.Connected(
        receiver = endpoint,
        transport = session.transportType,
        encrypted = true,
        negotiatedCodec = ack.acceptedCodec,
        sampleRateHz = ack.acceptedSampleRateHz,
        connectedSinceEpochMs = System.currentTimeMillis(),
      )

    diagnostics.updateTelemetry {
      it.copy(
        transportType = session.transportType,
        activeCodec = ack.acceptedCodec,
        encrypted = true,
      )
    }

    startAudioPump(session, endpoint, cipher)
    startHeartbeat(session, endpoint)
  }

  private fun startAudioPump(
    session: TransportSession,
    endpoint: ReceiverEndpoint,
    cipher: SessionCrypto.SessionCipher,
  ) {
    streamPumpJob?.cancel()
    streamPumpJob =
      scope.launch {
        audioEngine.encodedFrames.collect { frame ->
          if (!session.isOpen) return@collect
          val payload =
            AudioFramePayload(
                timestampMicros = frame.timestampMicros,
                codec = frame.codec,
                sampleCount = frame.sampleCount,
                audioBytes = frame.payload,
              )
              .encode()

          var flags = 0
          if (frame.isMuted) flags = flags or PhoneMicProtocol.FLAG_MUTED
          flags =
            flags or
              when (frame.codec) {
                AudioCodec.OPUS -> PhoneMicProtocol.FLAG_CODEC_OPUS
                AudioCodec.PCM_16 -> PhoneMicProtocol.FLAG_CODEC_PCM16
              }

          val packet =
            encryptPacket(
              cipher = cipher,
              type = PacketType.AUDIO_FRAME,
              baseFlags = flags,
              sequence = frame.sequence,
              plaintext = payload,
            )

          try {
            session.sendAudioPacket(packet)
            framesSentCount++
            bitrateWindowBytes += packet.payload.size + PhoneMicProtocol.HEADER_SIZE
          } catch (e: Exception) {
            framesDroppedCount++
            diagnostics.warn("Stream", "Failed to send audio packet", e.message)
            if (!userDisconnected) {
              handleConnectionDrop(endpoint, e.message ?: "Write error", 1)
            }
            return@collect
          }

          val nowMs = System.currentTimeMillis()
          val elapsedMs = nowMs - bitrateWindowStartMs
          val bitrateKbps =
            if (elapsedMs >= 500) {
              val kbps = (bitrateWindowBytes * 8.0) / elapsedMs
              bitrateWindowBytes = 0L
              bitrateWindowStartMs = nowMs
              kbps
            } else {
              diagnostics.telemetry.value.bitrateKbps
            }

          val bufSnap = audioEngine.bufferSnapshot.value
          val totalFrames = framesSentCount + framesDroppedCount
          val lossPct =
            if (totalFrames > 0) (framesDroppedCount.toFloat() / totalFrames) * 100f else 0f

          diagnostics.updateTelemetry {
            it.copy(
              bitrateKbps = bitrateKbps,
              packetLossPercent = lossPct,
              bufferCapacityFrames = bufSnap.capacityFrames,
              bufferQueuedFrames = bufSnap.queuedFrames,
              bufferFillPercent = bufSnap.fillPercent,
              framesSent = framesSentCount,
              framesDropped = framesDroppedCount,
              underruns = bufSnap.underruns,
              overruns = bufSnap.overruns,
              activeCodec = frame.codec,
              encrypted = true,
              transportType = session.transportType,
            )
          }
        }
      }
  }

  private fun startHeartbeat(session: TransportSession, endpoint: ReceiverEndpoint) {
    heartbeatJob?.cancel()
    heartbeatJob =
      scope.launch {
        while (isActive && session.isOpen) {
          val pingId = pingCounter.incrementAndGet()
          val clientMicros = System.nanoTime() / 1_000L
          lastPingSentNanos = System.nanoTime()
          val cipher = activeCipher ?: break
          val pingPacket =
            encryptPacket(
              cipher = cipher,
              type = PacketType.PING,
              baseFlags = 0,
              sequence = controlSeq.incrementAndGet(),
              plaintext = PingPayload(pingId, clientMicros).encode(),
            )
          try {
            session.sendControlPacket(pingPacket)
          } catch (e: Exception) {
            if (!userDisconnected) {
              handleConnectionDrop(endpoint, e.message ?: "Heartbeat failed", 1)
            }
            break
          }
          delay(1_500L)
        }
      }
  }

  private fun handlePongPacket(packet: ProtocolPacket) {
    runCatching {
      val cipher = activeCipher ?: throw SecurityException("PONG without active cipher")
      val decrypted = decryptPacket(cipher, packet)
      val pong = PongPayload.decode(decrypted)
      val nowMicros = System.nanoTime() / 1_000L
      val rttMs = ((nowMicros - pong.clientTimestampMicros).coerceAtLeast(0L)) / 1_000.0
      val prev = previousRttMs
      val jitterMs =
        if (prev == null) 0.0 else (diagnostics.telemetry.value.jitterMs * 0.75) + (abs(rttMs - prev) * 0.25)
      previousRttMs = rttMs
      diagnostics.updateTelemetry {
        it.copy(
          rttMs = rttMs,
          jitterMs = jitterMs,
          receiverQueueDepth = pong.receiverQueueDepthFrames,
          receiverDroppedFrames = pong.receiverDroppedFrames,
        )
      }
    }
  }

  suspend fun sendMuteControl(muted: Boolean) {
    val session = activeSession ?: return
    val cipher = activeCipher ?: return
    if (!session.isOpen) return
    val cmd = if (muted) ControlCommand.SET_MUTED else ControlCommand.SET_UNMUTED
    runCatching {
      session.sendControlPacket(
        encryptPacket(
          cipher = cipher,
          type = PacketType.CONTROL,
          baseFlags = 0,
          sequence = controlSeq.incrementAndGet(),
          plaintext = ControlPayload(cmd).encode(),
        )
      )
    }
  }

  suspend fun notifyAudioReconfigured(config: AudioConfig) {
    val session = activeSession ?: return
    val cipher = activeCipher ?: return
    if (!session.isOpen) return
    runCatching {
      session.sendControlPacket(
        encryptPacket(
          cipher = cipher,
          type = PacketType.CONTROL,
          baseFlags = 0,
          sequence = controlSeq.incrementAndGet(),
          plaintext =
            ControlPayload(
                ControlCommand.RECONFIGURE_AUDIO,
                config.sampleRate.hz,
                config.opusBitrate.bps,
              )
              .encode(),
        )
      )
    }
  }

  private fun handleConnectionDrop(endpoint: ReceiverEndpoint, reason: String, attempt: Int) {
    scope.launch {
      closeActiveSessionOnly()
      val settings = settingsRepository.settings.value
      if (userDisconnected || !settings.autoReconnect) {
        _connectionState.value = ConnectionState.Error(reason, recoverable = true, receiver = endpoint)
        diagnostics.resetTelemetry()
        return@launch
      }

      val backoffMs = minOf(10_000L, 1_000L shl (attempt - 1).coerceAtMost(4))
      _connectionState.value =
        ConnectionState.Reconnecting(
          receiver = endpoint,
          transport = endpoint.transportType,
          attempt = attempt,
          nextRetryDelayMs = backoffMs,
          reason = reason,
        )
      diagnostics.warn(
        "Connection",
        "Disconnected ($reason). Retrying in ${backoffMs}ms (attempt $attempt)",
      )

      reconnectJob?.cancel()
      reconnectJob =
        scope.launch {
          delay(backoffMs)
          if (!userDisconnected) {
            establishSession(endpoint, attempt + 1)
          }
        }
    }
  }

  suspend fun disconnect() {
    userDisconnected = true
    reconnectJob?.cancel()
    pendingPairingContext?.pairingCompleteSignal?.complete(false)
    pendingPairingContext = null
    activeSession?.let { session ->
      if (session.isOpen) {
        runCatching {
          val cipher = activeCipher
          val byePacket =
            if (cipher != null) {
              encryptPacket(
                cipher = cipher,
                type = PacketType.BYE,
                baseFlags = 0,
                sequence = controlSeq.incrementAndGet(),
                plaintext = ByteArray(0),
              )
            } else {
              ProtocolPacket(
                type = PacketType.BYE,
                flags = 0,
                sequence = controlSeq.incrementAndGet(),
                payload = ByteArray(0),
              )
            }
          session.sendControlPacket(byePacket)
        }
      }
    }
    closeActiveSessionOnly()
    _connectionState.value = ConnectionState.Disconnected
    diagnostics.resetTelemetry()
    diagnostics.info("Connection", "Disconnected by user")
  }

  private fun encryptPacket(
    cipher: SessionCrypto.SessionCipher,
    type: PacketType,
    baseFlags: Int,
    sequence: Long,
    plaintext: ByteArray,
  ): ProtocolPacket {
    val flags = baseFlags or com.t273.mic.protocol.PhoneMicProtocol.FLAG_ENCRYPTED
    val headerAad =
      ProtocolPacket(
          type = type,
          flags = flags,
          sequence = sequence,
          payload = ByteArray(plaintext.size + GCM_TAG_BYTES),
        )
        .encodeHeader()
    val encryptedBytes = cipher.encrypt(sequence, plaintext, headerAad)
    return ProtocolPacket(
      type = type,
      flags = flags,
      sequence = sequence,
      payload = encryptedBytes,
    )
  }

  private fun decryptPacket(
    cipher: SessionCrypto.SessionCipher,
    packet: ProtocolPacket,
  ): ByteArray {
    if (!packet.isEncrypted) {
      throw SecurityException("Plaintext ${packet.type} packet rejected")
    }
    return cipher.decrypt(packet.sequence, packet.payload, packet.encodeHeader())
  }

  private suspend fun closeActiveSessionOnly() {
    streamPumpJob?.cancel()
    streamPumpJob = null
    heartbeatJob?.cancel()
    heartbeatJob = null
    sessionJob?.cancel()
    sessionJob = null
    activeCipher = null
    runCatching { activeSession?.close() }
    activeSession = null
  }

  companion object {
    const val HANDSHAKE_TIMEOUT_MS = 10_000L
    private const val GCM_TAG_BYTES = 16
  }
}
