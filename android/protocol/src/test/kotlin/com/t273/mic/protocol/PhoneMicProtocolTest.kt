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

  private fun hexToBytes(hex: String): ByteArray =
    ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

  private fun bytesToHex(bytes: ByteArray): String =
    bytes.joinToString("") { "%02x".format(it) }

  @Test
  fun `PHM1 wire frame and stream roundtrip`() {
    val payload = Phm1Json.encodeEnvelope("mute_state", MuteStateMsg(muted = true))
    val pkt =
      ProtocolPacket(
        type = MessageType.MUTE_STATE,
        flags = PhoneMicProtocol.FLAG_CONTROL or PhoneMicProtocol.FLAG_ENCRYPTED,
        sequence = 42L,
        timestampUs = 1_234_567L,
        payload = payload,
      )
    val out = ByteArrayOutputStream()
    pkt.writeToStream(out)
    val bytes = out.toByteArray()
    assertEquals(PhoneMicProtocol.HEADER_SIZE + payload.size, bytes.size)

    val decoded = ProtocolPacket.readFromStream(ByteArrayInputStream(bytes))
    assertEquals(pkt, decoded)

    val env = Phm1Json.decodeEnvelope(decoded.payload)
    assertEquals("mute_state", env.type)
    val mute = Phm1Json.decodeBody<MuteStateMsg>(env)
    assertTrue(mute.muted)
    assertEquals("android", mute.initiator)
  }

  @Test
  fun `PHM1 golden audio frame header and PCM16 payload match Rust vectors`() {
    val expectedHeaderHex =
      "50484d31000100000530000000000000002a0000018bcfe5687b0000001e"
    val hdr =
      FrameHeader(
        versionMajor = 1,
        versionMinor = 0,
        flags = 5,
        type = MessageType.AUDIO_FRAME,
        sequence = 42L,
        timestampUs = 1_700_000_000_123L,
        payloadLength = 30,
      )
    assertEquals(expectedHeaderHex, bytesToHex(hdr.encode()))

    val decodedHdr = FrameHeader.decode(hexToBytes(expectedHeaderHex))
    assertEquals(hdr, decodedHdr)

    val pcmGoldenHex = "05012c0201b90001ff7f00800100"
    val pcm =
      AudioPacketPayload(
        dtxSilence = true,
        hasFec = false,
        senderMuted = true,
        codec = AudioCodec.PCM_16,
        sampleRateHz = 44_100,
        channels = 2,
        frameSamplesPerChannel = 441,
        data = hexToBytes("0001ff7f00800100"),
      )
    assertEquals(pcmGoldenHex, bytesToHex(pcm.encode()))
    assertEquals(pcm, AudioPacketPayload.decode(hexToBytes(pcmGoldenHex)))
  }

  @Test
  fun `PHM1 rejects bad magic, unsupported version, unknown opcode, oversized payload, and truncated header`() {
    val validHdr =
      FrameHeader(
        flags = PhoneMicProtocol.FLAG_CONTROL,
        type = MessageType.CLIENT_HELLO,
        sequence = 1L,
        timestampUs = 0L,
        payloadLength = 0,
      ).encode()

    val badMagic = validHdr.copyOf().apply { "PMIC".toByteArray().copyInto(this, 0) }
    assertThrows(ProtocolException::class.java) { FrameHeader.decode(badMagic) }

    val badVer = validHdr.copyOf().apply { this[5] = 2 }
    assertThrows(ProtocolException::class.java) { FrameHeader.decode(badVer) }

    val badOp = validHdr.copyOf().apply { this[9] = 0xFF.toByte() }
    assertThrows(ProtocolException::class.java) { FrameHeader.decode(badOp) }

    val oversized =
      validHdr.copyOf().apply {
        this[26] = 0x00
        this[27] = 0x01
        this[28] = 0x00
        this[29] = 0x01
      }
    assertThrows(ProtocolException::class.java) { FrameHeader.decode(oversized) }

    assertThrows(ProtocolException::class.java) {
      FrameHeader.decode(validHdr.copyOfRange(0, 29))
    }
  }

  @Test
  fun `PHM1 decodes golden HeartbeatAck JSON`() {
    val json =
      """{"type":"heartbeat_ack","body":{"echoed_sent_at_us":1000,"receiver_time_us":2000,"jitter_ms":5,"underruns":0}}"""
        .toByteArray()
    val env = Phm1Json.decodeEnvelope(json)
    assertEquals("heartbeat_ack", env.type)
    val ack = Phm1Json.decodeBody<HeartbeatAckMsg>(env)
    assertEquals(1000L, ack.echoedSentAtUs)
    assertEquals(2000L, ack.receiverTimeUs)
    assertEquals(5, ack.jitterMs)
    assertEquals(0L, ack.underruns)
    assertArrayEquals(json, Phm1Json.encodeEnvelope("heartbeat_ack", ack))
  }
}
