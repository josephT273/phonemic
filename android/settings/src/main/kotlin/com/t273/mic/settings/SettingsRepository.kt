package com.t273.mic.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.t273.mic.core.model.AudioCodec
import com.t273.mic.core.model.AudioConfig
import com.t273.mic.core.model.AudioSourceMode
import com.t273.mic.core.model.FrameDurationMs
import com.t273.mic.core.model.OpusBitrate
import com.t273.mic.core.model.SampleRate
import com.t273.mic.core.model.TransportSelectionMode
import com.t273.mic.core.model.TransportType
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

enum class AppThemeMode {
  SYSTEM,
  LIGHT,
  DARK,
}

data class PhoneMicSettings(
  val deviceId: String = UUID.randomUUID().toString(),
  val audioConfig: AudioConfig = AudioConfig(),
  val transportSelectionMode: TransportSelectionMode = TransportSelectionMode.AUTO,
  val manualTransport: TransportType = TransportType.USB,
  val transportPriority: List<TransportType> =
    listOf(TransportType.USB, TransportType.WIFI, TransportType.BLUETOOTH),
  val autoReconnect: Boolean = true,
  val localNetworkOnly: Boolean = true,
  val preferUdpAudioOverWifi: Boolean = true,
  val bluetoothEnabled: Boolean = true,
  val selectedReceiverId: String? = null,
  val themeMode: AppThemeMode = AppThemeMode.SYSTEM,
)

interface SettingsRepository {
  val settings: StateFlow<PhoneMicSettings>

  suspend fun updateAudioConfig(transform: (AudioConfig) -> AudioConfig)

  suspend fun updateTransportSettings(transform: (PhoneMicSettings) -> PhoneMicSettings)

  suspend fun setSelectedReceiverId(receiverId: String?)
}

private val Context.phoneMicDataStore: DataStore<Preferences> by
  preferencesDataStore(name = "phonemic_settings")

class DataStoreSettingsRepository(context: Context) : SettingsRepository {
  private val dataStore = context.applicationContext.phoneMicDataStore
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  private val _settings = MutableStateFlow(PhoneMicSettings())
  override val settings: StateFlow<PhoneMicSettings> = _settings.asStateFlow()

  init {
    scope.launch {
      val initial = dataStore.data.map(::fromPreferences).first()
      if (initial.deviceId.isBlank()) {
        val generatedId = UUID.randomUUID().toString()
        dataStore.edit { it[KEY_DEVICE_ID] = generatedId }
      }
      dataStore.data.map(::fromPreferences).collect { parsed ->
        _settings.value = parsed
      }
    }
  }

  override suspend fun updateAudioConfig(transform: (AudioConfig) -> AudioConfig) {
    val updated = transform(_settings.value.audioConfig)
    dataStore.edit { prefs ->
      prefs[KEY_SAMPLE_RATE] = updated.sampleRate.name
      prefs[KEY_PREFERRED_CODEC] = updated.preferredCodec.name
      prefs[KEY_OPUS_BITRATE] = updated.opusBitrate.name
      prefs[KEY_FRAME_DURATION] = updated.frameDurationMs.name
      prefs[KEY_INPUT_GAIN_DB] = updated.inputGainDb
      prefs[KEY_NOISE_SUPPRESSION] = updated.noiseSuppressionEnabled
      prefs[KEY_ECHO_CANCELLATION] = updated.echoCancellationEnabled
      prefs[KEY_AUTO_GAIN] = updated.automaticGainControlEnabled
      prefs[KEY_SOURCE_MODE] = updated.sourceMode.name
      prefs[KEY_MUTED] = updated.muted
    }
  }

  override suspend fun updateTransportSettings(
    transform: (PhoneMicSettings) -> PhoneMicSettings
  ) {
    val updated = transform(_settings.value)
    dataStore.edit { prefs ->
      prefs[KEY_SELECTION_MODE] = updated.transportSelectionMode.name
      prefs[KEY_MANUAL_TRANSPORT] = updated.manualTransport.name
      prefs[KEY_PRIORITY_ORDER] = updated.transportPriority.joinToString(",") { it.name }
      prefs[KEY_AUTO_RECONNECT] = updated.autoReconnect
      prefs[KEY_LOCAL_ONLY] = updated.localNetworkOnly
      prefs[KEY_PREFER_UDP] = updated.preferUdpAudioOverWifi
      prefs[KEY_BT_ENABLED] = updated.bluetoothEnabled
      prefs[KEY_THEME_MODE] = updated.themeMode.name
      if (updated.selectedReceiverId != null) {
        prefs[KEY_SELECTED_RECEIVER] = updated.selectedReceiverId
      } else {
        prefs.remove(KEY_SELECTED_RECEIVER)
      }
    }
  }

  override suspend fun setSelectedReceiverId(receiverId: String?) {
    updateTransportSettings { it.copy(selectedReceiverId = receiverId) }
  }

