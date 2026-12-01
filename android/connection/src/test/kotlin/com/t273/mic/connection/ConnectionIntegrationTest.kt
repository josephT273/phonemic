package com.t273.mic.connection

import com.t273.mic.audio.AudioBufferSnapshot
import com.t273.mic.audio.AudioCaptureEngine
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
import com.t273.mic.protocol.AudioFramePayload
import com.t273.mic.protocol.AuthProofPayload
import com.t273.mic.protocol.AuthResultPayload
import com.t273.mic.protocol.HelloAckPayload
import com.t273.mic.protocol.HelloPayload
import com.t273.mic.protocol.PacketType
import com.t273.mic.protocol.PairRequestPayload
import com.t273.mic.protocol.PairResponsePayload
import com.t273.mic.protocol.PingPayload
import com.t273.mic.protocol.PongPayload
import com.t273.mic.protocol.ProtocolPacket
import com.t273.mic.security.InMemoryPairingTokenStore
import com.t273.mic.security.SessionCrypto
import com.t273.mic.settings.InMemorySettingsRepository
import com.t273.mic.settings.PhoneMicSettings
import com.t273.mic.transport.AudioTransport
import com.t273.mic.transport.TransportSession
import java.util.concurrent.atomic.AtomicBoolean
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

/**
 * Integration tests using a SimulatedPhoneMicReceiver that speaks the full PMIC v1 binary
 * protocol, ECDH key exchange, pairing token issuance, HMAC challenge-response, AES-GCM audio
 * frame decryption, PING/PONG RTT, and session drop/reconnection.
 */
class ConnectionIntegrationTest {

  private class FakeAudioCaptureEngine : AudioCaptureEngine {
    private val _levelMetrics = MutableStateFlow(AudioLevelMetrics.SILENT)
    override val levelMetrics: StateFlow<AudioLevelMetrics> = _levelMetrics.asStateFlow()

    private val _encodedFrames = MutableSharedFlow<EncodedAudioFrame>(extraBufferCapacity = 16)
    override val encodedFrames: Flow<EncodedAudioFrame> = _encodedFrames.asSharedFlow()

    private val _bufferSnapshot = MutableStateFlow(AudioBufferSnapshot())
    override val bufferSnapshot: StateFlow<AudioBufferSnapshot> = _bufferSnapshot.asStateFlow()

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
    var nextSessionPlaintextAuth = false
    private val issuedTokens = mutableMapOf<String, ByteArray>()

    override fun refreshCapability() = Unit

    override suspend fun startDiscovery() = Unit

    override suspend fun stopDiscovery() = Unit

    override suspend fun connect(endpoint: ReceiverEndpoint): TransportSession {
      val session =
        SimulatedSession(type, endpoint, issuedTokens, receivedAudioPayloads).apply {
          rejectAuthInPlaintext = nextSessionPlaintextAuth
        }
      activeSession = session
      return session
    }
  }

