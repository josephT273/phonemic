package com.t273.mic.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.t273.mic.core.model.PairedReceiver
import com.t273.mic.core.model.TransportType
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

interface PairingTokenStore {
  val pairedReceivers: StateFlow<List<PairedReceiver>>

  suspend fun getOrCreateIdentityKeyPair(): SessionCrypto.IdentityKeyPair

  suspend fun getToken(receiverId: String): ByteArray?

  suspend fun savePairedReceiver(receiver: PairedReceiver, pairingToken: ByteArray)

  suspend fun updateLastConnected(receiverId: String, timestampEpochMs: Long)

  suspend fun removeReceiver(receiverId: String)

  suspend fun clearAll()
}

/**
 * Hardware-backed AndroidKeyStore AES-256-GCM encrypted store for paired desktop receiver tokens.
 * No plaintext pairing tokens are ever written to disk.
 */
class KeystorePairingTokenStore(
  context: Context,
  private val alias: String = "phonemic_pairing_master_key_v1",
) : PairingTokenStore {

  private val storeFile = File(context.filesDir, "phonemic_trusted_receivers.enc")
  private val identityFile = File(context.filesDir, "phonemic_client_identity.enc")
  private val mutex = Mutex()
  private val _pairedReceivers = MutableStateFlow<List<PairedReceiver>>(emptyList())
  override val pairedReceivers: StateFlow<List<PairedReceiver>> = _pairedReceivers.asStateFlow()

  private var entries: MutableMap<String, StoredEntry> = mutableMapOf()
  private var identityKeyPair: SessionCrypto.IdentityKeyPair? = null
  private var loaded = false

  override suspend fun getOrCreateIdentityKeyPair(): SessionCrypto.IdentityKeyPair =
    mutex.withLock {
      identityKeyPair?.let { return@withLock it }
      val kp =
        withContext(Dispatchers.IO) {
          if (identityFile.exists()) {
            try {
              val raw = identityFile.readBytes()
              val buf = ByteBuffer.wrap(raw)
              val ivLen = buf.int
              val iv = ByteArray(ivLen).also { buf.get(it) }
              val ct = ByteArray(buf.remaining()).also { buf.get(it) }
              val cipher = Cipher.getInstance("AES/GCM/NoPadding")
              cipher.init(Cipher.DECRYPT_MODE, getOrCreateMasterKey(), GCMParameterSpec(128, iv))
              val seed = cipher.doFinal(ct)
              return@withContext SessionCrypto.IdentityKeyPair.fromSeedBytes(seed)
            } catch (_: Exception) {}
          }
          val generated = SessionCrypto.IdentityKeyPair.generate()
          val cipher = Cipher.getInstance("AES/GCM/NoPadding")
          cipher.init(Cipher.ENCRYPT_MODE, getOrCreateMasterKey())
          val iv = cipher.iv
          val ct = cipher.doFinal(generated.seedBytes)
          val out = ByteBuffer.allocate(4 + iv.size + ct.size)
          out.putInt(iv.size)
          out.put(iv)
          out.put(ct)
          identityFile.writeBytes(out.array())
          generated
        }
      identityKeyPair = kp
      kp
    }

  private data class StoredEntry(
    val receiver: PairedReceiver,
    val tokenBase64: String,
  )

  suspend fun initialize() {
    mutex.withLock {
      if (!loaded) {
        loadInternal()
        loaded = true
      }
    }
  }

  override suspend fun getToken(receiverId: String): ByteArray? =
    mutex.withLock {
      if (!loaded) {
        loadInternal()
        loaded = true
      }
      entries[receiverId]?.tokenBase64?.let { Base64.decode(it, Base64.NO_WRAP) }
    }

  override suspend fun savePairedReceiver(receiver: PairedReceiver, pairingToken: ByteArray) {
    mutex.withLock {
      if (!loaded) {
        loadInternal()
        loaded = true
      }
      val encodedToken = Base64.encodeToString(pairingToken, Base64.NO_WRAP)
      entries[receiver.id] = StoredEntry(receiver, encodedToken)
      persistInternal()
      publishSnapshot()
    }
  }

  override suspend fun updateLastConnected(receiverId: String, timestampEpochMs: Long) {
    mutex.withLock {
      val existing = entries[receiverId] ?: return
      entries[receiverId] =
        existing.copy(receiver = existing.receiver.copy(lastConnectedEpochMs = timestampEpochMs))
      persistInternal()
      publishSnapshot()
    }
  }

  override suspend fun removeReceiver(receiverId: String) {
    mutex.withLock {
      if (entries.remove(receiverId) != null) {
        persistInternal()
        publishSnapshot()
      }
    }
  }

  override suspend fun clearAll() {
    mutex.withLock {
      entries.clear()
      if (storeFile.exists()) storeFile.delete()
      publishSnapshot()
    }
  }

  private fun publishSnapshot() {
    _pairedReceivers.value =
      entries.values.map { it.receiver }.sortedByDescending { it.lastConnectedEpochMs }
  }

  private suspend fun loadInternal() =
    withContext(Dispatchers.IO) {
      if (!storeFile.exists()) {
        entries.clear()
        publishSnapshot()
        return@withContext
      }
      try {
        val raw = storeFile.readBytes()
        if (raw.size < 16) return@withContext
        val buf = ByteBuffer.wrap(raw)
        val ivLen = buf.int
        if (ivLen <= 0 || ivLen > 32 || buf.remaining() < ivLen) return@withContext
        val iv = ByteArray(ivLen)
        buf.get(iv)
        val ciphertext = ByteArray(buf.remaining())
        buf.get(ciphertext)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateMasterKey(), GCMParameterSpec(128, iv))
        val plaintext = String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        val array = JSONArray(plaintext)
        val parsed = mutableMapOf<String, StoredEntry>()
        for (i in 0 until array.length()) {
          val obj = array.getJSONObject(i)
          val receiver =
            PairedReceiver(
              id = obj.getString("id"),
              name = obj.getString("name"),
              preferredTransport =
                TransportType.valueOf(obj.getString("preferredTransport")),
              host = obj.optString("host").takeIf { it.isNotBlank() },
              port = obj.optInt("port", 47273),
              bluetoothAddress = obj.optString("bluetoothAddress").takeIf { it.isNotBlank() },
              pairedAtEpochMs = obj.getLong("pairedAtEpochMs"),
              lastConnectedEpochMs = obj.getLong("lastConnectedEpochMs"),
              keyFingerprint = obj.getString("keyFingerprint"),
            )
          val tokenB64 = obj.getString("token")
          parsed[receiver.id] = StoredEntry(receiver, tokenB64)
        }
        entries = parsed
        publishSnapshot()
      } catch (_: Exception) {
        entries.clear()
        publishSnapshot()
      }
    }

  private suspend fun persistInternal() =
    withContext(Dispatchers.IO) {
      val array = JSONArray()
      entries.values.forEach { entry ->
        val obj =
          JSONObject().apply {
            put("id", entry.receiver.id)
            put("name", entry.receiver.name)
            put("preferredTransport", entry.receiver.preferredTransport.name)
            put("host", entry.receiver.host ?: "")
            put("port", entry.receiver.port)
            put("bluetoothAddress", entry.receiver.bluetoothAddress ?: "")
            put("pairedAtEpochMs", entry.receiver.pairedAtEpochMs)
            put("lastConnectedEpochMs", entry.receiver.lastConnectedEpochMs)
            put("keyFingerprint", entry.receiver.keyFingerprint)
            put("token", entry.tokenBase64)
          }
        array.put(obj)
      }
      val plaintext = array.toString().toByteArray(Charsets.UTF_8)
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.ENCRYPT_MODE, getOrCreateMasterKey())
      val iv = cipher.iv
      val ciphertext = cipher.doFinal(plaintext)

      val out = ByteBuffer.allocate(4 + iv.size + ciphertext.size)
      out.putInt(iv.size)
      out.put(iv)
      out.put(ciphertext)
      storeFile.writeBytes(out.array())
    }

  private fun getOrCreateMasterKey(): SecretKey {
    val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val existing = keyStore.getKey(alias, null) as? SecretKey
    if (existing != null) return existing

    val keyGen =
      KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    val spec =
      KeyGenParameterSpec.Builder(
          alias,
          KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .build()
    keyGen.init(spec)
    return keyGen.generateKey()
  }
}

