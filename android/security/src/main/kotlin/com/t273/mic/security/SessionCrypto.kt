package com.t273.mic.security

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

/**
 * Cryptographic primitives for PHM1 v1.0:
 * - Ed25519 long-term device identity & challenge-response signatures
 * - Ephemeral X25519 key exchange
 * - HKDF-SHA256 directional key derivation & 6-digit SAS
 * - ChaCha20-Poly1305 AEAD encryption with 30-byte PHM1 header AAD & 128-packet replay window
 */
object SessionCrypto {
  private const val TAG_BITS = 128
  private const val NONCE_BYTES = 12
  private const val HKDF_INFO_C2S = "phonemic-v1-c2s-key"
  private const val HKDF_INFO_S2C = "phonemic-v1-s2c-key"
  private const val HKDF_INFO_SAS = "phonemic-v1-sas"

  private val secureRandom = SecureRandom()

  fun randomBytes(length: Int): ByteArray {
    val out = ByteArray(length)
    secureRandom.nextBytes(out)
    return out
  }

  fun randomHex32(): String = bytesToHex(randomBytes(32))

  fun bytesToHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

  fun hexToBytes(hex: String): ByteArray {
    require(hex.length % 2 == 0) { "Invalid hex length ${hex.length}" }
    return ByteArray(hex.length / 2) { i ->
      hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
  }

  class IdentityKeyPair private constructor(
    private val privateKey: Ed25519PrivateKeyParameters,
    private val publicKey: Ed25519PublicKeyParameters,
  ) {
    val seedBytes: ByteArray
      get() = privateKey.encoded

    val publicKeyBytes: ByteArray
      get() = publicKey.encoded

    val publicKeyHex: String
      get() = bytesToHex(publicKeyBytes)

    fun sign(message: ByteArray): ByteArray {
      val signer = Ed25519Signer()
      signer.init(true, privateKey)
      signer.update(message, 0, message.size)
      return signer.generateSignature()
    }

    fun signHex(message: ByteArray): String = bytesToHex(sign(message))

    companion object {
      fun generate(): IdentityKeyPair {
        val priv = Ed25519PrivateKeyParameters(secureRandom)
        return IdentityKeyPair(priv, priv.generatePublicKey())
      }

      fun fromSeedBytes(seed: ByteArray): IdentityKeyPair {
        require(seed.size == 32) { "Ed25519 seed must be 32 bytes" }
        val priv = Ed25519PrivateKeyParameters(seed, 0)
        return IdentityKeyPair(priv, priv.generatePublicKey())
      }
    }
  }

  fun verifySignatureHex(pubkeyHex: String, message: ByteArray, signatureHex: String): Boolean {
    return try {
      val pkBytes = hexToBytes(pubkeyHex)
      val sigBytes = hexToBytes(signatureHex)
      if (pkBytes.size != 32 || sigBytes.size != 64) return false
      val pub = Ed25519PublicKeyParameters(pkBytes, 0)
      val verifier = Ed25519Signer()
      verifier.init(false, pub)
      verifier.update(message, 0, message.size)
      verifier.verifySignature(sigBytes)
    } catch (_: Exception) {
      false
    }
  }

  class EphemeralExchange private constructor(
    private val privateKey: X25519PrivateKeyParameters,
    val publicKeyBytes: ByteArray,
  ) {
    val publicHex: String
      get() = bytesToHex(publicKeyBytes)

    fun computeSharedSecret(peerPublicHex: String): ByteArray {
      val peerBytes = hexToBytes(peerPublicHex)
      require(peerBytes.size == 32) { "X25519 public key must be 32 bytes" }
      val peerPub = X25519PublicKeyParameters(peerBytes, 0)
      val agreement = X25519Agreement()
      agreement.init(privateKey)
      val shared = ByteArray(agreement.agreementSize)
      agreement.calculateAgreement(peerPub, shared, 0)
      return shared
    }

    fun complete(
      peerPublicHex: String,
      clientNonce: ByteArray,
      serverNonce: ByteArray,
      receiverIsServer: Boolean = false,
    ): SessionKeys {
      val shared = computeSharedSecret(peerPublicHex)
      return deriveSessionKeys(shared, clientNonce, serverNonce, receiverIsServer)
    }

    companion object {
      fun create(): EphemeralExchange {
        val priv = X25519PrivateKeyParameters(secureRandom)
        return EphemeralExchange(priv, priv.generatePublicKey().encoded)
      }

      fun fromPrivateBytes(privBytes: ByteArray): EphemeralExchange {
        require(privBytes.size == 32) { "X25519 private key must be 32 bytes" }
        val priv = X25519PrivateKeyParameters(privBytes, 0)
        return EphemeralExchange(priv, priv.generatePublicKey().encoded)
      }
    }
  }

  data class SessionKeys(
    val txKey: ByteArray,
    val rxKey: ByteArray,
    val sasCode: String,
  )

  fun deriveSessionKeys(
    sharedSecret: ByteArray,
    clientNonce: ByteArray,
    serverNonce: ByteArray,
    receiverIsServer: Boolean = false,
  ): SessionKeys {
    val salt = ByteArray(clientNonce.size + serverNonce.size)
    System.arraycopy(clientNonce, 0, salt, 0, clientNonce.size)
    System.arraycopy(serverNonce, 0, salt, clientNonce.size, serverNonce.size)

    val prk = hkdfExtract(salt, sharedSecret)
    val c2s = hkdfExpand(prk, HKDF_INFO_C2S.toByteArray(Charsets.UTF_8), 32)
    val s2c = hkdfExpand(prk, HKDF_INFO_S2C.toByteArray(Charsets.UTF_8), 32)
    val sasBytes = hkdfExpand(prk, HKDF_INFO_SAS.toByteArray(Charsets.UTF_8), 4)

    val sasRaw =
      ((sasBytes[0].toLong() and 0xFFL) shl 24) or
        ((sasBytes[1].toLong() and 0xFFL) shl 16) or
        ((sasBytes[2].toLong() and 0xFFL) shl 8) or
        (sasBytes[3].toLong() and 0xFFL)
    val sasCode = (sasRaw % 1_000_000L).toString().padStart(6, '0')

    return if (receiverIsServer) {
      SessionKeys(txKey = s2c, rxKey = c2s, sasCode = sasCode)
    } else {
      SessionKeys(txKey = c2s, rxKey = s2c, sasCode = sasCode)
    }
  }

  fun keyFingerprint(pubkeyHex: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(pubkeyHex.toByteArray(Charsets.UTF_8))
    return digest.take(8).joinToString(":") { "%02x".format(it) }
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
    keys: SessionKeys,
    receiverIsServer: Boolean = false,
  ) {
    private val txKey = KeyParameter(keys.txKey)
    private val rxKey = KeyParameter(keys.rxKey)
    private val txDirTag =
      if (receiverIsServer) "S2C1".toByteArray(Charsets.US_ASCII)
      else "C2S1".toByteArray(Charsets.US_ASCII)
    private val rxDirTag =
      if (receiverIsServer) "C2S1".toByteArray(Charsets.US_ASCII)
      else "S2C1".toByteArray(Charsets.US_ASCII)
    private val replayWindow = ReplayWindow()
    val sasCode: String = keys.sasCode

    fun encrypt(sequence: Long, plaintext: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
      val nonce = buildNonce(txDirTag, sequence)
      val cipher = ChaCha20Poly1305()
      cipher.init(true, AEADParameters(txKey, TAG_BITS, nonce, aad))
      val out = ByteArray(cipher.getOutputSize(plaintext.size))
      var len = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
      len += cipher.doFinal(out, len)
      return if (len == out.size) out else out.copyOf(len)
    }

    @Synchronized
    fun decrypt(sequence: Long, ciphertext: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
      replayWindow.check(sequence)
      val nonce = buildNonce(rxDirTag, sequence)
      val cipher = ChaCha20Poly1305()
      cipher.init(false, AEADParameters(rxKey, TAG_BITS, nonce, aad))
      val out = ByteArray(cipher.getOutputSize(ciphertext.size))
      val plaintext =
        try {
          var len = cipher.processBytes(ciphertext, 0, ciphertext.size, out, 0)
          len += cipher.doFinal(out, len)
          if (len == out.size) out else out.copyOf(len)
        } catch (e: InvalidCipherTextException) {
          throw SecurityException("PHM1 AEAD authentication failed", e)
        }
      replayWindow.accept(sequence)
      return plaintext
    }

    private fun buildNonce(dirTag: ByteArray, sequence: Long): ByteArray {
      return ByteBuffer.allocate(NONCE_BYTES)
        .order(ByteOrder.BIG_ENDIAN)
        .put(dirTag)
        .putLong(sequence)
        .array()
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
      private val WINDOW_MASK =
        java.math.BigInteger.ONE.shiftLeft(128).subtract(java.math.BigInteger.ONE)
    }
  }
}
