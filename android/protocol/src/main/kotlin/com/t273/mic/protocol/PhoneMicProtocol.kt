package com.t273.mic.protocol

import com.t273.mic.core.model.AudioCodec
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

object PhoneMicProtocol {
  val MAGIC: ByteArray = byteArrayOf(0x50, 0x4D, 0x49, 0x43) // "PMIC"
  const val VERSION: Byte = 1
  const val HEADER_SIZE: Int = 16
  const val MAX_PAYLOAD_BYTES: Int = 65_536

  const val FLAG_ENCRYPTED: Int = 0x0001
  const val FLAG_MUTED: Int = 0x0002
  const val FLAG_CODEC_OPUS: Int = 0x0004
  const val FLAG_CODEC_PCM16: Int = 0x0008
}

enum class PacketType(val code: Byte) {
  HELLO(0x01),
  HELLO_ACK(0x02),
  PAIR_REQUEST(0x03),
  PAIR_RESPONSE(0x04),
  AUTH_PROOF(0x05),
  AUTH_RESULT(0x06),
  AUDIO_FRAME(0x10),
  PING(0x11),
  PONG(0x12),
  CONTROL(0x13),
  BYE(0x14);

  companion object {
    fun fromCode(code: Byte): PacketType =
      entries.firstOrNull { it.code == code }
        ?: throw ProtocolException("Unknown packet type: 0x${code.toUByte().toString(16)}")
  }
}

class ProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class ProtocolPacket(
  val type: PacketType,
  val flags: Int,
  val sequence: Long,
  val payload: ByteArray,
  val version: Byte = PhoneMicProtocol.VERSION,
) {
  val isEncrypted: Boolean
    get() = (flags and PhoneMicProtocol.FLAG_ENCRYPTED) != 0

  val isMuted: Boolean
    get() = (flags and PhoneMicProtocol.FLAG_MUTED) != 0

  fun encodeHeader(): ByteArray {
    require(payload.size <= PhoneMicProtocol.MAX_PAYLOAD_BYTES) {
      "Payload size ${payload.size} exceeds max ${PhoneMicProtocol.MAX_PAYLOAD_BYTES}"
    }
    val buf = ByteBuffer.allocate(PhoneMicProtocol.HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
    buf.put(PhoneMicProtocol.MAGIC)
    buf.put(version)
    buf.put(type.code)
    buf.putShort((flags and 0xFFFF).toShort())
    buf.putInt(sequence.toInt())
    buf.putInt(payload.size)
    return buf.array()
  }

  fun encode(): ByteArray {
    val header = encodeHeader()
    val out = ByteArray(header.size + payload.size)
    System.arraycopy(header, 0, out, 0, header.size)
    System.arraycopy(payload, 0, out, header.size, payload.size)
    return out
  }

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is ProtocolPacket) return false
    return type == other.type &&
      flags == other.flags &&
      sequence == other.sequence &&
      version == other.version &&
      payload.contentEquals(other.payload)
  }

  override fun hashCode(): Int {
    var result = type.hashCode()
    result = 31 * result + flags
    result = 31 * result + sequence.hashCode()
    result = 31 * result + payload.contentHashCode()
    result = 31 * result + version
    return result
  }

  companion object {
    fun decodeHeader(headerBytes: ByteArray): ParsedHeader {
      if (headerBytes.size != PhoneMicProtocol.HEADER_SIZE) {
        throw ProtocolException("Invalid header length: ${headerBytes.size}")
      }
      for (i in PhoneMicProtocol.MAGIC.indices) {
        if (headerBytes[i] != PhoneMicProtocol.MAGIC[i]) {
          throw ProtocolException("Invalid magic header")
        }
      }
      val buf = ByteBuffer.wrap(headerBytes).order(ByteOrder.BIG_ENDIAN)
      buf.position(4)
      val version = buf.get()
      if (version != PhoneMicProtocol.VERSION) {
        throw ProtocolException("Unsupported protocol version: $version")
      }
      val type = PacketType.fromCode(buf.get())
      val flags = buf.short.toInt() and 0xFFFF
      val sequence = buf.int.toLong() and 0xFFFF_FFFFL
      val payloadLength = buf.int
      if (payloadLength < 0 || payloadLength > PhoneMicProtocol.MAX_PAYLOAD_BYTES) {
        throw ProtocolException("Invalid payload length: $payloadLength")
      }
      return ParsedHeader(version, type, flags, sequence, payloadLength)
    }

    fun decode(rawBytes: ByteArray): ProtocolPacket {
      if (rawBytes.size < PhoneMicProtocol.HEADER_SIZE) {
        throw ProtocolException("Packet too short: ${rawBytes.size}")
      }
      val header = decodeHeader(rawBytes.copyOfRange(0, PhoneMicProtocol.HEADER_SIZE))
      val expectedSize = PhoneMicProtocol.HEADER_SIZE + header.payloadLength
      if (rawBytes.size < expectedSize) {
        throw ProtocolException("Truncated packet: expected $expectedSize, got ${rawBytes.size}")
      }
      val payload = rawBytes.copyOfRange(PhoneMicProtocol.HEADER_SIZE, expectedSize)
      return ProtocolPacket(
        type = header.type,
        flags = header.flags,
        sequence = header.sequence,
        payload = payload,
        version = header.version,
      )
    }

    fun readFromStream(input: InputStream): ProtocolPacket {
      val headerBytes = ByteArray(PhoneMicProtocol.HEADER_SIZE)
      readFully(input, headerBytes)
      val header = decodeHeader(headerBytes)
      val payload = ByteArray(header.payloadLength)
      if (header.payloadLength > 0) {
        readFully(input, payload)
      }
      return ProtocolPacket(
        type = header.type,
        flags = header.flags,
        sequence = header.sequence,
        payload = payload,
        version = header.version,
      )
    }

    fun writeToStream(output: OutputStream, packet: ProtocolPacket) {
      output.write(packet.encode())
      output.flush()
    }

    private fun readFully(input: InputStream, target: ByteArray) {
      var offset = 0
      while (offset < target.size) {
        val read = input.read(target, offset, target.size - offset)
        if (read < 0) {
          throw EOFException("Stream closed while reading packet")
        }
        offset += read
      }
    }
  }
}