/**
 * In-memory PairingTokenStore for unit tests and Robolectric environments.
 */
class InMemoryPairingTokenStore : PairingTokenStore {
  private val _pairedReceivers = MutableStateFlow<List<PairedReceiver>>(emptyList())
  override val pairedReceivers: StateFlow<List<PairedReceiver>> = _pairedReceivers.asStateFlow()
  private val tokens = mutableMapOf<String, ByteArray>()
  private val receivers = mutableMapOf<String, PairedReceiver>()
  private val identity = SessionCrypto.IdentityKeyPair.generate()

  override suspend fun getOrCreateIdentityKeyPair(): SessionCrypto.IdentityKeyPair = identity

  override suspend fun getToken(receiverId: String): ByteArray? = tokens[receiverId]?.copyOf()

  override suspend fun savePairedReceiver(receiver: PairedReceiver, pairingToken: ByteArray) {
    receivers[receiver.id] = receiver
    tokens[receiver.id] = pairingToken.copyOf()
    _pairedReceivers.value =
      receivers.values.sortedByDescending { it.lastConnectedEpochMs }
  }

  override suspend fun updateLastConnected(receiverId: String, timestampEpochMs: Long) {
    val existing = receivers[receiverId] ?: return
    receivers[receiverId] = existing.copy(lastConnectedEpochMs = timestampEpochMs)
    _pairedReceivers.value =
      receivers.values.sortedByDescending { it.lastConnectedEpochMs }
  }

  override suspend fun removeReceiver(receiverId: String) {
    receivers.remove(receiverId)
    tokens.remove(receiverId)
    _pairedReceivers.value =
      receivers.values.sortedByDescending { it.lastConnectedEpochMs }
  }

  override suspend fun clearAll() {
    receivers.clear()
    tokens.clear()
    _pairedReceivers.value = emptyList()
  }
}
