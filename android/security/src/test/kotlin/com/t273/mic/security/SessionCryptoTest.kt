package com.t273.mic.security

import javax.crypto.AEADBadTagException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionCryptoTest {

  @Test
  fun `ecdh key exchange derives identical session ciphers and sas verification codes`() {
    val clientKp = SessionCrypto.generateEphemeralKeyPair()
    val receiverKp = SessionCrypto.generateEphemeralKeyPair()
    val clientNonce = SessionCrypto.randomBytes(16)
    val receiverNonce = SessionCrypto.randomBytes(16)

    val clientShared =
      SessionCrypto.computeSharedSecret(clientKp.private, receiverKp.public.encoded)
    val receiverShared =
      SessionCrypto.computeSharedSecret(receiverKp.private, clientKp.public.encoded)

    assertArrayEquals(clientShared, receiverShared)

    val clientCode =
      SessionCrypto.generateShortVerificationCode(clientShared, clientNonce, receiverNonce)
    val receiverCode =
      SessionCrypto.generateShortVerificationCode(receiverShared, clientNonce, receiverNonce)
    assertEquals(6, clientCode.length)
    assertEquals(clientCode, receiverCode)

    val clientCipher = SessionCrypto.deriveSessionKey(clientShared, clientNonce, receiverNonce)
    val receiverCipher = SessionCrypto.deriveSessionKey(receiverShared, clientNonce, receiverNonce)

    val plaintext = "OpusFrameData-48kHz-Mono".toByteArray()
    val aad = "PMIC-SEQ-1".toByteArray()
    val ciphertext = clientCipher.encrypt(1L, plaintext, aad)
    val decrypted = receiverCipher.decrypt(1L, ciphertext, aad)
    assertArrayEquals(plaintext, decrypted)
  }

  @Test
  fun `aes gcm rejects tampered ciphertext or wrong sequence nonce`() {
    val kpA = SessionCrypto.generateEphemeralKeyPair()
    val kpB = SessionCrypto.generateEphemeralKeyPair()
    val nA = SessionCrypto.randomBytes(16)
    val nB = SessionCrypto.randomBytes(16)
    val secret = SessionCrypto.computeSharedSecret(kpA.private, kpB.public.encoded)
    val cipher = SessionCrypto.deriveSessionKey(secret, nA, nB)

    val encrypted = cipher.encrypt(10L, "secret-audio".toByteArray())
    val tampered = encrypted.copyOf().apply { this[0] = (this[0].toInt() xor 0xFF).toByte() }

    assertThrows(AEADBadTagException::class.java) {
      cipher.decrypt(10L, tampered)
    }
    assertThrows(AEADBadTagException::class.java) {
      cipher.decrypt(11L, encrypted)
    }
  }

  @Test
  fun `hmac auth proof verification succeeds for matching token and fails for wrong token`() {
    val token = SessionCrypto.generatePairingToken()
    val otherToken = SessionCrypto.generatePairingToken()
    val cNonce = SessionCrypto.randomBytes(16)
    val rNonce = SessionCrypto.randomBytes(16)

    val proof = SessionCrypto.computeAuthProof(token, "phone-1", cNonce, rNonce)
    assertTrue(SessionCrypto.verifyAuthProof(token, "phone-1", cNonce, rNonce, proof))
    assertFalse(SessionCrypto.verifyAuthProof(otherToken, "phone-1", cNonce, rNonce, proof))
    assertFalse(SessionCrypto.verifyAuthProof(token, "wrong-client", cNonce, rNonce, proof))
  }
}