data class ParsedHeader(
  val version: Byte,
  val type: PacketType,
  val flags: Int,
  val sequence: Long,
  val payloadLength: Int,
)

data class HelloPayload(
  val clientId: String,
  val clientName: String,
  val sampleRateHz: Int,
  val channelCount: Int,
  val frameDurationMs: Int,
  val bitrateBps: Int,
  val preferredCodec: AudioCodec,
  val supportedCodecs: List<AudioCodec>,
  val clientPublicKeyDer: ByteArray,
  val clientNonce: ByteArray,
) {
  fun encode(): ByteArray {
    val idBytes = clientId.toByteArray(StandardCharsets.UTF_8)
    val nameBytes = clientName.toByteArray(StandardCharsets.UTF_8)
    val codecMask =
      supportedCodecs.fold(0) { acc, codec ->
        acc or (1 shl codec.wireCode.toInt())
      }
    val size =
      2 + idBytes.size +
        2 + nameBytes.size +
        4 + 1 + 1 + 4 + 1 + 1 +
        2 + clientPublicKeyDer.size +
        2 + clientNonce.size
    val buf = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN)
    putLengthPrefixedBytes(buf, idBytes)
    putLengthPrefixedBytes(buf, nameBytes)
    buf.putInt(sampleRateHz)
    buf.put(channelCount.toByte())
    buf.put(frameDurationMs.toByte())
    buf.putInt(bitrateBps)
    buf.put(preferredCodec.wireCode)
    buf.put(codecMask.toByte())
    putLengthPrefixedBytes(buf, clientPublicKeyDer)
    putLengthPrefixedBytes(buf, clientNonce)
    return buf.array()
  }

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is HelloPayload) return false
    return clientId == other.clientId &&
      clientName == other.clientName &&
      sampleRateHz == other.sampleRateHz &&
      channelCount == other.channelCount &&
      frameDurationMs == other.frameDurationMs &&
      bitrateBps == other.bitrateBps &&
      preferredCodec == other.preferredCodec &&
      supportedCodecs == other.supportedCodecs &&
      clientPublicKeyDer.contentEquals(other.clientPublicKeyDer) &&
      clientNonce.contentEquals(other.clientNonce)
  }

  override fun hashCode(): Int {
    var result = clientId.hashCode()
    result = 31 * result + clientName.hashCode()
    result = 31 * result + sampleRateHz
    result = 31 * result + clientPublicKeyDer.contentHashCode()
    return result
  }

  companion object {
    fun decode(bytes: ByteArray): HelloPayload {
      val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
      val clientId = String(readLengthPrefixedBytes(buf), StandardCharsets.UTF_8)
      val clientName = String(readLengthPrefixedBytes(buf), StandardCharsets.UTF_8)
      val sampleRateHz = buf.int
      val channelCount = buf.get().toInt() and 0xFF
      val frameDurationMs = buf.get().toInt() and 0xFF
      val bitrateBps = buf.int
      val preferredCodecByte = buf.get()
      val preferredCodec =
        AudioCodec.entries.firstOrNull { it.wireCode == preferredCodecByte }
          ?: throw ProtocolException("Unknown preferred codec: $preferredCodecByte")
      val codecMask = buf.get().toInt() and 0xFF
      val supported =
        AudioCodec.entries.filter { (codecMask and (1 shl it.wireCode.toInt())) != 0 }
      val pubKey = readLengthPrefixedBytes(buf)
      val nonce = readLengthPrefixedBytes(buf)
      return HelloPayload(
        clientId = clientId,
        clientName = clientName,
        sampleRateHz = sampleRateHz,
        channelCount = channelCount,
        frameDurationMs = frameDurationMs,
        bitrateBps = bitrateBps,
        preferredCodec = preferredCodec,
        supportedCodecs = supported,
        clientPublicKeyDer = pubKey,
        clientNonce = nonce,
      )
    }
  }
}

