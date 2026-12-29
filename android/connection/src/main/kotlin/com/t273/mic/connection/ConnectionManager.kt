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
import com.t273.mic.protocol.AudioPacketPayload
import com.t273.mic.protocol.AuthChallengeMsg
import com.t273.mic.protocol.AuthResponseMsg
import com.t273.mic.protocol.ClientHelloMsg
import com.t273.mic.protocol.DisconnectNoticeMsg
import com.t273.mic.protocol.ErrorReportMsg
import com.t273.mic.protocol.HeartbeatAckMsg
import com.t273.mic.protocol.HeartbeatMsg
import com.t273.mic.protocol.MessageType
import com.t273.mic.protocol.MuteStateMsg
import com.t273.mic.protocol.PairChallengeMsg
import com.t273.mic.protocol.PairConfirmMsg
import com.t273.mic.protocol.PairRejectMsg
import com.t273.mic.protocol.PairRequestMsg
import com.t273.mic.protocol.Phm1AudioFormatSpec
import com.t273.mic.protocol.Phm1Json
import com.t273.mic.protocol.PhoneMicProtocol
import com.t273.mic.protocol.ProtocolPacket
import com.t273.mic.protocol.ServerHelloMsg
import com.t273.mic.protocol.SessionAcceptMsg
import com.t273.mic.protocol.SessionNegotiateMsg
import com.t273.mic.security.PairingTokenStore
import com.t273.mic.security.SessionCrypto
import com.t273.mic.settings.PhoneMicSettings
import com.t273.mic.settings.SettingsRepository
import com.t273.mic.transport.AudioTransport
import com.t273.mic.transport.TransportSession
import com.t273.mic.transport.TransportSessionState
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

