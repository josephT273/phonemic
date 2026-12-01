package com.t273.mic.protocol

import com.t273.mic.core.model.AudioCodec
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

object PhoneMicProtocol {
  val MAGIC: ByteArray = byteArrayOf(0x50, 0x48, 0x4D, 0x31) // "PHM1"
  const val VERSION_MAJOR: Int = 1
  const val VERSION_MINOR: Int = 0
  const val HEADER_SIZE: Int = 30
  const val MAX_PAYLOAD_BYTES: Int = 65_536
  const val ANDROID_APP_ID: String = "com.t273.mic"
  const val DEFAULT_PORT: Int = 47700
  const val DISCOVERY_PORT: Int = 47701

  const val FLAG_ENCRYPTED: Int = 0x01
  const val FLAG_CONTROL: Int = 0x02
  const val FLAG_AUDIO: Int = 0x04
}

enum class MessageType(val code: Byte) {
  DISCOVERY_BEACON(0x01),
  DISCOVERY_RESPONSE(0x02),
  CLIENT_HELLO(0x10),
  SERVER_HELLO(0x11),
  PAIR_REQUEST(0x12),
  PAIR_CHALLENGE(0x13),
  PAIR_CONFIRM(0x14),
  PAIR_REJECT(0x15),
  AUTH_CHALLENGE(0x16),
  AUTH_RESPONSE(0x17),
  SESSION_NEGOTIATE(0x20),
  SESSION_ACCEPT(0x21),
  TRANSPORT_SWITCH(0x22),
  TRANSPORT_ACK(0x23),
  AUDIO_FRAME(0x30),
  HEARTBEAT(0x40),
  HEARTBEAT_ACK(0x41),
  MUTE_STATE(0x42),
  ERROR_REPORT(0x50),
  DISCONNECT(0x60);

  companion object {
    fun fromCode(code: Byte): MessageType =
      entries.firstOrNull { it.code == code }
        ?: throw ProtocolException("Unknown message type: 0x${code.toUByte().toString(16)}")
  }
}

class ProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class FrameHeader(
  val versionMajor: Int = PhoneMicProtocol.VERSION_MAJOR,
  val versionMinor: Int = PhoneMicProtocol.VERSION_MINOR,
  val flags: Int,
  val type: MessageType,
  val sequence: Long,
  val timestampUs: Long,
  val payloadLength: Int,
) {
  fun encode(): ByteArray {
    if (payloadLength < 0 || payloadLength > PhoneMicProtocol.MAX_PAYLOAD_BYTES) {
      throw ProtocolException("Payload size $payloadLength out of bounds")
    }
    return ByteBuffer.allocate(PhoneMicProtocol.HEADER_SIZE)
      .order(ByteOrder.BIG_ENDIAN)
      .put(PhoneMicProtocol.MAGIC)
      .putShort(versionMajor.toShort())
      .putShort(versionMinor.toShort())
      .put(flags.toByte())
      .put(type.code)
      .putLong(sequence)
      .putLong(timestampUs)
      .putInt(payloadLength)
      .array()
  }

  companion object {
    fun decode(headerBytes: ByteArray): FrameHeader {
      if (headerBytes.size < PhoneMicProtocol.HEADER_SIZE) {
        throw ProtocolException(
          "Truncated header: expected ${PhoneMicProtocol.HEADER_SIZE}, got ${headerBytes.size}"
        )
      }
      for (i in 0 until 4) {
        if (headerBytes[i] != PhoneMicProtocol.MAGIC[i]) {
          throw ProtocolException("Invalid PHM1 protocol magic")
        }
      }
      val buf = ByteBuffer.wrap(headerBytes, 4, PhoneMicProtocol.HEADER_SIZE - 4)
        .order(ByteOrder.BIG_ENDIAN)
      val major = buf.short.toInt() and 0xFFFF
      val minor = buf.short.toInt() and 0xFFFF
      if (major != PhoneMicProtocol.VERSION_MAJOR) {
        throw ProtocolException("Unsupported protocol version: $major.$minor")
      }
      val flags = buf.get().toInt() and 0xFF
      val type = MessageType.fromCode(buf.get())
      val sequence = buf.long
      val timestampUs = buf.long
      val payloadLength = buf.int
      if (payloadLength < 0 || payloadLength > PhoneMicProtocol.MAX_PAYLOAD_BYTES) {
        throw ProtocolException("Invalid payload length: $payloadLength")
      }
      return FrameHeader(
        versionMajor = major,
        versionMinor = minor,
        flags = flags,
        type = type,
        sequence = sequence,
        timestampUs = timestampUs,
        payloadLength = payloadLength,
      )
    }
  }
}

