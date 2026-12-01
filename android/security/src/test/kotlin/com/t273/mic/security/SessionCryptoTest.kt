package com.t273.mic.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionCryptoTest {

  @Test
  fun `PHM1 golden X25519 HKDF SAS Ed25519 and bidirectional ChaCha20Poly1305 vectors match`() {
    val clientSeed = SessionCrypto.hexToBytes("01".repeat(32))
    val clientId = SessionCrypto.IdentityKeyPair.fromSeedBytes(clientSeed)
    assertEquals(
      "8a88e3dd7409f195fd52db2d3cba5d72ca6709bf1d94121bf3748801b40f6f5c",
      clientId.publicKeyHex,
    )

    val pairMsg =
      "11111111-2222-4333-8444-555555555555:Pixel Test:${"bb".repeat(32)}".toByteArray()
    val pairSig = clientId.signHex(pairMsg)
    assertTrue(SessionCrypto.verifySignatureHex(clientId.publicKeyHex, pairMsg, pairSig))
    assertFalse(SessionCrypto.verifySignatureHex(clientId.publicKeyHex, "tampered".toByteArray(), pairSig))

    val cEph = SessionCrypto.EphemeralExchange.fromPrivateBytes(SessionCrypto.hexToBytes("11".repeat(32)))
    val sEph = SessionCrypto.EphemeralExchange.fromPrivateBytes(SessionCrypto.hexToBytes("22".repeat(32)))
    val cNonce = SessionCrypto.hexToBytes("aa".repeat(32))
    val sNonce = SessionCrypto.hexToBytes("bb".repeat(32))

    val cKeys = cEph.complete(sEph.publicHex, cNonce, sNonce, receiverIsServer = false)
    val sKeys = sEph.complete(cEph.publicHex, cNonce, sNonce, receiverIsServer = true)
    assertEquals("630458", cKeys.sasCode)
    assertEquals(cKeys.sasCode, sKeys.sasCode)

    val cCipher = SessionCrypto.SessionCipher(cKeys, receiverIsServer = false)
    val sCipher = SessionCrypto.SessionCipher(sKeys, receiverIsServer = true)

    // Golden C2S AudioFrame (seq=42)
    val goldenC2sHeader =
      SessionCrypto.hexToBytes("50484d31000100000530000000000000002a0000018bcfe5687b0000001e")
    val goldenAudioPt = SessionCrypto.hexToBytes("0200300103c0f8fffe0102030405")
    val goldenC2sCt =
      SessionCrypto.hexToBytes("e75bc764f6dff3de95b95a571f26369d75008bf95482ee22699d5f85cb48")
    val ct = cCipher.encrypt(42L, goldenAudioPt, goldenC2sHeader)
    assertArrayEquals(goldenC2sCt, ct)
    val pt = sCipher.decrypt(42L, ct, goldenC2sHeader)
    assertArrayEquals(goldenAudioPt, pt)

    // Golden S2C HeartbeatAck (seq=7)
    val goldenS2cHeader =
      SessionCrypto.hexToBytes("50484d31000100000341000000000000000700000000004c4b400000007e")
    val hbPt =
      """{"type":"heartbeat_ack","body":{"echoed_sent_at_us":1000,"receiver_time_us":2000,"jitter_ms":5,"underruns":0}}"""
        .toByteArray()
    val sCt = sCipher.encrypt(7L, hbPt, goldenS2cHeader)
    val sPt = cCipher.decrypt(7L, sCt, goldenS2cHeader)
    assertArrayEquals(hbPt, sPt)
  }

  @Test
  fun `ChaCha20Poly1305 rejects tampered ciphertext, tampered AAD, and replay without shifting window`() {
    val cEph = SessionCrypto.EphemeralExchange.create()
    val sEph = SessionCrypto.EphemeralExchange.create()
    val nC = SessionCrypto.randomBytes(32)
    val nS = SessionCrypto.randomBytes(32)
    val cKeys = cEph.complete(sEph.publicHex, nC, nS, receiverIsServer = false)
    val sKeys = sEph.complete(cEph.publicHex, nC, nS, receiverIsServer = true)

    val sender = SessionCrypto.SessionCipher(cKeys, receiverIsServer = false)
    val receiver = SessionCrypto.SessionCipher(sKeys, receiverIsServer = true)

    val aad1 = "PHM1-hdr-1".toByteArray()
    val ct1 = sender.encrypt(1L, "frame-1".toByteArray(), aad1)
    assertArrayEquals("frame-1".toByteArray(), receiver.decrypt(1L, ct1, aad1))

    // Replay rejected
    assertThrows(SecurityException::class.java) { receiver.decrypt(1L, ct1, aad1) }

    // Tampered AAD rejected
    assertThrows(SecurityException::class.java) {
      receiver.decrypt(1L, ct1, "PHM1-hdr-tampered".toByteArray())
    }

    // Forged high-sequence packet fails AEAD and must NOT advance replay window
    assertThrows(SecurityException::class.java) {
      receiver.decrypt(999_999L, ByteArray(32) { 0x55 }, "forged".toByteArray())
    }

    val aad2 = "PHM1-hdr-2".toByteArray()
    val ct2 = sender.encrypt(2L, "frame-2".toByteArray(), aad2)
    assertArrayEquals("frame-2".toByteArray(), receiver.decrypt(2L, ct2, aad2))
  }
}