class ConnectionManager(
  private val transports: List<AudioTransport>,
  private val tokenStore: PairingTokenStore,
  private val settingsRepository: SettingsRepository,
  private val audioEngine: AudioCaptureEngine,
  private val diagnostics: DiagnosticsRecorder,
  private val clientDisplayName: String,
  ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
  private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

  private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
  val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

  private val _capabilities = MutableStateFlow<Map<TransportType, TransportCapability>>(emptyMap())
  val capabilities: StateFlow<Map<TransportType, TransportCapability>> = _capabilities.asStateFlow()

  private val _discoveredEndpoints = MutableStateFlow<List<ReceiverEndpoint>>(emptyList())
  val discoveredEndpoints: StateFlow<List<ReceiverEndpoint>> = _discoveredEndpoints.asStateFlow()

  private val connectionMutex = Mutex()

  /** Every accepted connection attempt owns a new generation. Stale work must never win. */
  private val generation = AtomicLong(0L)

  @Volatile private var activeSession: TransportSession? = null
  @Volatile private var activeCipher: SessionCrypto.SessionCipher? = null
  @Volatile private var encryptionActive = false
  @Volatile private var pendingPairingContext: PendingPairing? = null

  private var sessionJob: Job? = null
  private var streamPumpJob: Job? = null
  private var heartbeatJob: Job? = null
  private var reconnectJob: Job? = null
  private var sessionObserverJob: Job? = null

  @Volatile private var userDisconnected = false
  @Volatile private var lastTargetEndpoint: ReceiverEndpoint? = null

  /** Attempt counter persists through reconnect cycles until a session is authenticated. */
  @Volatile private var retryAttempt = 0

  /** Guards against two failures from the same session starting two recovery chains. */
  @Volatile private var lastDropGeneration = -1L

  private val plainSeq = AtomicLong(0L)
  private val encryptedTxSeq = AtomicLong(0L)
  private var previousRttMs: Double? = null
  private var bitrateWindowBytes = 0L
  private var bitrateWindowStartMs = System.currentTimeMillis()
  private var framesSentCount = 0L
  private var framesDroppedCount = 0L

  @Volatile private var connectedAtMs = 0L
  @Volatile private var lastHeartbeatAckMs = 0L

  private data class PendingPairing(
    val generation: Long,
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
      val cap = caps[type] ?: continue
      if (cap.status == TransportSupportStatus.HARDWARE_UNAVAILABLE || cap.status == TransportSupportStatus.UNSUPPORTED_CONFIGURATION) {
        continue
      }
      val preferred =
        candidates.firstOrNull { it.transportType == type && it.id == settings.selectedReceiverId }
          ?: candidates.firstOrNull { it.transportType == type && it.isTrusted }
          ?: candidates.firstOrNull { it.transportType == type }
      if (preferred != null) return preferred
    }
    return null
  }

  suspend fun connectAuto(): Boolean {
    val target = selectEndpointByPriority()
    if (target == null) {
      diagnostics.warn("Connection", "No available receiver endpoint found for auto-connect")
      return false
    }
    return connect(target)
  }

  suspend fun connectManualWifi(
    host: String,
    port: Int = PhoneMicProtocol.DEFAULT_PORT,
    friendlyName: String = "",
  ): Boolean {
    val trimmedHost = host.trim()
    val name = friendlyName.trim().ifEmpty { trimmedHost }
    val endpoint =
      ReceiverEndpoint(
        id = "wifi:$trimmedHost:$port",
        name = name,
        transportType = TransportType.WIFI,
        host = trimmedHost,
        port = port,
        lastSeenEpochMs = System.currentTimeMillis(),
      )
    return connect(endpoint)
  }

  suspend fun connect(endpoint: ReceiverEndpoint): Boolean {
    userDisconnected = false
    retryAttempt = 0
    reconnectJob?.cancel()
    lastTargetEndpoint = endpoint
    return establishSession(endpoint)
  }

  private fun transportWireName(type: TransportType): String =
    when (type) {
      TransportType.USB -> "usb"
      TransportType.WIFI -> "wifi"
      TransportType.BLUETOOTH -> "bluetooth"
    }

  private fun isCurrent(gen: Long): Boolean = generation.get() == gen

  private fun ensureCurrent(gen: Long) {
    if (!isCurrent(gen)) throw StaleConnectionException()
  }

  /**
   * Starts a new session generation. Closes the previous session and cancels its media jobs so a
   * late handshake can never overwrite the newest connection.
   */
  private suspend fun beginSession(endpoint: ReceiverEndpoint): Long {
    val gen =
      connectionMutex.withLock {
        val next = generation.incrementAndGet()
        pendingPairingContext?.pairingCompleteSignal?.complete(false)
        pendingPairingContext = null
        closeSessionAndJobs()
        plainSeq.set(0L)
        encryptedTxSeq.set(0L)
        _connectionState.value = ConnectionState.Connecting(endpoint, endpoint.transportType)
        next
      }
    diagnostics.info(
      "Connection",
      "Connecting to ${endpoint.name} via ${endpoint.transportType.shortLabel}",
    )
    return gen
  }

  private suspend fun establishSession(endpoint: ReceiverEndpoint): Boolean {
    val myGeneration = beginSession(endpoint)

    val transport = transports.firstOrNull { it.type == endpoint.transportType }
    if (transport == null) {
      if (isCurrent(myGeneration)) {
        _connectionState.value =
          ConnectionState.Error("Transport ${endpoint.transportType.displayName} unavailable", false)
      }
      return false
    }

    val session =
      try {
        transport.connect(endpoint)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        diagnostics.error("Connection", "Transport connect failed", e.message)
        if (isCurrent(myGeneration)) {
          handleConnectionDrop(endpoint, e.message ?: "Transport failed")
        }
        return false
      }

    if (!isCurrent(myGeneration)) {
      runCatching { session.close() }
      return false
    }

    activeSession = session
    observeSessionLifecycle(session, myGeneration, endpoint)
    _connectionState.value = ConnectionState.Handshaking(endpoint, endpoint.transportType)

    return try {
      val config = settingsRepository.settings.value.audioConfig
      val identity = tokenStore.getOrCreateIdentityKeyPair()
      val eph = SessionCrypto.EphemeralExchange.create()
      val clientNonce = SessionCrypto.randomBytes(32)
      val deviceId = settingsRepository.settings.value.deviceId

      val serverHelloDeferred = CompletableDeferred<ServerHelloMsg>()
      val pairChallengeDeferred = CompletableDeferred<PairChallengeMsg>()
      val authChallengeDeferred = CompletableDeferred<AuthChallengeMsg>()
      val sessionAcceptDeferred = CompletableDeferred<SessionAcceptMsg>()

      sessionJob =
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
          session.incomingPackets.collect { packet ->
            when (packet.type) {
              MessageType.SERVER_HELLO ->
                runCatching {
                  val env = Phm1Json.decodeEnvelope(packet.payload)
                  serverHelloDeferred.complete(Phm1Json.decodeBody(env))
                }.onFailure { serverHelloDeferred.completeExceptionally(it) }
              MessageType.PAIR_CHALLENGE ->
                runCatching {
                  val env = Phm1Json.decodeEnvelope(packet.payload)
                  pairChallengeDeferred.complete(Phm1Json.decodeBody(env))
                }.onFailure { pairChallengeDeferred.completeExceptionally(it) }
              MessageType.PAIR_REJECT ->
                runCatching {
                  val env = Phm1Json.decodeEnvelope(packet.payload)
                  val rej = Phm1Json.decodeBody<PairRejectMsg>(env)
                  val err = SecurityException("Pairing rejected: ${rej.reason}")
                  pairChallengeDeferred.completeExceptionally(err)
                  authChallengeDeferred.completeExceptionally(err)
                }
              MessageType.AUTH_CHALLENGE ->
                runCatching {
                  val env = Phm1Json.decodeEnvelope(packet.payload)
                  authChallengeDeferred.complete(Phm1Json.decodeBody(env))
                }.onFailure { authChallengeDeferred.completeExceptionally(it) }
              MessageType.SESSION_ACCEPT ->
                runCatching {
                  val cipher =
                    activeCipher ?: throw SecurityException("SESSION_ACCEPT without cipher")
                  val pt = decryptPacket(cipher, packet)
                  val env = Phm1Json.decodeEnvelope(pt)
                  sessionAcceptDeferred.complete(Phm1Json.decodeBody(env))
                }.onFailure { sessionAcceptDeferred.completeExceptionally(it) }
              MessageType.HEARTBEAT_ACK -> handleHeartbeatAck(packet)
              MessageType.MUTE_STATE ->
                runCatching {
                  val cipher = activeCipher ?: return@runCatching
                  val pt = decryptPacket(cipher, packet)
                  val env = Phm1Json.decodeEnvelope(pt)
                  val mute = Phm1Json.decodeBody<MuteStateMsg>(env)
                  diagnostics.info("Audio", "Receiver mute sync: ${mute.muted}")
                }
              MessageType.ERROR_REPORT ->
                runCatching {
                  val pt =
                    if (packet.isEncrypted) {
                      val cipher = activeCipher ?: return@runCatching
                      decryptPacket(cipher, packet)
                    } else {
                      packet.payload
                    }
                  val env = Phm1Json.decodeEnvelope(pt)
                  val err = Phm1Json.decodeBody<ErrorReportMsg>(env)
                  diagnostics.error("Receiver", err.message)
                }
              MessageType.DISCONNECT -> {
                val cipher = activeCipher
                val verified =
                  !encryptionActive ||
                    (cipher != null && runCatching { decryptPacket(cipher, packet) }.isSuccess)
                if (verified) {
                  diagnostics.info("Connection", "Receiver closed session gracefully")
                  if (!userDisconnected && isCurrent(myGeneration)) {
                    handleConnectionDrop(endpoint, "Receiver closed session")
                  }
                } else {
                  diagnostics.warn("Security", "Rejected unauthenticated DISCONNECT packet")
                }
              }
              else -> Unit
            }
          }
        }

      val clientHello =
        ClientHelloMsg(
          deviceId = deviceId,
          deviceName = clientDisplayName,
          transport = transportWireName(endpoint.transportType),
          identityPubkeyHex = identity.publicKeyHex,
          ephemeralX25519Hex = eph.publicHex,
          clientNonceHex = SessionCrypto.bytesToHex(clientNonce),
        )
      session.sendControlPacket(
        ProtocolPacket(
          type = MessageType.CLIENT_HELLO,
          flags = PhoneMicProtocol.FLAG_CONTROL,
          sequence = plainSeq.incrementAndGet(),
          timestampUs = System.nanoTime() / 1_000L,
          payload = Phm1Json.encodeEnvelope("client_hello", clientHello),
        )
      )

      val serverHello = withTimeout(HANDSHAKE_TIMEOUT_MS) { serverHelloDeferred.await() }
      ensureCurrent(myGeneration)
      val serverNonce = SessionCrypto.hexToBytes(serverHello.serverNonceHex)
      val keys =
        eph.complete(
          peerPublicHex = serverHello.ephemeralX25519Hex,
          clientNonce = clientNonce,
          serverNonce = serverNonce,
          receiverIsServer = false,
        )
      val cipher = SessionCrypto.SessionCipher(keys, receiverIsServer = false)
      activeCipher = cipher

      val storedPubkeyBytes = tokenStore.getToken(serverHello.receiverId)
      val storedPubkeyHex = storedPubkeyBytes?.toString(Charsets.UTF_8)
      if (storedPubkeyHex != null && storedPubkeyHex != serverHello.identityPubkeyHex) {
        throw SecurityException("Receiver Ed25519 identity key mismatch")
      }

      if (!serverHello.paired || storedPubkeyHex == null) {
        val signPayload = "$deviceId:$clientDisplayName:${serverHello.serverNonceHex}"
        val pairReq =
          PairRequestMsg(
            deviceId = deviceId,
            deviceName = clientDisplayName,
            identityPubkeyHex = identity.publicKeyHex,
            signatureHex = identity.signHex(signPayload.toByteArray(Charsets.UTF_8)),
          )
        session.sendControlPacket(
          ProtocolPacket(
            type = MessageType.PAIR_REQUEST,
            flags = PhoneMicProtocol.FLAG_CONTROL,
            sequence = plainSeq.incrementAndGet(),
            timestampUs = System.nanoTime() / 1_000L,
            payload = Phm1Json.encodeEnvelope("pair_request", pairReq),
          )
        )

        val challenge = withTimeout(HANDSHAKE_TIMEOUT_MS) { pairChallengeDeferred.await() }
        ensureCurrent(myGeneration)
        val pairingSignal = CompletableDeferred<Boolean>()
        pendingPairingContext = PendingPairing(myGeneration, pairingSignal)
        val receiverFp = SessionCrypto.keyFingerprint(serverHello.identityPubkeyHex)
        _connectionState.value =
          ConnectionState.PairingRequired(
            receiver = endpoint.copy(id = serverHello.receiverId, name = serverHello.receiverName),
            transport = endpoint.transportType,
            verificationCode = challenge.sasCode,
            challengeHex = receiverFp,
          )
        diagnostics.info(
          "Security",
          "Pairing confirmation required for ${serverHello.receiverName}",
        )

        val approved =
          try {
            withTimeout(PAIRING_TIMEOUT_MS) { pairingSignal.await() }
          } catch (_: TimeoutCancellationException) {
            pendingPairingContext = null
            disconnect()
            _connectionState.value =
              ConnectionState.Error(
                "Pairing timed out. Start the connection again and match the code shown on your computer.",
                recoverable = true,
                receiver = endpoint,
              )
            return false
          }
        ensureCurrent(myGeneration)
        pendingPairingContext = null
        if (!approved) {
          disconnect()
          return false
        }

        val confirm =
          PairConfirmMsg(
            deviceId = deviceId,
            challengeNonceHex = challenge.challengeNonceHex,
            signatureHex =
              identity.signHex(challenge.challengeNonceHex.toByteArray(Charsets.UTF_8)),
            userConfirmed = true,
          )
        session.sendControlPacket(
          ProtocolPacket(
            type = MessageType.PAIR_CONFIRM,
            flags = PhoneMicProtocol.FLAG_CONTROL,
            sequence = plainSeq.incrementAndGet(),
            timestampUs = System.nanoTime() / 1_000L,
            payload = Phm1Json.encodeEnvelope("pair_confirm", confirm),
          )
        )

        val now = System.currentTimeMillis()
        val trusted =
          PairedReceiver(
            id = serverHello.receiverId,
            name = serverHello.receiverName,
            preferredTransport = endpoint.transportType,
            host = endpoint.host,
            port = endpoint.port,
            bluetoothAddress = endpoint.bluetoothAddress,
            pairedAtEpochMs = now,
            lastConnectedEpochMs = now,
            keyFingerprint = receiverFp,
          )
        tokenStore.savePairedReceiver(
          trusted,
          serverHello.identityPubkeyHex.toByteArray(Charsets.UTF_8),
        )
        settingsRepository.setSelectedReceiverId(trusted.id)
        diagnostics.info("Security", "Paired and saved Ed25519 identity for ${trusted.name}")
      }

      val authChal = withTimeout(HANDSHAKE_TIMEOUT_MS) { authChallengeDeferred.await() }
      ensureCurrent(myGeneration)
      val authMsg = "${authChal.challengeNonceHex}:${serverHello.serverNonceHex}"
      val authResp =
        AuthResponseMsg(
          deviceId = deviceId,
          signatureHex = identity.signHex(authMsg.toByteArray(Charsets.UTF_8)),
        )
      session.sendControlPacket(
        ProtocolPacket(
          type = MessageType.AUTH_RESPONSE,
          flags = PhoneMicProtocol.FLAG_CONTROL,
          sequence = plainSeq.incrementAndGet(),
          timestampUs = System.nanoTime() / 1_000L,
          payload = Phm1Json.encodeEnvelope("auth_response", authResp),
        )
      )

      // All frames after AuthResponse are ChaCha20-Poly1305 AEAD encrypted with a PHM1 header AAD
      encryptionActive = true
      val negotiate =
        SessionNegotiateMsg(
          desiredAudio =
            Phm1AudioFormatSpec(
              codec = if (config.preferredCodec == AudioCodec.OPUS) "opus" else "pcm16",
              sampleRateHz = config.sampleRate.hz,
              channels = config.channelCount,
              frameDurationMs = config.frameDurationMs.ms,
              bitrateBps = config.opusBitrate.bps,
              inbandFec = true,
              dtx = false,
            ),
          targetJitterMs = 20,
          preferredTransport = transportWireName(endpoint.transportType),
        )
      session.sendControlPacket(
        encryptPacket(
          cipher = cipher,
          type = MessageType.SESSION_NEGOTIATE,
          baseFlags = PhoneMicProtocol.FLAG_CONTROL,
          sequence = encryptedTxSeq.incrementAndGet(),
          timestampUs = System.nanoTime() / 1_000L,
          plaintext = Phm1Json.encodeEnvelope("session_negotiate", negotiate),
        )
      )

      val accept = withTimeout(HANDSHAKE_TIMEOUT_MS) { sessionAcceptDeferred.await() }
      ensureCurrent(myGeneration)

      tokenStore.updateLastConnected(serverHello.receiverId, System.currentTimeMillis())
      settingsRepository.setSelectedReceiverId(serverHello.receiverId)
      pendingPairingContext = null

      val connectedEndpoint =
        endpoint.copy(
          id = serverHello.receiverId,
          name = serverHello.receiverName,
          isTrusted = true,
        )
      lastTargetEndpoint = connectedEndpoint
      retryAttempt = 0
      onSessionAuthenticated(session, connectedEndpoint, accept, cipher, myGeneration)
      true
    } catch (_: StaleConnectionException) {
      diagnostics.info("Connection", "Discarded a stale connection attempt")
      false
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      pendingPairingContext = null
      diagnostics.error("Connection", "PHM1 handshake failed", e.message)
      if (isCurrent(myGeneration)) {
        handleConnectionDrop(endpoint, e.message ?: "Handshake error")
      }
      false
    }
  }

  fun confirmPairing() {
    val pending = pendingPairingContext ?: return
    if (pending.generation != generation.get()) return
    pending.pairingCompleteSignal.complete(true)
  }

  fun cancelPairing() {
    val pending = pendingPairingContext ?: return
    if (pending.generation != generation.get()) return
    pending.pairingCompleteSignal.complete(false)
    scope.launch {
      if (generation.get() == pending.generation) disconnect()
    }
  }

  private fun observeSessionLifecycle(
    session: TransportSession,
    sessionGeneration: Long,
    endpoint: ReceiverEndpoint,
  ) {
    sessionObserverJob?.cancel()
    sessionObserverJob =
      scope.launch {
        session.sessionState.collect { state ->
          if (state is TransportSessionState.Closed &&
            !state.expected &&
            isCurrent(sessionGeneration) &&
            activeSession === session
          ) {
            handleConnectionDrop(endpoint, state.reason ?: "Transport connection lost")
          }
        }
      }
  }

  private fun onSessionAuthenticated(
    session: TransportSession,
    endpoint: ReceiverEndpoint,
    accept: SessionAcceptMsg,
    cipher: SessionCrypto.SessionCipher,
    sessionGeneration: Long,
  ) {
    if (!isCurrent(sessionGeneration)) return
    framesSentCount = 0L
    framesDroppedCount = 0L
    bitrateWindowBytes = 0L
    bitrateWindowStartMs = System.currentTimeMillis()
    previousRttMs = null
    connectedAtMs = System.currentTimeMillis()
    lastHeartbeatAckMs = connectedAtMs

    val negotiatedCodec =
      if (accept.negotiatedAudio.codec == "pcm16") AudioCodec.PCM_16 else AudioCodec.OPUS

    _connectionState.value =
      ConnectionState.Connected(
        receiver = endpoint,
        transport = session.transportType,
        encrypted = true,
        negotiatedCodec = negotiatedCodec,
        sampleRateHz = accept.negotiatedAudio.sampleRateHz,
        connectedSinceEpochMs = System.currentTimeMillis(),
      )

    diagnostics.updateTelemetry {
      it.copy(
        transportType = session.transportType,
        activeCodec = negotiatedCodec,
        encrypted = true,
      )
    }

    startAudioPump(session, endpoint, cipher)
    startHeartbeat(session, endpoint, cipher)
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
          val cfg = settingsRepository.settings.value.audioConfig
          val payload =
            AudioPacketPayload(
                dtxSilence = frame.isMuted,
                hasFec = frame.codec == AudioCodec.OPUS,
                senderMuted = frame.isMuted,
                codec = frame.codec,
                sampleRateHz = cfg.sampleRate.hz,
                channels = cfg.channelCount,
                frameSamplesPerChannel = frame.sampleCount,
                data = frame.payload,
              )
              .encode()

          val packet =
            encryptPacket(
              cipher = cipher,
              type = MessageType.AUDIO_FRAME,
              baseFlags = PhoneMicProtocol.FLAG_AUDIO,
              sequence = encryptedTxSeq.incrementAndGet(),
              timestampUs = frame.timestampMicros,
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
              handleConnectionDrop(endpoint, e.message ?: "Write error")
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

  private fun startHeartbeat(
    session: TransportSession,
    endpoint: ReceiverEndpoint,
    cipher: SessionCrypto.SessionCipher,
  ) {
    heartbeatJob?.cancel()
    heartbeatJob =
      scope.launch {
        while (isActive && session.isOpen) {
          val clientMicros = System.nanoTime() / 1_000L
          val hb =
            HeartbeatMsg(
              sentAtUs = clientMicros,
              bufferFillMs = (audioEngine.bufferSnapshot.value.queuedFrames * 20),
              packetsReceived = framesSentCount,
              packetsLost = framesDroppedCount,
            )
          val packet =
            encryptPacket(
              cipher = cipher,
              type = MessageType.HEARTBEAT,
              baseFlags = PhoneMicProtocol.FLAG_CONTROL,
              sequence = encryptedTxSeq.incrementAndGet(),
              timestampUs = clientMicros,
              plaintext = Phm1Json.encodeEnvelope("heartbeat", hb),
            )
          try {
            session.sendControlPacket(packet)
          } catch (e: Exception) {
            if (!userDisconnected) {
              handleConnectionDrop(endpoint, e.message ?: "Heartbeat failed")
            }
            break
          }
          delay(HEARTBEAT_INTERVAL_MS)

          val lastSeen = maxOf(connectedAtMs, lastHeartbeatAckMs)
          if (System.currentTimeMillis() - lastSeen > HEARTBEAT_ACK_TIMEOUT_MS) {
            diagnostics.warn("Connection", "Heartbeat acknowledgement timed out")
            if (!userDisconnected) {
              handleConnectionDrop(endpoint, "Heartbeat acknowledgement timed out")
            }
            break
          }
        }
      }
  }

  private fun handleHeartbeatAck(packet: ProtocolPacket) {
    runCatching {
      val cipher = activeCipher ?: throw SecurityException("HEARTBEAT_ACK without active cipher")
      val decrypted = decryptPacket(cipher, packet)
      val env = Phm1Json.decodeEnvelope(decrypted)
      val ack = Phm1Json.decodeBody<HeartbeatAckMsg>(env)
      val nowMicros = System.nanoTime() / 1_000L
      lastHeartbeatAckMs = System.currentTimeMillis()
      val rttMs = ((nowMicros - ack.echoedSentAtUs).coerceAtLeast(0L)) / 1_000.0
      val prev = previousRttMs
      val jitterMs =
        if (prev == null) 0.0
        else (diagnostics.telemetry.value.jitterMs * 0.75) + (abs(rttMs - prev) * 0.25)
      previousRttMs = rttMs
      diagnostics.updateTelemetry {
        it.copy(
          rttMs = rttMs,
          jitterMs = jitterMs,
          receiverDroppedFrames = ack.underruns,
        )
      }
    }
  }

  suspend fun sendMuteControl(muted: Boolean) {
    val session = activeSession ?: return
    val cipher = activeCipher ?: return
    if (!session.isOpen || !encryptionActive) return
    runCatching {
      session.sendControlPacket(
        encryptPacket(
          cipher = cipher,
          type = MessageType.MUTE_STATE,
          baseFlags = PhoneMicProtocol.FLAG_CONTROL,
          sequence = encryptedTxSeq.incrementAndGet(),
          timestampUs = System.nanoTime() / 1_000L,
          plaintext = Phm1Json.encodeEnvelope("mute_state", MuteStateMsg(muted = muted)),
        )
      )
    }
  }

  suspend fun notifyAudioReconfigured(config: AudioConfig) {
    val session = activeSession ?: return
    val cipher = activeCipher ?: return
    if (!session.isOpen || !encryptionActive) return
    val neg =
      SessionNegotiateMsg(
        desiredAudio =
          Phm1AudioFormatSpec(
            codec = if (config.preferredCodec == AudioCodec.OPUS) "opus" else "pcm16",
            sampleRateHz = config.sampleRate.hz,
            channels = config.channelCount,
            frameDurationMs = config.frameDurationMs.ms,
            bitrateBps = config.opusBitrate.bps,
            inbandFec = true,
            dtx = false,
          ),
        targetJitterMs = 20,
        preferredTransport = transportWireName(session.transportType),
      )
    runCatching {
      session.sendControlPacket(
        encryptPacket(
          cipher = cipher,
          type = MessageType.SESSION_NEGOTIATE,
          baseFlags = PhoneMicProtocol.FLAG_CONTROL,
          sequence = encryptedTxSeq.incrementAndGet(),
          timestampUs = System.nanoTime() / 1_000L,
          plaintext = Phm1Json.encodeEnvelope("session_negotiate", neg),
        )
      )
    }
  }

  @Synchronized
  private fun claimDropForCurrentGeneration(): Boolean {
    val gen = generation.get()
    if (gen <= 0L || lastDropGeneration == gen) return false
    lastDropGeneration = gen
    return true
  }

  /**
   * Single recovery entry point for reader, heartbeat, audio-pump and handshake failures.
   * One session generation produces one reconnect chain.
   */
  private fun handleConnectionDrop(endpoint: ReceiverEndpoint, reason: String) {
    if (userDisconnected) return
    if (!claimDropForCurrentGeneration()) return
    val dropGeneration = generation.get()
    reconnectJob?.cancel()

    scope.launch {
      connectionMutex.withLock {
        if (generation.get() == dropGeneration) {
          closeSessionAndJobs()
        }
      }
      if (userDisconnected || generation.get() != dropGeneration) return@launch

      val settings = settingsRepository.settings.value
      if (!settings.autoReconnect) {
        _connectionState.value =
          ConnectionState.Error(reason, recoverable = true, receiver = endpoint)
        diagnostics.resetTelemetry()
        return@launch
      }

      retryAttempt += 1
      val attempt = retryAttempt
      val backoffMs = minOf(MAX_RETRY_DELAY_MS, INITIAL_RETRY_DELAY_MS shl (attempt - 1).coerceAtMost(4))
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

      reconnectJob =
        scope.launch {
          delay(backoffMs)
          if (!userDisconnected && generation.get() == dropGeneration) {
            establishSession(endpoint)
          }
        }
    }
  }

  suspend fun disconnect() {
    userDisconnected = true
    generation.incrementAndGet()
    reconnectJob?.cancel()
    reconnectJob = null
    pendingPairingContext?.pairingCompleteSignal?.complete(false)
    pendingPairingContext = null

    val session = activeSession
    if (session != null && session.isOpen) {
      runCatching {
        val cipher = activeCipher
        if (cipher != null && encryptionActive) {
          session.sendControlPacket(
            encryptPacket(
              cipher = cipher,
              type = MessageType.DISCONNECT,
              baseFlags = PhoneMicProtocol.FLAG_CONTROL,
              sequence = encryptedTxSeq.incrementAndGet(),
              timestampUs = System.nanoTime() / 1_000L,
              plaintext =
                Phm1Json.encodeEnvelope("disconnect", DisconnectNoticeMsg("user disconnected")),
            )
          )
        }
      }
    }
    connectionMutex.withLock { closeSessionAndJobs() }
    _connectionState.value = ConnectionState.Disconnected
    diagnostics.resetTelemetry()
    diagnostics.info("Connection", "Disconnected by user")
  }

  private fun encryptPacket(
    cipher: SessionCrypto.SessionCipher,
    type: MessageType,
    baseFlags: Int,
    sequence: Long,
    timestampUs: Long,
    plaintext: ByteArray,
  ): ProtocolPacket {
    val flags = baseFlags or PhoneMicProtocol.FLAG_ENCRYPTED
    val headerAad =
      ProtocolPacket(
          type = type,
          flags = flags,
          sequence = sequence,
          timestampUs = timestampUs,
          payload = ByteArray(plaintext.size + POLY1305_TAG_BYTES),
        )
        .encodeHeader()
    val encryptedBytes = cipher.encrypt(sequence, plaintext, headerAad)
    return ProtocolPacket(
      type = type,
      flags = flags,
      sequence = sequence,
      timestampUs = timestampUs,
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

  /** Stops media jobs and closes the active transport session. Must be called under connectionMutex. */
  private suspend fun closeSessionAndJobs() {
    streamPumpJob?.cancel()
    streamPumpJob = null
    heartbeatJob?.cancel()
    heartbeatJob = null
    sessionJob?.cancel()
    sessionJob = null
    sessionObserverJob?.cancel()
    sessionObserverJob = null
    activeCipher = null
    encryptionActive = false
    val session = activeSession
    activeSession = null
    if (session != null) {
      runCatching { session.close() }
        .onFailure { diagnostics.warn("Connection", "Session close reported an error", it.message) }
    }
  }

  private class StaleConnectionException : Exception("Connection attempt superseded")

  companion object {
    const val HANDSHAKE_TIMEOUT_MS = 10_000L
    const val PAIRING_TIMEOUT_MS = 60_000L
    const val HEARTBEAT_INTERVAL_MS = 1_500L
    const val HEARTBEAT_ACK_TIMEOUT_MS = 6_500L
    const val INITIAL_RETRY_DELAY_MS = 1_000L
    const val MAX_RETRY_DELAY_MS = 15_000L
    private const val POLY1305_TAG_BYTES = 16
  }
}
