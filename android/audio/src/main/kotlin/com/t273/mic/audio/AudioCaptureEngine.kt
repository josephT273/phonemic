package com.t273.mic.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import com.t273.mic.core.model.AudioCodec
import com.t273.mic.core.model.AudioConfig
import com.t273.mic.core.model.AudioLevelMetrics
import com.t273.mic.core.model.AudioSourceMode
import com.t273.mic.diagnostics.DiagnosticsRecorder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

interface AudioCaptureEngine {
  val levelMetrics: StateFlow<AudioLevelMetrics>
  val encodedFrames: Flow<EncodedAudioFrame>
  val bufferSnapshot: StateFlow<AudioBufferSnapshot>
  val activeCodec: AudioCodec

  suspend fun start(config: AudioConfig)

  fun updateConfig(config: AudioConfig)

  suspend fun stop()
}

class AndroidAudioCaptureEngine(
  private val diagnostics: DiagnosticsRecorder,
  private val encoderFactory: (AudioConfig) -> AudioFrameEncoder = { cfg ->
    MediaCodecOpusEncoder(cfg, diagnostics)
  },
) : AudioCaptureEngine {

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var captureJob: Job? = null
  private val running = AtomicBoolean(false)
  private val sequenceCounter = AtomicLong(0L)

  @Volatile private var currentConfig: AudioConfig = AudioConfig()

  private var audioRecord: AudioRecord? = null
  private var noiseSuppressor: NoiseSuppressor? = null
  private var echoCanceler: AcousticEchoCanceler? = null
  private var automaticGainControl: AutomaticGainControl? = null
  private var encoder: AudioFrameEncoder? = null

  private val ringBuffer = OutgoingAudioRingBuffer(capacity = 16)

  private val _levelMetrics = MutableStateFlow(AudioLevelMetrics.SILENT)
  override val levelMetrics: StateFlow<AudioLevelMetrics> = _levelMetrics.asStateFlow()

  private val _encodedFrames =
    MutableSharedFlow<EncodedAudioFrame>(
      replay = 0,
      extraBufferCapacity = 32,
      onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
  override val encodedFrames: Flow<EncodedAudioFrame> = _encodedFrames.asSharedFlow()

  private val _bufferSnapshot = MutableStateFlow(AudioBufferSnapshot())
  override val bufferSnapshot: StateFlow<AudioBufferSnapshot> = _bufferSnapshot.asStateFlow()

  override val activeCodec: AudioCodec
    get() = encoder?.activeCodec ?: currentConfig.preferredCodec

  @SuppressLint("MissingPermission")
  override suspend fun start(config: AudioConfig) {
    stop()
    currentConfig = config
    sequenceCounter.set(0L)
    ringBuffer.clear()

    val minBufBytes =
      AudioRecord.getMinBufferSize(
        config.sampleRate.hz,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
      )
    val frameBytes = config.bytesPerPcmFrame
    val bufferSize = maxOf(minBufBytes, frameBytes * 4)

    val audioSource =
      when (config.sourceMode) {
        AudioSourceMode.VOICE_COMMUNICATION -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
        AudioSourceMode.RAW_MIC -> MediaRecorder.AudioSource.MIC
        AudioSourceMode.UNPROCESSED ->
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            MediaRecorder.AudioSource.UNPROCESSED
          } else {
            MediaRecorder.AudioSource.MIC
          }
      }

    val builder =
      AudioRecord.Builder()
        .setAudioSource(audioSource)
        .setAudioFormat(
          AudioFormat.Builder()
            .setSampleRate(config.sampleRate.hz)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        )
        .setBufferSizeInBytes(bufferSize)

    val record = builder.build()
    if (record.state != AudioRecord.STATE_INITIALIZED) {
      record.release()
      throw IllegalStateException("AudioRecord failed to initialize at ${config.sampleRate.hz} Hz")
    }

    configureHardwareEffects(record.audioSessionId, config)
    val activeEncoder = encoderFactory(config)
    audioRecord = record
    encoder = activeEncoder

    record.startRecording()
    running.set(true)
    diagnostics.info(
      "Audio",
      "Started capture: ${config.sampleRate.label}, ${config.frameDurationMs.label}, codec=${activeEncoder.activeCodec.displayName}",
    )

    captureJob =
      scope.launch {
        val pcmBuffer = ShortArray(config.samplesPerFrame)
        while (isActive && running.get()) {
          val readSamples =
            record.read(pcmBuffer, 0, pcmBuffer.size, AudioRecord.READ_BLOCKING)
          if (readSamples > 0) {
            val cfg = currentConfig
            val nowMs = System.currentTimeMillis()
            val metrics =
              PcmAudioProcessor.processFrame(
                samples = pcmBuffer,
                sampleCount = readSamples,
                gainDb = cfg.inputGainDb,
                muted = cfg.muted,
                timestampMs = nowMs,
              )
            _levelMetrics.value = metrics

            val timestampMicros = System.nanoTime() / 1_000L
            val encodedBytes =
              if (cfg.muted) {
                ByteArray(0)
              } else {
                activeEncoder.encode(pcmBuffer, readSamples, timestampMicros)
              }

            if (encodedBytes.isNotEmpty() || cfg.muted) {
              val seq = sequenceCounter.incrementAndGet()
              val frame =
                EncodedAudioFrame(
                  sequence = seq,
                  timestampMicros = timestampMicros,
                  codec = activeEncoder.activeCodec,
                  sampleCount = readSamples,
                  payload = encodedBytes,
                  isMuted = cfg.muted,
                )
              ringBuffer.push(frame)
              ringBuffer.poll()?.let { ready -> _encodedFrames.emit(ready) }
              _bufferSnapshot.value = ringBuffer.snapshot()
            }
          } else if (readSamples < 0) {
            diagnostics.error("Audio", "AudioRecord read error code $readSamples")
            break
          }
        }
      }
  }

  override fun updateConfig(config: AudioConfig) {
    val prev = currentConfig
    currentConfig = config
    if (prev.noiseSuppressionEnabled != config.noiseSuppressionEnabled) {
      runCatching { noiseSuppressor?.enabled = config.noiseSuppressionEnabled }
    }
    if (prev.echoCancellationEnabled != config.echoCancellationEnabled) {
      runCatching { echoCanceler?.enabled = config.echoCancellationEnabled }
    }
    if (prev.automaticGainControlEnabled != config.automaticGainControlEnabled) {
      runCatching { automaticGainControl?.enabled = config.automaticGainControlEnabled }
    }
  }

  override suspend fun stop() {
    running.set(false)
    captureJob?.cancel()
    captureJob = null
    runCatching { audioRecord?.stop() }
    runCatching { audioRecord?.release() }
    audioRecord = null
    releaseEffects()
    runCatching { encoder?.release() }
    encoder = null
    ringBuffer.clear()
    _levelMetrics.value = AudioLevelMetrics.SILENT
    _bufferSnapshot.value = AudioBufferSnapshot()
  }

  private fun configureHardwareEffects(sessionId: Int, config: AudioConfig) {
    releaseEffects()
    if (NoiseSuppressor.isAvailable()) {
      noiseSuppressor =
        NoiseSuppressor.create(sessionId)?.apply {
          enabled = config.noiseSuppressionEnabled
        }
    }
    if (AcousticEchoCanceler.isAvailable()) {
      echoCanceler =
        AcousticEchoCanceler.create(sessionId)?.apply {
          enabled = config.echoCancellationEnabled
        }
    }
    if (AutomaticGainControl.isAvailable()) {
      automaticGainControl =
        AutomaticGainControl.create(sessionId)?.apply {
          enabled = config.automaticGainControlEnabled
        }
    }
  }

  private fun releaseEffects() {
    runCatching { noiseSuppressor?.release() }
    runCatching { echoCanceler?.release() }
    runCatching { automaticGainControl?.release() }
    noiseSuppressor = null
    echoCanceler = null
    automaticGainControl = null
  }
}