data class HelloAckPayload(
  val receiverId: String,
  val receiverName: String,
  val acceptedCodec: AudioCodec,
  val acceptedSampleRateHz: Int,
  val pairingRequired: Boolean,
  val udpAudioPort: Int,
  val receiverPublicKeyDer: ByteArray,
  val receiverNonce: ByteArray,
) {
  fun encode(): ByteArray {
    val idBytes = receiverId.toByteArray(StandardCharsets.UTF_8)
    val nameBytes = receiverName.toByteArray(StandardCharsets.UTF_8)
    val size =
      2 + idBytes.size +
        2 + nameBytes.size +
        1 + 4 + 1 + 4 +
        2 + receiverPublicKeyDer.size +
        2 + receiverNonce.size
    val buf = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN)
    putLengthPrefixedBytes(buf, idBytes)
    putLengthPrefixedBytes(buf, nameBytes)
    buf.put(acceptedCodec.wireCode)
    buf.putInt(acceptedSampleRateHz)
    buf.put(if (pairingRequired) 1 else 0)
    buf.putInt(udpAudioPort)
    putLengthPrefixedBytes(buf, receiverPublicKeyDer)
    putLengthPrefixedBytes(buf, receiverNonce)
    return buf.array()
  }

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is HelloAckPayload) return false
    return receiverId == other.receiverId &&
      receiverName == other.receiverName &&
      acceptedCodec == other.acceptedCodec &&
      acceptedSampleRateHz == other.acceptedSampleRateHz &&
      pairingRequired == other.pairingRequired &&
      udpAudioPort == other.udpAudioPort &&
      receiverPublicKeyDer.contentEquals(other.receiverPublicKeyDer) &&
      receiverNonce.contentEquals(other.receiverNonce)
  }

  override fun hashCode(): Int {
    var result = receiverId.hashCode()
    result = 31 * result + receiverName.hashCode()
    result = 31 * result + receiverPublicKeyDer.contentHashCode()
    return result
  }

  companion object {
    fun decode(bytes: ByteArray): HelloAckPayload {
      val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
      val receiverId = String(readLengthPrefixedBytes(buf), StandardCharsets.UTF_8)
      val receiverName = String(readLengthPrefixedBytes(buf), StandardCharsets.UTF_8)
      val codecByte = buf.get()
      val acceptedCodec =
        AudioCodec.entries.firstOrNull { it.wireCode == codecByte }
          ?: throw ProtocolException("Unknown accepted codec: $codecByte")
      val sampleRate = buf.int
      val pairingRequired = buf.get().toInt() != 0
      val udpPort = buf.int
      val pubKey = readLengthPrefixedBytes(buf)
      val nonce = readLengthPrefixedBytes(buf)
      return HelloAckPayload(
        receiverId = receiverId,
        receiverName = receiverName,
        acceptedCodec = acceptedCodec,
        acceptedSampleRateHz = sampleRate,
        pairingRequired = pairingRequired,
        udpAudioPort = udpPort,
        receiverPublicKeyDer = pubKey,
        receiverNonce = nonce,
      )
    }
  }
}

