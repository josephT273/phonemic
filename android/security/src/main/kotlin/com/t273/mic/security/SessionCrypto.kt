package com.t273.mic.security

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cryptographic primitives for PhoneMic session establishment, pairing proof, and frame encryption:
 * - Ephemeral ECDH (secp256r1 / P-256) key exchange
 * - HKDF-SHA256 key derivation bound to client & receiver nonces
 * - AES-256-GCM authenticated encryption with deterministic sequence-derived 96-bit nonces
 * - HMAC-SHA256 challenge-response authentication for paired devices
 */
object SessionCrypto {
  private const val ECDH_CURVE = "secp256r1"
  private const val AES_GCM_ALGO = "AES/GCM/NoPadding"
  private const val GCM_TAG_BITS = 128
  private const val NONCE_BYTES = 12
  private const val HKDF_INFO_PREFIX = "PhoneMic-PMIC-v1"

  private val secureRandom = SecureRandom()

  fun generateEphemeralKeyPair(): KeyPair {
    val kpg = KeyPairGenerator.getInstance("EC")
    kpg.initialize(ECGenParameterSpec(ECDH_CURVE), secureRandom)
    return kpg.generateKeyPair()
  }

  fun decodePublicKey(x509Der: ByteArray): PublicKey {
    val factory = KeyFactory.getInstance("EC")
    return factory.generatePublic(X509EncodedKeySpec(x509Der))
  }

  fun randomBytes(length: Int): ByteArray {
    val out = ByteArray(length)
    secureRandom.nextBytes(out)
    return out
  }

  fun generatePairingToken(): ByteArray = randomBytes(32)

  fun generateShortVerificationCode(
    sharedSecret: ByteArray,
    clientNonce: ByteArray,
    receiverNonce: ByteArray,
  ): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(sharedSecret, "HmacSHA256"))
    mac.update(clientNonce)
    mac.update(receiverNonce)
    val digest = mac.doFinal()
    val raw =
      ((digest[0].toInt() and 0x7F) shl 24) or
        ((digest[1].toInt() and 0xFF) shl 16) or
        ((digest[2].toInt() and 0xFF) shl 8) or
        (digest[3].toInt() and 0xFF)
    val code = raw % 1_000_000
    return code.toString().padStart(6, '0')
  }

  fun computeSharedSecret(privateKey: PrivateKey, peerPublicKeyDer: ByteArray): ByteArray {
    val peerKey = decodePublicKey(peerPublicKeyDer)
    val agreement = KeyAgreement.getInstance("ECDH")
    agreement.init(privateKey)
    agreement.doPhase(peerKey, true)
    return agreement.generateSecret()
  }

  fun deriveSessionKey(
    sharedSecret: ByteArray,
    clientNonce: ByteArray,
    receiverNonce: ByteArray,
  ): SessionCipher {
    val salt = ByteArray(clientNonce.size + receiverNonce.size)
    System.arraycopy(clientNonce, 0, salt, 0, clientNonce.size)
    System.arraycopy(receiverNonce, 0, salt, clientNonce.size, receiverNonce.size)

    val prk = hkdfExtract(salt, sharedSecret)
    val okm = hkdfExpand(prk, HKDF_INFO_PREFIX.toByteArray(Charsets.UTF_8), 36)
    val aesKeyBytes = okm.copyOfRange(0, 32)
    val noncePrefix = okm.copyOfRange(32, 36)
    return SessionCipher(SecretKeySpec(aesKeyBytes, "AES"), noncePrefix)
  }

  fun computeAuthProof(
    pairingToken: ByteArray,
    clientId: String,
    clientNonce: ByteArray,
    receiverNonce: ByteArray,
  ): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(pairingToken, "HmacSHA256"))
    mac.update(clientId.toByteArray(Charsets.UTF_8))
    mac.update(clientNonce)
    mac.update(receiverNonce)
    return mac.doFinal()
  }

  fun verifyAuthProof(
    pairingToken: ByteArray,
    clientId: String,
    clientNonce: ByteArray,
    receiverNonce: ByteArray,
    candidateProof: ByteArray,
  ): Boolean {
    val expected = computeAuthProof(pairingToken, clientId, clientNonce, receiverNonce)
    return MessageDigest.isEqual(expected, candidateProof)
  }

  fun fingerprintHex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.take(8).joinToString(":") { "%02X".format(it) }
  }

  private fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(salt, "HmacSHA256"))
    return mac.doFinal(ikm)
  }

  private fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(prk, "HmacSHA256"))
    val result = ByteArray(length)
    var t = ByteArray(0)
    var offset = 0
    var counter = 1
    while (offset < length) {
      mac.reset()
      mac.update(t)
      mac.update(info)
      mac.update(counter.toByte())
      t = mac.doFinal()
      val copyLen = minOf(t.size, length - offset)
      System.arraycopy(t, 0, result, offset, copyLen)
      offset += copyLen
      counter++
    }
    return result
  }

  class SessionCipher(
    private val key: SecretKey,
    private val noncePrefix: ByteArray,
  ) {
    private val replayWindow = ReplayWindow()

    init {
      require(noncePrefix.size == 4) { "Nonce prefix must be 4 bytes" }
    }

    fun encrypt(sequence: Long, plaintext: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
      val nonce = buildNonce(sequence)
      val cipher = Cipher.getInstance(AES_GCM_ALGO)
      cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
      if (aad.isNotEmpty()) cipher.updateAAD(aad)
      return cipher.doFinal(plaintext)
    }

    @Synchronized
    fun decrypt(sequence: Long, ciphertext: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
      replayWindow.check(sequence)
      val nonce = buildNonce(sequence)
      val cipher = Cipher.getInstance(AES_GCM_ALGO)
      cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
      if (aad.isNotEmpty()) cipher.updateAAD(aad)
      val plaintext = cipher.doFinal(ciphertext)
      replayWindow.accept(sequence)
      return plaintext
    }

    private fun buildNonce(sequence: Long): ByteArray {
      val buf = ByteBuffer.allocate(NONCE_BYTES).order(ByteOrder.BIG_ENDIAN)
      buf.put(noncePrefix)
      buf.putLong(sequence)
      return buf.array()
    }
  }

  private class ReplayWindow {
    private var initialized = false
    private var highestSeq = 0L
    private var bitmap = java.math.BigInteger.ZERO

    fun check(seq: Long) {
      if (seq < 0L) throw SecurityException("Negative sequence number rejected: $seq")
      if (!initialized) return
      if (seq <= highestSeq) {
        val diff = highestSeq - seq
        if (diff >= 128L) {
          throw SecurityException("Stale packet sequence $seq")
        }
        if (bitmap.testBit(diff.toInt())) {
          throw SecurityException("Replay detected for sequence $seq")
        }
      }
    }

    fun accept(seq: Long) {
      if (!initialized) {
        initialized = true
        highestSeq = seq
        bitmap = java.math.BigInteger.ONE
        return
      }
      if (seq > highestSeq) {
        val shift = (seq - highestSeq).toInt().coerceAtMost(128)
        bitmap =
          if (seq - highestSeq >= 128L) {
            java.math.BigInteger.ONE
          } else {
            bitmap.shiftLeft(shift).or(java.math.BigInteger.ONE).and(WINDOW_MASK)
          }
        highestSeq = seq
      } else {
        val diff = (highestSeq - seq).toInt()
        if (diff in 0 until 128) {
          bitmap = bitmap.setBit(diff)
        }
      }
    }

    companion object {
      private val WINDOW_MASK = java.math.BigInteger.ONE.shiftLeft(128).subtract(java.math.BigInteger.ONE)
    }
  }
}