data class ProtocolPacket(
  val type: MessageType,
  val flags: Int,
  val sequence: Long,
  val payload: ByteArray,
  val timestampUs: Long = 0L,
  val versionMajor: Int = PhoneMicProtocol.VERSION_MAJOR,
  val versionMinor: Int = PhoneMicProtocol.VERSION_MINOR,
) {
  val isEncrypted: Boolean
    get() = (flags and PhoneMicProtocol.FLAG_ENCRYPTED) != 0

  fun header(): FrameHeader =
    FrameHeader(
      versionMajor = versionMajor,
      versionMinor = versionMinor,
      flags = flags,
      type = type,
      sequence = sequence,
      timestampUs = timestampUs,
      payloadLength = payload.size,
    )

  fun encodeHeader(): ByteArray = header().encode()

  fun encodeFrame(): ByteArray {
    val hdr = encodeHeader()
    return ByteArray(hdr.size + payload.size).apply {
      System.arraycopy(hdr, 0, this, 0, hdr.size)
      System.arraycopy(payload, 0, this, hdr.size, payload.size)
    }
  }

  fun writeToStream(output: OutputStream) {
    output.write(encodeFrame())
    output.flush()
  }

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is ProtocolPacket) return false
    return type == other.type &&
      flags == other.flags &&
      sequence == other.sequence &&
      timestampUs == other.timestampUs &&
      versionMajor == other.versionMajor &&
      versionMinor == other.versionMinor &&
      payload.contentEquals(other.payload)
  }

  override fun hashCode(): Int {
    var result = type.hashCode()
    result = 31 * result + flags
    result = 31 * result + sequence.hashCode()
    result = 31 * result + timestampUs.hashCode()
    result = 31 * result + payload.contentHashCode()
    return result
  }

  companion object {
    fun writeToStream(output: OutputStream, packet: ProtocolPacket) {
      packet.writeToStream(output)
    }

    fun decodeFrame(bytes: ByteArray): ProtocolPacket {
      val hdr = FrameHeader.decode(bytes)
      val total = PhoneMicProtocol.HEADER_SIZE + hdr.payloadLength
      if (bytes.size < total) {
        throw ProtocolException("Truncated frame: expected $total bytes, got ${bytes.size}")
      }
      val payload = bytes.copyOfRange(PhoneMicProtocol.HEADER_SIZE, total)
      return ProtocolPacket(
        type = hdr.type,
        flags = hdr.flags,
        sequence = hdr.sequence,
        payload = payload,
        timestampUs = hdr.timestampUs,
        versionMajor = hdr.versionMajor,
        versionMinor = hdr.versionMinor,
      )
    }

    fun readFromStream(input: InputStream): ProtocolPacket {
      val headerBytes = readFully(input, PhoneMicProtocol.HEADER_SIZE)
      val hdr = FrameHeader.decode(headerBytes)
      val payload =
        if (hdr.payloadLength == 0) ByteArray(0) else readFully(input, hdr.payloadLength)
      return ProtocolPacket(
        type = hdr.type,
        flags = hdr.flags,
        sequence = hdr.sequence,
        payload = payload,
        timestampUs = hdr.timestampUs,
        versionMajor = hdr.versionMajor,
        versionMinor = hdr.versionMinor,
      )
    }

    private fun readFully(input: InputStream, count: Int): ByteArray {
      val out = ByteArray(count)
      var offset = 0
      while (offset < count) {
        val read = input.read(out, offset, count - offset)
        if (read < 0) throw EOFException("Unexpected end of PHM1 stream")
        offset += read
      }
      return out
    }
  }
}

