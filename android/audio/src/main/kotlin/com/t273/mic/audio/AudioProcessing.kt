package com.t273.mic.audio

import com.t273.mic.core.model.AudioCodec
import com.t273.mic.core.model.AudioConfig
import com.t273.mic.core.model.AudioLevelMetrics
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

data class EncodedAudioFrame(
  val sequence: Long,
  val timestampMicros: Long,
  val codec: AudioCodec,
  val sampleCount: Int,
  val payload: ByteArray,
  val isMuted: Boolean,
) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is EncodedAudioFrame) return false
    return sequence == other.sequence &&
      timestampMicros == other.timestampMicros &&
      codec == other.codec &&
      sampleCount == other.sampleCount &&
      isMuted == other.isMuted &&
      payload.contentEquals(other.payload)
  }

  override fun hashCode(): Int {
    var result = sequence.hashCode()
    result = 31 * result + timestampMicros.hashCode()
    result = 31 * result + codec.hashCode()
    result = 31 * result + sampleCount
    result = 31 * result + payload.contentHashCode()
    return result
  }
}

data class AudioBufferSnapshot(
  val capacityFrames: Int = 16,
  val queuedFrames: Int = 0,
  val underruns: Long = 0L,
  val overruns: Long = 0L,
) {
  val fillPercent: Float
    get() = if (capacityFrames <= 0) 0f else (queuedFrames.toFloat() / capacityFrames) * 100f
}

/**
 * Single-stage DSP gain, soft limiter, and dBFS / clipping meter.
 * Designed to process raw PCM-16 mono frames without adding extra colorization or latency.
 */
object PcmAudioProcessor {
  private const val MIN_DBFS = -60f
  private const val MAX_SHORT_F = 32767f

  fun dbToLinear(db: Float): Float = 10.0.pow((db / 20.0)).toFloat()

  fun processFrame(
    samples: ShortArray,
    sampleCount: Int,
    gainDb: Float,
    muted: Boolean,
    timestampMs: Long,
  ): AudioLevelMetrics {
    if (sampleCount <= 0) return AudioLevelMetrics.SILENT

    if (muted) {
      for (i in 0 until sampleCount) {
        samples[i] = 0
      }
      return AudioLevelMetrics(
        rmsDbfs = MIN_DBFS,
        peakDbfs = MIN_DBFS,
        normalizedLevel = 0f,
        isClipping = false,
        timestampMs = timestampMs,
      )
    }

    val gainLinear = dbToLinear(gainDb.coerceIn(-12f, 18f))
    var sumSquares = 0.0
    var maxAbs = 0f
    var clipped = false

    for (i in 0 until sampleCount) {
      val inputNorm = samples[i].toFloat() / 32768f
      var amplified = inputNorm * gainLinear
      if (abs(amplified) >= 0.995f) {
        clipped = true
      }
      // Soft knee limiter above 0.90 FS to avoid harsh wrap-around distortion
      if (abs(amplified) > 0.90f) {
        val sign = if (amplified >= 0f) 1f else -1f
        val excess = abs(amplified) - 0.90f
        amplified = sign * (0.90f + 0.099f * tanh((excess / 0.10f).toDouble()).toFloat())
      }
      val clamped = amplified.coerceIn(-1f, 1f)
      val outSample = (clamped * MAX_SHORT_F).toInt().coerceIn(-32768, 32767).toShort()
      samples[i] = outSample

      val absVal = abs(clamped)
      if (absVal > maxAbs) maxAbs = absVal
      sumSquares += (clamped * clamped)
    }

    val rms = sqrt(sumSquares / sampleCount).toFloat()
    val rmsDbfs = amplitudeToDbfs(rms)
    val peakDbfs = amplitudeToDbfs(maxAbs)
    val normalized = ((rmsDbfs - MIN_DBFS) / -MIN_DBFS).coerceIn(0f, 1f)

    return AudioLevelMetrics(
      rmsDbfs = rmsDbfs,
      peakDbfs = peakDbfs,
      normalizedLevel = normalized,
      isClipping = clipped,
      timestampMs = timestampMs,
    )
  }

  fun amplitudeToDbfs(amplitude: Float): Float {
    if (amplitude <= 1e-4f) return MIN_DBFS
    return (20f * log10(amplitude)).coerceIn(MIN_DBFS, 0f)
  }

  fun shortsToLittleEndianBytes(samples: ShortArray, sampleCount: Int): ByteArray {
    val bytes = ByteArray(sampleCount * 2)
    for (i in 0 until sampleCount) {
      val s = samples[i].toInt()
      bytes[i * 2] = (s and 0xFF).toByte()
      bytes[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
    }
    return bytes
  }
}

/**
 * Thread-safe bounded ring buffer for outgoing encoded audio frames with drop-oldest policy
 * under backpressure so latency never snowballs.
 */
class OutgoingAudioRingBuffer(private val capacity: Int = 16) {
  private val queue = ArrayDeque<EncodedAudioFrame>(capacity)
  private var underruns: Long = 0L
  private var overruns: Long = 0L

  @Synchronized
  fun push(frame: EncodedAudioFrame): Boolean {
    var droppedOldest = false
    if (queue.size >= capacity) {
      queue.removeFirst()
      overruns++
      droppedOldest = true
    }
    queue.addLast(frame)
    return !droppedOldest
  }

  @Synchronized
  fun poll(): EncodedAudioFrame? {
    val item = queue.removeFirstOrNull()
    if (item == null) underruns++
    return item
  }

  @Synchronized
  fun clear() {
    queue.clear()
  }

  @Synchronized
  fun snapshot(): AudioBufferSnapshot =
    AudioBufferSnapshot(
      capacityFrames = capacity,
      queuedFrames = queue.size,
      underruns = underruns,
      overruns = overruns,
    )
}
