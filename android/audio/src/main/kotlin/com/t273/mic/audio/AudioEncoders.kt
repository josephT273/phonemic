package com.t273.mic.audio

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import com.t273.mic.core.model.AudioCodec
import com.t273.mic.core.model.AudioConfig
import com.t273.mic.diagnostics.DiagnosticsRecorder
import java.nio.ByteBuffer

interface AudioFrameEncoder {
  val activeCodec: AudioCodec

  fun encode(pcmSamples: ShortArray, sampleCount: Int, timestampMicros: Long): ByteArray

  fun release()
}

class Pcm16FrameEncoder : AudioFrameEncoder {
  override val activeCodec: AudioCodec = AudioCodec.PCM_16

  override fun encode(pcmSamples: ShortArray, sampleCount: Int, timestampMicros: Long): ByteArray =
    PcmAudioProcessor.shortsToLittleEndianBytes(pcmSamples, sampleCount)

  override fun release() = Unit
}

/**
 * Hardware/platform Opus encoder backed by Android MediaCodec (API 29+).
 * Falls back cleanly to Pcm16FrameEncoder when Opus encoding is unavailable or unconfigured.
 */
class MediaCodecOpusEncoder(
  private val config: AudioConfig,
  private val diagnostics: DiagnosticsRecorder,
) : AudioFrameEncoder {

  private var codec: MediaCodec? = null
  private val fallback = Pcm16FrameEncoder()
  private val pendingFrames = ArrayDeque<ByteArray>()

  override var activeCodec: AudioCodec = AudioCodec.PCM_16
    private set

  init {
    if (config.preferredCodec == AudioCodec.OPUS && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      initializeOpusCodec()
    } else if (config.preferredCodec == AudioCodec.OPUS) {
      diagnostics.warn(
        "Audio",
        "Platform Opus MediaCodec encoder requires Android 10+ (API 29); negotiating PCM 16-bit",
      )
    }
  }

  private fun initializeOpusCodec() {
    try {
      val format =
        MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_OPUS,
            config.sampleRate.hz,
            config.channelCount,
          )
          .apply {
            setInteger(MediaFormat.KEY_BIT_RATE, config.opusBitrate.bps)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, config.bytesPerPcmFrame * 2)
          }
      val codecName = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format)
      if (codecName == null) {
        diagnostics.warn("Audio", "No platform Opus encoder found; falling back to PCM 16-bit")
        return
      }
      val mc = MediaCodec.createByCodecName(codecName)
      mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
      mc.start()
      codec = mc
      activeCodec = AudioCodec.OPUS
      diagnostics.info(
        "Audio",
        "Initialized Opus encoder ($codecName) at ${config.sampleRate.label}, ${config.opusBitrate.label}",
      )
    } catch (e: Exception) {
      diagnostics.warn("Audio", "Opus MediaCodec init failed, using PCM 16-bit", e.message)
      runCatching { codec?.release() }
      codec = null
      activeCodec = AudioCodec.PCM_16
    }
  }

  override fun encode(pcmSamples: ShortArray, sampleCount: Int, timestampMicros: Long): ByteArray {
    val mc = codec ?: return fallback.encode(pcmSamples, sampleCount, timestampMicros)
    val pcmBytes = PcmAudioProcessor.shortsToLittleEndianBytes(pcmSamples, sampleCount)
    return try {
      val inIdx = mc.dequeueInputBuffer(2_000)
      if (inIdx >= 0) {
        val inBuf: ByteBuffer? = mc.getInputBuffer(inIdx)
        inBuf?.clear()
        inBuf?.put(pcmBytes)
        mc.queueInputBuffer(inIdx, 0, pcmBytes.size, timestampMicros, 0)
      }
      val info = MediaCodec.BufferInfo()
      var outIdx = mc.dequeueOutputBuffer(info, 2_000)
      while (outIdx >= 0) {
        val outBuf = mc.getOutputBuffer(outIdx)
        if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
          val chunk = ByteArray(info.size)
          outBuf.position(info.offset)
          outBuf.get(chunk)
          pendingFrames.addLast(chunk)
        }
        mc.releaseOutputBuffer(outIdx, false)
        outIdx = mc.dequeueOutputBuffer(info, 0)
      }
      pendingFrames.removeFirstOrNull() ?: ByteArray(0)
    } catch (e: Exception) {
      diagnostics.warn("Audio", "Opus encode error; switching to PCM 16-bit", e.message)
      release()
      fallback.encode(pcmSamples, sampleCount, timestampMicros)
    }
  }

  override fun release() {
    pendingFrames.clear()
    runCatching { codec?.stop() }
    runCatching { codec?.release() }
    codec = null
    activeCodec = AudioCodec.PCM_16
  }
}