data class AudioPacketPayload(
  val dtxSilence: Boolean = false,
  val hasFec: Boolean = false,
  val senderMuted: Boolean = false,
  val codec: AudioCodec,
  val sampleRateHz: Int,
  val channels: Int,
  val frameSamplesPerChannel: Int,
  val data: ByteArray,
) {
  fun encode(): ByteArray {
    var flags = 0
    if (dtxSilence) flags = flags or 0x01
    if (hasFec) flags = flags or 0x02
    if (senderMuted) flags = flags or 0x04
    val codecByte: Byte =
      when (codec) {
        AudioCodec.OPUS -> 0
        AudioCodec.PCM_16 -> 1
      }
    val srKhz = (sampleRateHz / 1000).coerceIn(1, 255)
    return ByteBuffer.allocate(SUBHEADER_LEN + data.size)
      .order(ByteOrder.BIG_ENDIAN)
      .put(flags.toByte())
      .put(codecByte)
      .put(srKhz.toByte())
      .put(channels.toByte())
      .putShort(frameSamplesPerChannel.toShort())
      .put(data)
      .array()
  }

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is AudioPacketPayload) return false
    return dtxSilence == other.dtxSilence &&
      hasFec == other.hasFec &&
      senderMuted == other.senderMuted &&
      codec == other.codec &&
      sampleRateHz == other.sampleRateHz &&
      channels == other.channels &&
      frameSamplesPerChannel == other.frameSamplesPerChannel &&
      data.contentEquals(other.data)
  }

  override fun hashCode(): Int {
    var result = codec.hashCode()
    result = 31 * result + sampleRateHz
    result = 31 * result + channels
    result = 31 * result + frameSamplesPerChannel
    result = 31 * result + data.contentHashCode()
    return result
  }

  companion object {
    const val SUBHEADER_LEN = 6

    fun decode(bytes: ByteArray): AudioPacketPayload {
      if (bytes.size < SUBHEADER_LEN) {
        throw ProtocolException("AudioPacketPayload too short: ${bytes.size}")
      }
      val flags = bytes[0].toInt() and 0xFF
      val codec =
        when (val code = bytes[1].toInt() and 0xFF) {
          0 -> AudioCodec.OPUS
          1 -> AudioCodec.PCM_16
          else -> throw ProtocolException("Unknown PHM1 audio codec: $code")
        }
      val srKhz = bytes[2].toInt() and 0xFF
      val sampleRateHz = if (srKhz == 44) 44_100 else srKhz * 1000
      val channels = bytes[3].toInt() and 0xFF
      if (channels == 0 || channels > 2 || sampleRateHz == 0) {
        throw ProtocolException("Invalid PHM1 audio params: sr=$sampleRateHz, ch=$channels")
      }
      val frameSamples =
        ((bytes[4].toInt() and 0xFF) shl 8) or (bytes[5].toInt() and 0xFF)
      val data = bytes.copyOfRange(SUBHEADER_LEN, bytes.size)
      return AudioPacketPayload(
        dtxSilence = (flags and 0x01) != 0,
        hasFec = (flags and 0x02) != 0,
        senderMuted = (flags and 0x04) != 0,
        codec = codec,
        sampleRateHz = sampleRateHz,
        channels = channels,
        frameSamplesPerChannel = frameSamples,
        data = data,
      )
    }
  }
}

@Serializable
data class Phm1Version(val major: Int = 1, val minor: Int = 0)

@Serializable
data class Phm1AudioFormatSpec(
  val codec: String = "opus",
  @SerialName("sample_rate_hz") val sampleRateHz: Int = 48_000,
  val channels: Int = 1,
  @SerialName("frame_duration_ms") val frameDurationMs: Int = 20,
  @SerialName("bitrate_bps") val bitrateBps: Int = 48_000,
  @SerialName("inband_fec") val inbandFec: Boolean = true,
  val dtx: Boolean = false,
)

@Serializable
data class ControlEnvelope(val type: String, val body: JsonElement)

@Serializable
data class DiscoveryBeaconMsg(
  val version: Phm1Version = Phm1Version(),
  @SerialName("device_id") val deviceId: String,
  @SerialName("device_name") val deviceName: String,
  @SerialName("app_id") val appId: String = PhoneMicProtocol.ANDROID_APP_ID,
  @SerialName("listen_port") val listenPort: Int = PhoneMicProtocol.DEFAULT_PORT,
  @SerialName("supported_transports") val supportedTransports: List<String> = listOf("wifi"),
  @SerialName("identity_pubkey_hex") val identityPubkeyHex: String,
)

@Serializable
data class DiscoveryResponseMsg(
  val version: Phm1Version = Phm1Version(),
  @SerialName("receiver_id") val receiverId: String,
  @SerialName("receiver_name") val receiverName: String,
  @SerialName("os_family") val osFamily: String,
  @SerialName("listen_port") val listenPort: Int,
  @SerialName("supported_transports") val supportedTransports: List<String>,
  @SerialName("identity_pubkey_hex") val identityPubkeyHex: String,
  @SerialName("requires_pairing") val requiresPairing: Boolean = true,
)