  private class SimulatedSession(
    override val transportType: TransportType,
    override val endpoint: ReceiverEndpoint,
    private val issuedTokens: MutableMap<String, ByteArray>,
    private val receivedAudioPayloads: MutableList<ByteArray>,
  ) : TransportSession {
    private val openFlag = AtomicBoolean(true)
    override val isOpen: Boolean
      get() = openFlag.get()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _incoming = kotlinx.coroutines.channels.Channel<ProtocolPacket>(
      kotlinx.coroutines.channels.Channel.UNLIMITED
    )
    override val incomingPackets: Flow<ProtocolPacket> =
      kotlinx.coroutines.flow.flow {
        for (pkt in _incoming) {
          emit(pkt)
        }
      }

    private val serverKeyPair = SessionCrypto.generateEphemeralKeyPair()
    private val serverNonce = SessionCrypto.randomBytes(16)
    private var clientNonce: ByteArray = ByteArray(0)
    private var cipher: SessionCrypto.SessionCipher? = null
    private var clientId: String = ""

    private fun encryptWithAad(type: PacketType, sequence: Long, plaintext: ByteArray): ProtocolPacket {
      val flags = com.t273.mic.protocol.PhoneMicProtocol.FLAG_ENCRYPTED
      val aad =
        ProtocolPacket(type, flags, sequence, ByteArray(plaintext.size + 16)).encodeHeader()
      val ct = cipher!!.encrypt(sequence, plaintext, aad)
      return ProtocolPacket(type, flags, sequence, ct)
    }

    private fun decryptWithAad(packet: ProtocolPacket): ByteArray {
      assertTrue("Expected encrypted ${packet.type}", packet.isEncrypted)
      return cipher!!.decrypt(packet.sequence, packet.payload, packet.encodeHeader())
    }

    var rejectAuthInPlaintext = false

    override suspend fun sendControlPacket(packet: ProtocolPacket) {
      when (packet.type) {
        PacketType.HELLO -> {
          val hello = HelloPayload.decode(packet.payload)
          clientId = hello.clientId
          clientNonce = hello.clientNonce
          val shared =
            SessionCrypto.computeSharedSecret(serverKeyPair.private, hello.clientPublicKeyDer)
          cipher = SessionCrypto.deriveSessionKey(shared, clientNonce, serverNonce)

          val needsPair = !issuedTokens.containsKey(clientId)
          val ack =
            HelloAckPayload(
              receiverId = endpoint.id,
              receiverName = endpoint.name,
              acceptedCodec = AudioCodec.OPUS,
              acceptedSampleRateHz = hello.sampleRateHz,
              pairingRequired = needsPair,
              udpAudioPort = 0,
              receiverPublicKeyDer = serverKeyPair.public.encoded,
              receiverNonce = serverNonce,
            )
          _incoming.send(ProtocolPacket(PacketType.HELLO_ACK, 0, 1, ack.encode()))
        }
        PacketType.PAIR_REQUEST -> {
          PairRequestPayload.decode(decryptWithAad(packet))
          val token = SessionCrypto.generatePairingToken()
          issuedTokens[clientId] = token
          val resp = PairResponsePayload(accepted = true, pairingToken = token).encode()
          _incoming.send(encryptWithAad(PacketType.PAIR_RESPONSE, 2L, resp))
        }
        PacketType.AUTH_PROOF -> {
          val auth = AuthProofPayload.decode(decryptWithAad(packet))
          val expectedToken = issuedTokens[auth.clientId]
          val ok =
            expectedToken != null &&
              SessionCrypto.verifyAuthProof(
                expectedToken,
                auth.clientId,
                clientNonce,
                serverNonce,
                auth.hmacProof,
              )
          val authBody = AuthResultPayload(ok).encode()
          if (rejectAuthInPlaintext) {
            _incoming.send(ProtocolPacket(PacketType.AUTH_RESULT, 0, 3L, authBody))
          } else {
            _incoming.send(encryptWithAad(PacketType.AUTH_RESULT, 3L, authBody))
          }
        }
        PacketType.PING -> {
          val ping = PingPayload.decode(decryptWithAad(packet))
          val pong = PongPayload(ping.pingId, ping.clientTimestampMicros, 1, 0L)
          _incoming.send(encryptWithAad(PacketType.PONG, 4L, pong.encode()))
        }
        else -> Unit
      }
    }

    override suspend fun sendAudioPacket(packet: ProtocolPacket) {
      val decrypted = decryptWithAad(packet)
      val frame = AudioFramePayload.decode(decrypted)
      synchronized(receivedAudioPayloads) {
        receivedAudioPayloads.add(frame.audioBytes)
      }
    }

    suspend fun simulateUnexpectedDrop() {
      openFlag.set(false)
      _incoming.send(encryptWithAad(PacketType.BYE, 99L, ByteArray(0)))
    }

    override suspend fun close() {
      openFlag.set(false)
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
  fun `full pairing encrypted streaming and automatic reconnection against simulated receiver`() =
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
      // SEC-07: SAS verification code must never be written to diagnostics logs
      val loggedText = diagnostics.logs.value.joinToString("\n") { "${it.message} ${it.detail.orEmpty()}" }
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

      // Simulate unexpected drop and verify automatic reconnection via saved HMAC token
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
  fun `plaintext AUTH_RESULT is rejected during reconnect`() =
    runBlocking {
      val wifiEp =
        ReceiverEndpoint("rx-sec", "Sec PC", TransportType.WIFI, host = "192.168.1.56")
      val wifiTransport =
        SimulatedTransport(TransportType.WIFI, TransportSupportStatus.AVAILABLE, listOf(wifiEp))
      val tokenStore = InMemoryPairingTokenStore()
      val settingsRepo = InMemorySettingsRepository()
      val diagnostics = InMemoryDiagnosticsRecorder()

      val manager =
        ConnectionManager(
          transports = listOf(wifiTransport),
          tokenStore = tokenStore,
          settingsRepository = settingsRepo,
          audioEngine = FakeAudioCaptureEngine(),
          diagnostics = diagnostics,
          clientDisplayName = "Pixel Sec",
          ioDispatcher = Dispatchers.Default,
        )

      // Pair once legitimately
      val pairJob = launch { manager.connect(wifiEp) }
      withTimeout(3_000) { manager.connectionState.first { it is ConnectionState.PairingRequired } }
      manager.confirmPairing()
      pairJob.join()
      withTimeout(3_000) { manager.connectionState.first { it is ConnectionState.Connected } }
      manager.disconnect()

      // Now inject plaintext AUTH_RESULT on reconnect
      settingsRepo.updateTransportSettings { it.copy(autoReconnect = false) }
      wifiTransport.nextSessionPlaintextAuth = true
      val ok = manager.connect(wifiEp)
      assertTrue("Plaintext AUTH_RESULT must fail handshake", !ok)
    }
}
