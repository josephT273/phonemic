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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Observable capture lifecycle. The UI must never show a live stream while capture is not
 * [Active]. A terminal [Failed] state always follows a capture worker that has stopped.
 */
sealed interface AudioCaptureState {
  data object Idle : AudioCaptureState

  data object Starting : AudioCaptureState

  data object Active : AudioCaptureState

  data class Recovering(val reason: String) : AudioCaptureState

  data class Failed(
    val reason: String,
    val errorCode: Int? = null,
    val recoverable: Boolean = false,
  ) : AudioCaptureState
}

interface AudioCaptureEngine {
  val levelMetrics: StateFlow<AudioLevelMetrics>
  val encodedFrames: Flow<EncodedAudioFrame>
  val bufferSnapshot: StateFlow<AudioBufferSnapshot>
  val captureState: StateFlow<AudioCaptureState>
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

  /** Serializes start() and stop() so a recorder is never released while another call uses it. */
  private val lifecycleMutex = Mutex()

  /** Guards ownership of AudioRecord, effects and encoder. */
  private val hardwareMutex = Mutex()

  private var captureJob: Job? = null
  private val running = AtomicBoolean(false)
  private val sequenceCounter = AtomicLong(0L)

  @Volatile private var currentConfig: AudioConfig = AudioConfig()

  @Volatile private var audioRecord: AudioRecord? = null
  private var noiseSuppressor: NoiseSuppressor? = null
  private var echoCanceler: AcousticEchoCanceler? = null
  private var automaticGainControl: AutomaticGainControl? = null

  @Volatile private var encoder: AudioFrameEncoder? = null

  private val ringBuffer = OutgoingAudioRingBuffer(capacity = 16)

  private val _levelMetrics = MutableStateFlow(AudioLevelMetrics.SILENT)
  override val levelMetrics: StateFlow<AudioLevelMetrics> = _levelMetrics.asStateFlow()