@Serializable
data class ClientHelloMsg(
  val version: Phm1Version = Phm1Version(),
  @SerialName("device_id") val deviceId: String,
  @SerialName("device_name") val deviceName: String,
  @SerialName("app_id") val appId: String = PhoneMicProtocol.ANDROID_APP_ID,
  val transport: String,
  @SerialName("identity_pubkey_hex") val identityPubkeyHex: String,
  @SerialName("ephemeral_x25519_hex") val ephemeralX25519Hex: String,
  @SerialName("client_nonce_hex") val clientNonceHex: String,
)

@Serializable
data class ServerHelloMsg(
  val version: Phm1Version = Phm1Version(),
  @SerialName("receiver_id") val receiverId: String,
  @SerialName("receiver_name") val receiverName: String,
  @SerialName("os_family") val osFamily: String,
  val transport: String,
  @SerialName("identity_pubkey_hex") val identityPubkeyHex: String,
  @SerialName("ephemeral_x25519_hex") val ephemeralX25519Hex: String,
  @SerialName("server_nonce_hex") val serverNonceHex: String,
  val paired: Boolean,
)

@Serializable
data class PairRequestMsg(
  @SerialName("device_id") val deviceId: String,
  @SerialName("device_name") val deviceName: String,
  @SerialName("identity_pubkey_hex") val identityPubkeyHex: String,
  @SerialName("signature_hex") val signatureHex: String,
)

@Serializable
data class PairChallengeMsg(
  @SerialName("challenge_nonce_hex") val challengeNonceHex: String,
  @SerialName("sas_code") val sasCode: String,
  @SerialName("expires_in_secs") val expiresInSecs: Long,
)

@Serializable
data class PairConfirmMsg(
  @SerialName("device_id") val deviceId: String,
  @SerialName("challenge_nonce_hex") val challengeNonceHex: String,
  @SerialName("signature_hex") val signatureHex: String,
  @SerialName("user_confirmed") val userConfirmed: Boolean,
)

@Serializable
data class PairRejectMsg(val reason: String)

@Serializable
data class AuthChallengeMsg(@SerialName("challenge_nonce_hex") val challengeNonceHex: String)

@Serializable
data class AuthResponseMsg(
  @SerialName("device_id") val deviceId: String,
  @SerialName("signature_hex") val signatureHex: String,
)

@Serializable
data class SessionNegotiateMsg(
  @SerialName("desired_audio") val desiredAudio: Phm1AudioFormatSpec,
  @SerialName("target_jitter_ms") val targetJitterMs: Int = 20,
  @SerialName("preferred_transport") val preferredTransport: String = "wifi",
)

@Serializable
data class SessionAcceptMsg(
  @SerialName("negotiated_audio") val negotiatedAudio: Phm1AudioFormatSpec,
  @SerialName("target_jitter_ms") val targetJitterMs: Int,
  @SerialName("active_transport") val activeTransport: String,
  @SerialName("session_id") val sessionId: String,
)

@Serializable
data class HeartbeatMsg(
  @SerialName("sent_at_us") val sentAtUs: Long,
  @SerialName("buffer_fill_ms") val bufferFillMs: Int,
  @SerialName("packets_received") val packetsReceived: Long,
  @SerialName("packets_lost") val packetsLost: Long,
)

@Serializable
data class HeartbeatAckMsg(
  @SerialName("echoed_sent_at_us") val echoedSentAtUs: Long,
  @SerialName("receiver_time_us") val receiverTimeUs: Long,
  @SerialName("jitter_ms") val jitterMs: Int,
  val underruns: Long,
)

@Serializable
data class MuteStateMsg(val muted: Boolean, val initiator: String = "android")

@Serializable
data class ErrorReportMsg(val code: Int, val message: String, val fatal: Boolean)

@Serializable
data class DisconnectNoticeMsg(val reason: String)

object Phm1Json {
  val json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
  }

  inline fun <reified T> encodeEnvelope(typeName: String, body: T): ByteArray {
    val env = ControlEnvelope(type = typeName, body = json.encodeToJsonElement(body))
    return json.encodeToString(env).toByteArray(Charsets.UTF_8)
  }

  fun decodeEnvelope(bytes: ByteArray): ControlEnvelope =
    json.decodeFromString<ControlEnvelope>(bytes.toString(Charsets.UTF_8))

  inline fun <reified T> decodeBody(envelope: ControlEnvelope): T =
    json.decodeFromJsonElement<T>(envelope.body)
}