data class PairRequestPayload(
  val verificationCode: String,
  val clientPublicKeyFingerprint: String,
) {
  fun encode(): ByteArray {
    val codeBytes = verificationCode.toByteArray(StandardCharsets.UTF_8)
    val fpBytes = clientPublicKeyFingerprint.toByteArray(StandardCharsets.UTF_8)
    val buf = ByteBuffer.allocate(4 + codeBytes.size + fpBytes.size).order(ByteOrder.BIG_ENDIAN)
    putLengthPrefixedBytes(buf, codeBytes)
    putLengthPrefixedBytes(buf, fpBytes)
    return buf.array()
  }

  companion object {
    fun decode(bytes: ByteArray): PairRequestPayload {
      val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
      val code = String(readLengthPrefixedBytes(buf), StandardCharsets.UTF_8)
      val fp = String(readLengthPrefixedBytes(buf), StandardCharsets.UTF_8)
      return PairRequestPayload(code, fp)
    }
  }
}

data class PairResponsePayload(
  val accepted: Boolean,
  val pairingToken: ByteArray,
  val reason: String = "",
) {
  fun encode(): ByteArray {
    val reasonBytes = reason.toByteArray(StandardCharsets.UTF_8)
    val buf =
      ByteBuffer.allocate(1 + 2 + pairingToken.size + 2 + reasonBytes.size)
        .order(ByteOrder.BIG_ENDIAN)
    buf.put(if (accepted) 1 else 0)
    putLengthPrefixedBytes(buf, pairingToken)
    putLengthPrefixedBytes(buf, reasonBytes)
    return buf.array()
  }

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is PairResponsePayload) return false
    return accepted == other.accepted &&
      pairingToken.contentEquals(other.pairingToken) &&
      reason == other.reason
  }

  override fun hashCode(): Int {
    var result = accepted.hashCode()
    result = 31 * result + pairingToken.contentHashCode()
    result = 31 * result + reason.hashCode()
    return result
  }

  companion object {
    fun decode(bytes: ByteArray): PairResponsePayload {
      val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
      val accepted = buf.get().toInt() != 0
      val token = readLengthPrefixedBytes(buf)
      val reason = String(readLengthPrefixedBytes(buf), StandardCharsets.UTF_8)
      return PairResponsePayload(accepted, token, reason)
    }
  }
}

data class AuthProofPayload(
  val clientId: String,
  val hmacProof: ByteArray,
) {
  fun encode(): ByteArray {
    val idBytes = clientId.toByteArray(StandardCharsets.UTF_8)
    val buf =
      ByteBuffer.allocate(2 + idBytes.size + 2 + hmacProof.size).order(ByteOrder.BIG_ENDIAN)
    putLengthPrefixedBytes(buf, idBytes)
    putLengthPrefixedBytes(buf, hmacProof)
    return buf.array()
  }

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is AuthProofPayload) return false
    return clientId == other.clientId && hmacProof.contentEquals(other.hmacProof)
  }

  override fun hashCode(): Int = 31 * clientId.hashCode() + hmacProof.contentHashCode()

  companion object {
    fun decode(bytes: ByteArray): AuthProofPayload {
      val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
      val id = String(readLengthPrefixedBytes(buf), StandardCharsets.UTF_8)
      val proof = readLengthPrefixedBytes(buf)
      return AuthProofPayload(id, proof)
    }
  }
}

data class AuthResultPayload(
  val authenticated: Boolean,
  val message: String = "",
) {
  fun encode(): ByteArray {
    val msgBytes = message.toByteArray(StandardCharsets.UTF_8)
    val buf = ByteBuffer.allocate(1 + 2 + msgBytes.size).order(ByteOrder.BIG_ENDIAN)
    buf.put(if (authenticated) 1 else 0)
    putLengthPrefixedBytes(buf, msgBytes)
    return buf.array()
  }

  companion object {
    fun decode(bytes: ByteArray): AuthResultPayload {
      val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
      val ok = buf.get().toInt() != 0
      val msg = String(readLengthPrefixedBytes(buf), StandardCharsets.UTF_8)
      return AuthResultPayload(ok, msg)
    }
  }
}