  private fun fromPreferences(prefs: Preferences): PhoneMicSettings {
    val deviceId = prefs[KEY_DEVICE_ID] ?: UUID.randomUUID().toString()
    val sampleRate =
      prefs[KEY_SAMPLE_RATE]?.let { runCatching { SampleRate.valueOf(it) }.getOrNull() }
        ?: SampleRate.HZ_48000
    val codec =
      prefs[KEY_PREFERRED_CODEC]?.let { runCatching { AudioCodec.valueOf(it) }.getOrNull() }
        ?: AudioCodec.OPUS
    val bitrate =
      prefs[KEY_OPUS_BITRATE]?.let { runCatching { OpusBitrate.valueOf(it) }.getOrNull() }
        ?: OpusBitrate.KBPS_64
    val frameDuration =
      prefs[KEY_FRAME_DURATION]?.let { runCatching { FrameDurationMs.valueOf(it) }.getOrNull() }
        ?: FrameDurationMs.MS_20
    val sourceMode =
      prefs[KEY_SOURCE_MODE]?.let { runCatching { AudioSourceMode.valueOf(it) }.getOrNull() }
        ?: AudioSourceMode.RAW_MIC

    val audioConfig =
      AudioConfig(
        sampleRate = sampleRate,
        preferredCodec = codec,
        opusBitrate = bitrate,
        frameDurationMs = frameDuration,
        inputGainDb = prefs[KEY_INPUT_GAIN_DB] ?: 0f,
        noiseSuppressionEnabled = prefs[KEY_NOISE_SUPPRESSION] ?: true,
        echoCancellationEnabled = prefs[KEY_ECHO_CANCELLATION] ?: false,
        automaticGainControlEnabled = prefs[KEY_AUTO_GAIN] ?: false,
        sourceMode = sourceMode,
        muted = prefs[KEY_MUTED] ?: false,
      )

    val mode =
      prefs[KEY_SELECTION_MODE]?.let {
        runCatching { TransportSelectionMode.valueOf(it) }.getOrNull()
      } ?: TransportSelectionMode.AUTO
    val manual =
      prefs[KEY_MANUAL_TRANSPORT]?.let { runCatching { TransportType.valueOf(it) }.getOrNull() }
        ?: TransportType.USB
    val priority =
      prefs[KEY_PRIORITY_ORDER]
        ?.split(",")
        ?.mapNotNull { runCatching { TransportType.valueOf(it) }.getOrNull() }
        ?.distinct()
        ?.takeIf { it.size == TransportType.entries.size }
        ?: listOf(TransportType.USB, TransportType.WIFI, TransportType.BLUETOOTH)

    return PhoneMicSettings(
      deviceId = deviceId,
      audioConfig = audioConfig,
      transportSelectionMode = mode,
      manualTransport = manual,
      transportPriority = priority,
      autoReconnect = prefs[KEY_AUTO_RECONNECT] ?: true,
      localNetworkOnly = prefs[KEY_LOCAL_ONLY] ?: true,
      preferUdpAudioOverWifi = prefs[KEY_PREFER_UDP] ?: true,
      bluetoothEnabled = prefs[KEY_BT_ENABLED] ?: true,
      selectedReceiverId = prefs[KEY_SELECTED_RECEIVER],
      themeMode =
        prefs[KEY_THEME_MODE]?.let { runCatching { AppThemeMode.valueOf(it) }.getOrNull() }
          ?: AppThemeMode.SYSTEM,
    )
  }

  private companion object {
    val KEY_DEVICE_ID = stringPreferencesKey("device_id")
    val KEY_SAMPLE_RATE = stringPreferencesKey("sample_rate")
    val KEY_PREFERRED_CODEC = stringPreferencesKey("preferred_codec")
    val KEY_OPUS_BITRATE = stringPreferencesKey("opus_bitrate")
    val KEY_FRAME_DURATION = stringPreferencesKey("frame_duration")
    val KEY_INPUT_GAIN_DB = floatPreferencesKey("input_gain_db")
    val KEY_NOISE_SUPPRESSION = booleanPreferencesKey("noise_suppression")
    val KEY_ECHO_CANCELLATION = booleanPreferencesKey("echo_cancellation")
    val KEY_AUTO_GAIN = booleanPreferencesKey("auto_gain")
    val KEY_SOURCE_MODE = stringPreferencesKey("source_mode")
    val KEY_MUTED = booleanPreferencesKey("muted")

    val KEY_SELECTION_MODE = stringPreferencesKey("selection_mode")
    val KEY_MANUAL_TRANSPORT = stringPreferencesKey("manual_transport")
    val KEY_PRIORITY_ORDER = stringPreferencesKey("priority_order")
    val KEY_AUTO_RECONNECT = booleanPreferencesKey("auto_reconnect")
    val KEY_LOCAL_ONLY = booleanPreferencesKey("local_only")
    val KEY_PREFER_UDP = booleanPreferencesKey("prefer_udp")
    val KEY_BT_ENABLED = booleanPreferencesKey("bt_enabled")
    val KEY_SELECTED_RECEIVER = stringPreferencesKey("selected_receiver")
    val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
  }
}

class InMemorySettingsRepository(
  initial: PhoneMicSettings = PhoneMicSettings(deviceId = "test-device-id")
) : SettingsRepository {
  private val _settings = MutableStateFlow(initial)
  override val settings: StateFlow<PhoneMicSettings> = _settings.asStateFlow()

  override suspend fun updateAudioConfig(transform: (AudioConfig) -> AudioConfig) {
    _settings.value = _settings.value.copy(audioConfig = transform(_settings.value.audioConfig))
  }

  override suspend fun updateTransportSettings(
    transform: (PhoneMicSettings) -> PhoneMicSettings
  ) {
    _settings.value = transform(_settings.value)
  }

  override suspend fun setSelectedReceiverId(receiverId: String?) {
    _settings.value = _settings.value.copy(selectedReceiverId = receiverId)
  }
}