  private val _captureState = MutableStateFlow<AudioCaptureState>(AudioCaptureState.Idle)
  override val captureState: StateFlow<AudioCaptureState> = _captureState.asStateFlow()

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
    lifecycleMutex.withLock {
      stopLocked()
      currentConfig = config
      sequenceCounter.set(0L)
      ringBuffer.clear()
      _captureState.value = AudioCaptureState.Starting

      val record =
        try {
          createRecorder(config)
        } catch (e: Exception) {
          _captureState.value =
            AudioCaptureState.Failed(
              reason = e.message ?: "Could not open the microphone",
              recoverable = false,
            )
          diagnostics.error("Audio", "Microphone startup failed", e.message)
          throw e
        }

      try {
        configureHardwareEffects(record.audioSessionId, config)
        val activeEncoder = encoderFactory(config)
        hardwareMutex.withLock {
          audioRecord = record
          encoder = activeEncoder
        }
        record.startRecording()
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
          throw IllegalStateException("AudioRecord did not enter the recording state")
        }
        running.set(true)
        _captureState.value = AudioCaptureState.Active
        diagnostics.info(
          "Audio",
          "Started capture: ${config.sampleRate.label}, ${config.frameDurationMs.label}, codec=${activeEncoder.activeCodec.displayName}",
        )
        captureJob = scope.launch { captureLoop(config) }
      } catch (e: Exception) {
        running.set(false)
        hardwareMutex.withLock { releaseHardwareLocked() }
        _captureState.value =
          AudioCaptureState.Failed(
            reason = e.message ?: "Microphone startup failed",
            recoverable = false,
          )
        diagnostics.error("Audio", "Microphone startup failed", e.message)
        throw e
      }
    }
  }

  @SuppressLint("MissingPermission")
  private fun createRecorder(config: AudioConfig): AudioRecord {
    val minBufBytes =
      AudioRecord.getMinBufferSize(
        config.sampleRate.hz,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
      )
    if (minBufBytes <= 0) {
      throw IllegalStateException(
        "AudioRecord rejected ${config.sampleRate.hz} Hz (min buffer size $minBufBytes)"
      )
    }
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

    val record =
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
        .build()

    if (record.state != AudioRecord.STATE_INITIALIZED) {
      record.release()
      throw IllegalStateException("AudioRecord failed to initialize at ${config.sampleRate.hz} Hz")
    }
    return record
  }

  private suspend fun captureLoop(startConfig: AudioConfig) {
    val pcmBuffer = ShortArray(startConfig.samplesPerFrame)
    var deadObjectRecoveries = 0
    var terminalFailure: CaptureFailure? = null

    while (kotlinx.coroutines.currentCoroutineContext().isActive && running.get()) {
      val record = audioRecord ?: break
      val readSamples =
        try {
          record.read(pcmBuffer, 0, pcmBuffer.size, AudioRecord.READ_BLOCKING)
        } catch (e: Exception) {
          terminalFailure =
            CaptureFailure(e.message ?: "Microphone read failed", null, recoverable = false)
          break
        }

      if (readSamples > 0) {
        processFrame(pcmBuffer, readSamples)
      } else if (readSamples < 0) {
        if (!running.get()) break
        val reason = describeReadError(readSamples)
        diagnostics.error("Audio", "AudioRecord read error $readSamples ($reason)")
        val recoverable = readSamples == AudioRecord.ERROR_DEAD_OBJECT
        if (recoverable && deadObjectRecoveries < MAX_DEAD_OBJECT_RECOVERIES) {
          deadObjectRecoveries++
          _captureState.value = AudioCaptureState.Recovering(reason)
          val recovered = recoverRecorder()
          if (recovered) {
            _captureState.value = AudioCaptureState.Active
            diagnostics.info("Audio", "AudioRecord session recovered after $reason")
            continue
          }
        }
        terminalFailure = CaptureFailure(reason, readSamples, recoverable = recoverable)
        break
      }
    }

    if (terminalFailure == null && running.get()) {
      // The worker ended without an explicit error (for example a released stream). Do not leave
      // the stream in a live-looking state.
      terminalFailure =
        CaptureFailure("Microphone capture stopped unexpectedly", null, recoverable = false)
    }

    running.set(false)
    hardwareMutex.withLock { releaseHardwareLocked() }
    _levelMetrics.value = AudioLevelMetrics.SILENT
    _bufferSnapshot.value = AudioBufferSnapshot()

    val failure = terminalFailure
    if (failure != null) {
      _captureState.value =
        AudioCaptureState.Failed(
          reason = failure.reason,
          errorCode = failure.errorCode,
          recoverable = failure.recoverable,
        )
      diagnostics.error(
        "Audio",
        "Capture stopped: ${failure.reason}",
        failure.errorCode?.let { "AudioRecord code $it" },
      )
    } else if (running.get().not() && _captureState.value !is AudioCaptureState.Failed) {
      _captureState.value = AudioCaptureState.Idle
    }
  }

  private suspend fun processFrame(pcmBuffer: ShortArray, readSamples: Int) {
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
    val activeEncoder = encoder ?: return
    val encodedBytes =
      if (cfg.muted) {
        ByteArray(0)
      } else {
        try {
          activeEncoder.encode(pcmBuffer, readSamples, timestampMicros)
        } catch (e: Exception) {
          diagnostics.error("Audio", "Encoder failed on a frame", e.message)
          return
        }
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
  }

  /**
   * Recreates AudioRecord, its native effects and the encoder after a recoverable session loss.
   * Runs in the capture worker so start/stop ownership stays serialized by [hardwareMutex].
   */
  private suspend fun recoverRecorder(): Boolean =
    hardwareMutex.withLock {
      if (!running.get()) return@withLock false
      val cfg = currentConfig
      releaseHardwareLocked()
      try {
        val record = createRecorder(cfg)
        configureHardwareEffects(record.audioSessionId, cfg)
        val activeEncoder = encoderFactory(cfg)
        record.startRecording()
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
          record.release()
          return@withLock false
        }
        audioRecord = record
        encoder = activeEncoder
        true
      } catch (e: Exception) {
        diagnostics.error("Audio", "AudioRecord recovery failed", e.message)
        false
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
    lifecycleMutex.withLock { stopLocked() }
  }

  private suspend fun stopLocked() {
    val wasRunning = running.getAndSet(false)
    // Unblock a pending blocking read before joining the worker.
    runCatching { audioRecord?.stop() }
    captureJob?.cancelAndJoin()
    captureJob = null
    hardwareMutex.withLock { releaseHardwareLocked() }
    ringBuffer.clear()
    _levelMetrics.value = AudioLevelMetrics.SILENT
    _bufferSnapshot.value = AudioBufferSnapshot()
    if (wasRunning || _captureState.value !is AudioCaptureState.Idle) {
      _captureState.value = AudioCaptureState.Idle
    }
  }

  private fun releaseHardwareLocked() {
    val record = audioRecord
    audioRecord = null
    runCatching { record?.stop() }
    runCatching { record?.release() }
    releaseEffects()
    runCatching { encoder?.release() }
    encoder = null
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

  private fun describeReadError(code: Int): String =
    when (code) {
      AudioRecord.ERROR_DEAD_OBJECT -> "audio session invalidated (ERROR_DEAD_OBJECT)"
      AudioRecord.ERROR_INVALID_OPERATION -> "invalid operation (ERROR_INVALID_OPERATION)"
      AudioRecord.ERROR_BAD_VALUE -> "bad value (ERROR_BAD_VALUE)"
      AudioRecord.ERROR -> "generic recorder error (ERROR)"
      else -> "unknown recorder error $code"
    }

  private data class CaptureFailure(
    val reason: String,
    val errorCode: Int?,
    val recoverable: Boolean,
  )

  private companion object {
    const val MAX_DEAD_OBJECT_RECOVERIES = 1
  }
}