data class AudioFramePayload(
  val timestampMicros: Long,
  val codec: AudioCodec,
  val sampleCount: Int,
  val audioBytes: ByteArray,
) {
  fun encode(): ByteArray {
    val buf = ByteBuffer.allocate(8 + 1 + 2 + audioBytes.size).order(ByteOrder.BIG_ENDIAN)
    buf.putLong(timestampMicros)
    buf.put(codec.wireCode)
    buf.putShort(sampleCount.toShort())
    buf.put(audioBytes)
    return buf.array()
  }

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is AudioFramePayload) return false
    return timestampMicros == other.timestampMicros &&
      codec == other.codec &&
      sampleCount == other.sampleCount &&
      audioBytes.contentEquals(other.audioBytes)
  }

  override fun hashCode(): Int {
    var result = timestampMicros.hashCode()
    result = 31 * result + codec.hashCode()
    result = 31 * result + sampleCount
    result = 31 * result + audioBytes.contentHashCode()
    return result
  }

  companion object {
    fun decode(bytes: ByteArray): AudioFramePayload {
      if (bytes.size < 11) throw ProtocolException("Audio frame payload too short: ${bytes.size}")
      val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
      val ts = buf.long
      val codecByte = buf.get()
      val codec =
        AudioCodec.entries.firstOrNull { it.wireCode == codecByte }
          ?: throw ProtocolException("Unknown audio frame codec: $codecByte")
      val sampleCount = buf.short.toInt() and 0xFFFF
      val audio = ByteArray(buf.remaining())
      buf.get(audio)
      return AudioFramePayload(ts, codec, sampleCount, audio)
    }
  }
}

data class PingPayload(
  val pingId: Int,
  val clientTimestampMicros: Long,
) {
  fun encode(): ByteArray {
    val buf = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
    buf.putInt(pingId)
    buf.putLong(clientTimestampMicros)
    return buf.array()
  }

  companion object {
    fun decode(bytes: ByteArray): PingPayload {
      if (bytes.size < 12) throw ProtocolException("Invalid PING payload size: ${bytes.size}")
      val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
      return PingPayload(buf.int, buf.long)
    }
  }
}

data class PongPayload(
  val pingId: Int,
  val clientTimestampMicros: Long,
  val receiverQueueDepthFrames: Int,
  val receiverDroppedFrames: Long,
) {
  fun encode(): ByteArray {
    val buf = ByteBuffer.allocate(18).order(ByteOrder.BIG_ENDIAN)
    buf.putInt(pingId)
    buf.putLong(clientTimestampMicros)
    buf.putShort(receiverQueueDepthFrames.toShort())
    buf.putInt(receiverDroppedFrames.toInt())
    return buf.array()
  }

  companion object {
    fun decode(bytes: ByteArray): PongPayload {
      if (bytes.size < 18) throw ProtocolException("Invalid PONG payload size: ${bytes.size}")
      val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
      return PongPayload(
        pingId = buf.int,
        clientTimestampMicros = buf.long,
        receiverQueueDepthFrames = buf.short.toInt() and 0xFFFF,
        receiverDroppedFrames = buf.int.toLong() and 0xFFFF_FFFFL,
      )
    }
  }
}

enum class ControlCommand(val code: Byte) {
  SET_MUTED(0x01),
  SET_UNMUTED(0x02),
  RECONFIGURE_AUDIO(0x03);

  companion object {
    fun fromCode(code: Byte): ControlCommand =
      entries.firstOrNull { it.code == code }
        ?: throw ProtocolException("Unknown control command: $code")
  }
}

data class ControlPayload(
  val command: ControlCommand,
  val param1: Int = 0,
  val param2: Int = 0,
) {
  fun encode(): ByteArray {
    val buf = ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN)
    buf.put(command.code)
    buf.putInt(param1)
    buf.putInt(param2)
    return buf.array()
  }

  companion object {
    fun decode(bytes: ByteArray): ControlPayload {
      if (bytes.size < 9) throw ProtocolException("Invalid CONTROL payload size: ${bytes.size}")
      val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
      return ControlPayload(ControlCommand.fromCode(buf.get()), buf.int, buf.int)
    }
  }
}

private fun putLengthPrefixedBytes(buf: ByteBuffer, data: ByteArray) {
  require(data.size <= 65_535) { "Field exceeds max 65535 bytes" }
  buf.putShort(data.size.toShort())
  buf.put(data)
}

private fun readLengthPrefixedBytes(buf: ByteBuffer): ByteArray {
  if (buf.remaining() < 2) throw ProtocolException("Unexpected end of payload reading length")
  val len = buf.short.toInt() and 0xFFFF
  if (buf.remaining() < len) {
    throw ProtocolException("Payload truncated: expected $len bytes, got ${buf.remaining()}")
  }
  val out = ByteArray(len)
  buf.get(out)
  return out
}
