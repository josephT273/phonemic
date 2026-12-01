package com.t273.mic.protocol

import com.t273.mic.core.model.AudioCodec
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneMicProtocolTest {

  @Test
  fun `packet header and stream framing roundtrip`() {
    val payload = byteArrayOf(1, 2, 3, 4, 5, 6)
    val packet =
      ProtocolPacket(
        type = PacketType.AUDIO_FRAME,
        flags = PhoneMicProtocol.FLAG_ENCRYPTED or PhoneMicProtocol.FLAG_CODEC_OPUS,
        sequence = 42L,
        payload = payload,
      )

    val out = ByteArrayOutputStream()
    ProtocolPacket.writeToStream(out, packet)

    val decoded = ProtocolPacket.readFromStream(ByteArrayInputStream(out.toByteArray()))
    assertEquals(packet, decoded)
    assertTrue(decoded.isEncrypted)
  }

  @Test
  fun `hello and hello ack payload roundtrip preserves codecs and keys`() {
    val pubKey = ByteArray(91) { (it * 3).toByte() }
    val nonce = ByteArray(16) { it.toByte() }
    val hello =
      HelloPayload(
        clientId = "phone-uuid-123",
        clientName = "Pixel 9 Pro",
        sampleRateHz = 48_000,
        channelCount = 1,
        frameDurationMs = 20,
        bitrateBps = 64_000,
        preferredCodec = AudioCodec.OPUS,
        supportedCodecs = listOf(AudioCodec.OPUS, AudioCodec.PCM_16),
        clientPublicKeyDer = pubKey,
        clientNonce = nonce,
      )

    val decodedHello = HelloPayload.decode(hello.encode())
    assertEquals(hello, decodedHello)

    val ack =
      HelloAckPayload(
        receiverId = "desktop-mac-01",
        receiverName = "Workstation",
        acceptedCodec = AudioCodec.OPUS,
        acceptedSampleRateHz = 48_000,
        pairingRequired = true,
        udpAudioPort = 47274,
        receiverPublicKeyDer = pubKey.reversedArray(),
        receiverNonce = nonce.reversedArray(),
      )
    assertEquals(ack, HelloAckPayload.decode(ack.encode()))
  }

  @Test
  fun `audio frame ping pong and control payloads roundtrip`() {
    val frame =
      AudioFramePayload(
        timestampMicros = 987654321L,
        codec = AudioCodec.OPUS,
        sampleCount = 960,
        audioBytes = byteArrayOf(10, 20, 30, 40),
      )
    assertEquals(frame, AudioFramePayload.decode(frame.encode()))

    val ping = PingPayload(pingId = 7, clientTimestampMicros = 123456789L)
    assertEquals(ping, PingPayload.decode(ping.encode()))

    val pong =
      PongPayload(
        pingId = 7,
        clientTimestampMicros = 123456789L,
        receiverQueueDepthFrames = 3,
        receiverDroppedFrames = 1L,
      )
    assertEquals(pong, PongPayload.decode(pong.encode()))

    val ctrl = ControlPayload(ControlCommand.RECONFIGURE_AUDIO, 48_000, 96_000)
    assertEquals(ctrl, ControlPayload.decode(ctrl.encode()))
  }

  @Test
  fun `corrupted magic header throws ProtocolException`() {
    val bad = ByteArray(16) { 0x00 }
    assertThrows(ProtocolException::class.java) {
      ProtocolPacket.decodeHeader(bad)
    }
  }
}
