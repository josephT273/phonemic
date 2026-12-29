package com.t273.mic.connection

import com.t273.mic.audio.AudioBufferSnapshot
import com.t273.mic.audio.AudioCaptureEngine
import com.t273.mic.audio.AudioCaptureState
import com.t273.mic.audio.EncodedAudioFrame
import com.t273.mic.core.model.AudioCodec
import com.t273.mic.core.model.AudioConfig
import com.t273.mic.core.model.AudioLevelMetrics
import com.t273.mic.core.model.ConnectionState
import com.t273.mic.core.model.ReceiverEndpoint
import com.t273.mic.core.model.TransportCapability
import com.t273.mic.core.model.TransportSelectionMode
import com.t273.mic.core.model.TransportSupportStatus
import com.t273.mic.core.model.TransportType
import com.t273.mic.diagnostics.InMemoryDiagnosticsRecorder
import com.t273.mic.protocol.AudioPacketPayload
import com.t273.mic.protocol.AuthChallengeMsg
import com.t273.mic.protocol.AuthResponseMsg
import com.t273.mic.protocol.ClientHelloMsg
import com.t273.mic.protocol.DisconnectNoticeMsg
import com.t273.mic.protocol.HeartbeatAckMsg
import com.t273.mic.protocol.HeartbeatMsg
import com.t273.mic.protocol.MessageType
import com.t273.mic.protocol.PairChallengeMsg
import com.t273.mic.protocol.PairConfirmMsg
import com.t273.mic.protocol.PairRequestMsg
import com.t273.mic.protocol.Phm1Json
import com.t273.mic.protocol.PhoneMicProtocol
import com.t273.mic.protocol.ProtocolPacket
import com.t273.mic.protocol.ServerHelloMsg
import com.t273.mic.protocol.SessionAcceptMsg
import com.t273.mic.protocol.SessionNegotiateMsg
import com.t273.mic.security.InMemoryPairingTokenStore
import com.t273.mic.security.SessionCrypto
import com.t273.mic.settings.InMemorySettingsRepository
import com.t273.mic.settings.PhoneMicSettings
import com.t273.mic.transport.AudioTransport
import com.t273.mic.transport.TransportSession
import com.t273.mic.transport.TransportSessionState
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionIntegrationTest {

  private class FakeAudioCaptureEngine : AudioCaptureEngine {
    private val _levelMetrics = MutableStateFlow(AudioLevelMetrics.SILENT)
    override val levelMetrics: StateFlow<AudioLevelMetrics> = _levelMetrics.asStateFlow()

    private val _encodedFrames = MutableSharedFlow<EncodedAudioFrame>(extraBufferCapacity = 16)
    override val encodedFrames: Flow<EncodedAudioFrame> = _encodedFrames.asSharedFlow()

    private val _bufferSnapshot = MutableStateFlow(AudioBufferSnapshot())
    override val bufferSnapshot: StateFlow<AudioBufferSnapshot> = _bufferSnapshot.asStateFlow()

    private val _captureState = MutableStateFlow<AudioCaptureState>(AudioCaptureState.Idle)
    override val captureState: StateFlow<AudioCaptureState> = _captureState.asStateFlow()

    override var activeCodec: AudioCodec = AudioCodec.OPUS

    override suspend fun start(config: AudioConfig) = Unit

    override fun updateConfig(config: AudioConfig) = Unit

    override suspend fun stop() = Unit

    suspend fun emitTestFrame(seq: Long, payload: ByteArray) {
      _encodedFrames.emit(
        EncodedAudioFrame(
          sequence = seq,
          timestampMicros = seq * 20_000L,
          codec = AudioCodec.OPUS,
          sampleCount = 960,
          payload = payload,
          isMuted = false,
        )
      )
    }
  }

  private class SimulatedTransport(
    override val type: TransportType,
    status: TransportSupportStatus = TransportSupportStatus.AVAILABLE,
    endpoints: List<ReceiverEndpoint> = emptyList(),
  ) : AudioTransport {
    private val _capability =
      MutableStateFlow(
        TransportCapability(
          type = type,
          status = status,
          title = type.displayName,
          summary = "Simulated $type",
        )
      )
    override val capability: StateFlow<TransportCapability> = _capability.asStateFlow()

    private val _discoveredEndpoints = MutableStateFlow(endpoints)
    override val discoveredEndpoints: StateFlow<List<ReceiverEndpoint>> =
      _discoveredEndpoints.asStateFlow()

    val receivedAudioPayloads = mutableListOf<ByteArray>()
    var activeSession: SimulatedSession? = null
    var nextSessionPlaintextSessionAccept = false
    private val serverIdentity = SessionCrypto.IdentityKeyPair.generate()
    private val trustedPeers = mutableMapOf<String, String>()

    override fun refreshCapability() = Unit

    override suspend fun startDiscovery() = Unit

    override suspend fun stopDiscovery() = Unit

    override suspend fun connect(endpoint: ReceiverEndpoint): TransportSession {
      val session =
        SimulatedSession(type, endpoint, serverIdentity, trustedPeers, receivedAudioPayloads)
          .apply { rejectSessionAcceptInPlaintext = nextSessionPlaintextSessionAccept }
      activeSession = session
      return session
    }
  }

  private class SimulatedSession(
    override val transportType: TransportType,
    override val endpoint: ReceiverEndpoint,
    private val serverIdentity: SessionCrypto.IdentityKeyPair,
    private val trustedPeers: MutableMap<String, String>,
    private val receivedAudioPayloads: MutableList<ByteArray>,
  ) : TransportSession {
    private val openFlag = AtomicBoolean(true)
    override val isOpen: Boolean
      get() = openFlag.get()

    private val _sessionState =
      MutableStateFlow<TransportSessionState>(TransportSessionState.Connected)
    override val sessionState: StateFlow<TransportSessionState> = _sessionState.asStateFlow()

    private val _incoming =
      kotlinx.coroutines.channels.Channel<ProtocolPacket>(
        kotlinx.coroutines.channels.Channel.UNLIMITED
      )
    override val incomingPackets: Flow<ProtocolPacket> =
      kotlinx.coroutines.flow.flow {
        for (pkt in _incoming) {
          emit(pkt)
        }
      }

    private val serverEph = SessionCrypto.EphemeralExchange.create()
    private val serverNonce = SessionCrypto.randomBytes(32)
    private val serverNonceHex = SessionCrypto.bytesToHex(serverNonce)
    private var cipher: SessionCrypto.SessionCipher? = null
    private var sasCode: String = ""
    private var challengeNonceHex: String = ""
    private var authNonceHex: String = ""
    private var clientId: String = ""
    private val txSeq = AtomicLong(0L)
    var rejectSessionAcceptInPlaintext = false

    private fun encryptWithAad(type: MessageType, plaintext: ByteArray): ProtocolPacket {
      val seq = txSeq.incrementAndGet()
      val flags = PhoneMicProtocol.FLAG_CONTROL or PhoneMicProtocol.FLAG_ENCRYPTED
      val aad =
        ProtocolPacket(type, flags, seq, ByteArray(plaintext.size + 16)).encodeHeader()
      val ct = cipher!!.encrypt(seq, plaintext, aad)
      return ProtocolPacket(type, flags, seq, ct)
    }

    private fun decryptWithAad(packet: ProtocolPacket): ByteArray {
      assertTrue("Expected encrypted ${packet.type}", packet.isEncrypted)
      return cipher!!.decrypt(packet.sequence, packet.payload, packet.encodeHeader())
    }

    override suspend fun sendControlPacket(packet: ProtocolPacket) {
      when (packet.type) {
        MessageType.CLIENT_HELLO -> {
          val hello = Phm1Json.decodeBody<ClientHelloMsg>(Phm1Json.decodeEnvelope(packet.payload))
          clientId = hello.deviceId
          val clientNonce = SessionCrypto.hexToBytes(hello.clientNonceHex)
          val keys = serverEph.complete(hello.ephemeralX25519Hex, clientNonce, serverNonce, true)
          sasCode = keys.sasCode
          cipher = SessionCrypto.SessionCipher(keys, receiverIsServer = true)
          val paired = trustedPeers.containsKey(clientId)

          val sh =
            ServerHelloMsg(
              receiverId = endpoint.id,
              receiverName = endpoint.name,
              osFamily = "linux",
              transport = hello.transport,
              identityPubkeyHex = serverIdentity.publicKeyHex,
              ephemeralX25519Hex = serverEph.publicHex,
              serverNonceHex = serverNonceHex,
              paired = paired,
            )
          _incoming.send(
            ProtocolPacket(
              MessageType.SERVER_HELLO,
              PhoneMicProtocol.FLAG_CONTROL,
              txSeq.incrementAndGet(),
              payload = Phm1Json.encodeEnvelope("server_hello", sh),
            )
          )

          if (paired) {
            sendAuthChallenge()
          }
        }
        MessageType.PAIR_REQUEST -> {
          val req = Phm1Json.decodeBody<PairRequestMsg>(Phm1Json.decodeEnvelope(packet.payload))
          val msg = "${req.deviceId}:${req.deviceName}:$serverNonceHex".toByteArray()
          assertTrue(SessionCrypto.verifySignatureHex(req.identityPubkeyHex, msg, req.signatureHex))
          trustedPeers[req.deviceId] = req.identityPubkeyHex
          challengeNonceHex = SessionCrypto.randomHex32()
          val pc = PairChallengeMsg(challengeNonceHex, sasCode, 60L)
          _incoming.send(
            ProtocolPacket(
              MessageType.PAIR_CHALLENGE,
              PhoneMicProtocol.FLAG_CONTROL,
              txSeq.incrementAndGet(),
              payload = Phm1Json.encodeEnvelope("pair_challenge", pc),
            )
          )
        }
        MessageType.PAIR_CONFIRM -> {
          val conf = Phm1Json.decodeBody<PairConfirmMsg>(Phm1Json.decodeEnvelope(packet.payload))
          assertTrue(conf.userConfirmed)
          assertEquals(challengeNonceHex, conf.challengeNonceHex)
          val pk = trustedPeers[conf.deviceId]!!
          assertTrue(
            SessionCrypto.verifySignatureHex(pk, challengeNonceHex.toByteArray(), conf.signatureHex)
          )
          sendAuthChallenge()
        }
        MessageType.AUTH_RESPONSE -> {
          val resp = Phm1Json.decodeBody<AuthResponseMsg>(Phm1Json.decodeEnvelope(packet.payload))
          val pk = trustedPeers[resp.deviceId]!!
          val authMsg = "$authNonceHex:$serverNonceHex".toByteArray()
          assertTrue(SessionCrypto.verifySignatureHex(pk, authMsg, resp.signatureHex))
        }
        MessageType.SESSION_NEGOTIATE -> {
          val neg =
            Phm1Json.decodeBody<SessionNegotiateMsg>(Phm1Json.decodeEnvelope(decryptWithAad(packet)))
          val accept =
            SessionAcceptMsg(
              negotiatedAudio = neg.desiredAudio,
              targetJitterMs = neg.targetJitterMs,
              activeTransport = neg.preferredTransport,
              sessionId = UUID.randomUUID().toString(),
            )
          val bytes = Phm1Json.encodeEnvelope("session_accept", accept)
          if (rejectSessionAcceptInPlaintext) {
            _incoming.send(
              ProtocolPacket(
                MessageType.SESSION_ACCEPT,
                PhoneMicProtocol.FLAG_CONTROL,
                txSeq.incrementAndGet(),
                payload = bytes,
              )
            )
          } else {
            _incoming.send(encryptWithAad(MessageType.SESSION_ACCEPT, bytes))
          }
        }
        MessageType.HEARTBEAT -> {
          val hb = Phm1Json.decodeBody<HeartbeatMsg>(Phm1Json.decodeEnvelope(decryptWithAad(packet)))
          val ack = HeartbeatAckMsg(hb.sentAtUs, hb.sentAtUs + 100, 2, 0L)
          _incoming.send(
            encryptWithAad(MessageType.HEARTBEAT_ACK, Phm1Json.encodeEnvelope("heartbeat_ack", ack))
          )
        }
        else -> Unit
      }
    }

    private suspend fun sendAuthChallenge() {
      authNonceHex = SessionCrypto.randomHex32()
      _incoming.send(
        ProtocolPacket(
          MessageType.AUTH_CHALLENGE,
          PhoneMicProtocol.FLAG_CONTROL,
          txSeq.incrementAndGet(),
          payload = Phm1Json.encodeEnvelope("auth_challenge", AuthChallengeMsg(authNonceHex)),
        )
      )
    }

    override suspend fun sendAudioPacket(packet: ProtocolPacket) {
      val decrypted = decryptWithAad(packet)
      val frame = AudioPacketPayload.decode(decrypted)
      synchronized(receivedAudioPayloads) {
        receivedAudioPayloads.add(frame.data)
      }
    }

    suspend fun simulateUnexpectedDrop() {
      // Simulate a reader/socket failure without a protocol DISCONNECT packet. ConnectionManager
      // must learn about it from the session state alone.
      openFlag.set(false)
      _sessionState.value = TransportSessionState.Closed("simulated drop", expected = false)
    }

    override suspend fun close() {
      openFlag.set(false)
      _sessionState.value = TransportSessionState.Closed("closed", expected = true)
    }
  }

  @Test
  fun `transport priority selects USB over Wi-Fi and Bluetooth by default`() {
    val usbEp = ReceiverEndpoint("usb-1", "PC USB", TransportType.USB)
    val wifiEp = ReceiverEndpoint("wifi-1", "PC WiFi", TransportType.WIFI, host = "192.168.1.10")
    val btEp = ReceiverEndpoint("bt-1", "PC BT", TransportType.BLUETOOTH, bluetoothAddress = "AA:BB")

    val manager =
      ConnectionManager(
        transports =
          listOf(
            SimulatedTransport(TransportType.USB, TransportSupportStatus.AVAILABLE, listOf(usbEp)),
            SimulatedTransport(TransportType.WIFI, TransportSupportStatus.AVAILABLE, listOf(wifiEp)),
            SimulatedTransport(TransportType.BLUETOOTH, TransportSupportStatus.AVAILABLE, listOf(btEp)),
          ),
        tokenStore = InMemoryPairingTokenStore(),
        settingsRepository = InMemorySettingsRepository(),
        audioEngine = FakeAudioCaptureEngine(),
        diagnostics = InMemoryDiagnosticsRecorder(),
        clientDisplayName = "TestPhone",
      )

    val selected =
      manager.selectEndpointByPriority(
        settings = PhoneMicSettings(transportSelectionMode = TransportSelectionMode.AUTO),
        pairedReceivers = emptyList(),
      )
    assertEquals(TransportType.USB, selected?.transportType)
  }

  @Test
  fun `PHM1 pairing, encrypted audio, and automatic reconnection work end-to-end`() =
    runBlocking {
      val wifiEp =
        ReceiverEndpoint("rx-studio", "Studio PC", TransportType.WIFI, host = "192.168.1.55")
      val wifiTransport =
        SimulatedTransport(TransportType.WIFI, TransportSupportStatus.AVAILABLE, listOf(wifiEp))
      val tokenStore = InMemoryPairingTokenStore()
      val settingsRepo = InMemorySettingsRepository()
      val audioEngine = FakeAudioCaptureEngine()
      val diagnostics = InMemoryDiagnosticsRecorder()

      val manager =
        ConnectionManager(
          transports = listOf(wifiTransport),
          tokenStore = tokenStore,
          settingsRepository = settingsRepo,
          audioEngine = audioEngine,
          diagnostics = diagnostics,
          clientDisplayName = "Pixel Test",
          ioDispatcher = Dispatchers.Default,
        )

      val connectJob = launch { manager.connect(wifiEp) }

      val pairingState =
        withTimeout(3_000) {
          manager.connectionState.first { it is ConnectionState.PairingRequired }
        } as ConnectionState.PairingRequired
      assertEquals(6, pairingState.verificationCode.length)
      val loggedText =
        diagnostics.logs.value.joinToString("\n") { "${it.message} ${it.detail.orEmpty()}" }
      assertTrue("SAS code leaked into logs", !loggedText.contains(pairingState.verificationCode))

      manager.confirmPairing()
      connectJob.join()

      val connectedState =
        withTimeout(3_000) {
          manager.connectionState.first { it is ConnectionState.Connected }
        } as ConnectionState.Connected
      assertTrue(connectedState.encrypted)
      assertEquals(1, tokenStore.pairedReceivers.value.size)

      delay(50)
      val testAudio = byteArrayOf(11, 22, 33, 44, 55)
      audioEngine.emitTestFrame(1L, testAudio)
      delay(150)

      assertEquals(1, wifiTransport.receivedAudioPayloads.size)
      assertArrayEquals(testAudio, wifiTransport.receivedAudioPayloads.first())

      wifiTransport.activeSession?.simulateUnexpectedDrop()
      val reconnected =
        withTimeout(5_000) {
          manager.connectionState.first { it is ConnectionState.Connected }
        } as ConnectionState.Connected
      assertEquals("rx-studio", reconnected.receiver.id)

      manager.disconnect()
      assertTrue(manager.connectionState.value is ConnectionState.Disconnected)
    }

  @Test
  fun `plaintext SESSION_ACCEPT is rejected`() =
    runBlocking {
      val wifiEp =
        ReceiverEndpoint("rx-sec", "Sec PC", TransportType.WIFI, host = "192.168.1.56")
      val wifiTransport =
        SimulatedTransport(TransportType.WIFI, TransportSupportStatus.AVAILABLE, listOf(wifiEp))
      val tokenStore = InMemoryPairingTokenStore()
      val settingsRepo = InMemorySettingsRepository()
      settingsRepo.updateTransportSettings { it.copy(autoReconnect = false) }
      wifiTransport.nextSessionPlaintextSessionAccept = true

      val manager =
        ConnectionManager(
          transports = listOf(wifiTransport),
          tokenStore = tokenStore,
          settingsRepository = settingsRepo,
          audioEngine = FakeAudioCaptureEngine(),
          diagnostics = InMemoryDiagnosticsRecorder(),
          clientDisplayName = "Pixel Sec",
          ioDispatcher = Dispatchers.Default,
        )

      val connectJob = launch { manager.connect(wifiEp) }
      withTimeout(3_000) { manager.connectionState.first { it is ConnectionState.PairingRequired } }
      manager.confirmPairing()
      connectJob.join()
      assertTrue(
        "Plaintext SESSION_ACCEPT must fail handshake",
        manager.connectionState.value !is ConnectionState.Connected,
      )
    }
}
