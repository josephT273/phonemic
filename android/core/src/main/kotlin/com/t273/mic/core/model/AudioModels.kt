package com.t273.mic.core.model

enum class SampleRate(val hz: Int, val label: String) {
  HZ_16000(16_000, "16 kHz"),
  HZ_24000(24_000, "24 kHz"),
  HZ_48000(48_000, "48 kHz"),
}

enum class OpusBitrate(val bps: Int, val label: String) {
  KBPS_24(24_000, "24 kbps"),
  KBPS_48(48_000, "48 kbps"),
  KBPS_64(64_000, "64 kbps"),
  KBPS_96(96_000, "96 kbps"),
  KBPS_128(128_000, "128 kbps"),
}

enum class FrameDurationMs(val ms: Int, val label: String) {
  MS_10(10, "10 ms"),
  MS_20(20, "20 ms"),
}

enum class AudioCodec(val wireCode: Byte, val displayName: String) {
  OPUS(0x01, "Opus"),
  PCM_16(0x02, "PCM 16-bit"),
}

enum class AudioSourceMode(val label: String, val description: String) {
  VOICE_COMMUNICATION(
    "Voice Communication",
    "Tuned for speech with hardware acoustic echo cancellation and noise suppression",
  ),
  RAW_MIC(
    "Studio Mic",
    "Direct microphone path with minimal OS coloring",
  ),
  UNPROCESSED(
    "Unprocessed",
    "Unprocessed capture where hardware supports flat frequency response",
  ),
}

enum class AudioQualityPreset(val label: String, val description: String) {
  CLEAR_VOICE(
    "Clear voice",
    "Balanced clarity and low delay for calls, Discord and Zoom.",
  ),
  STUDIO(
    "Studio",
    "Higher bitrate with hardware processing off for recording and streaming.",
  ),
  BATTERY_SAVER(
    "Battery & data saver",
    "Lower sample rate and bitrate for long calls on Wi-Fi or Bluetooth.",
  ),
}

data class AudioConfig(
  val sampleRate: SampleRate = SampleRate.HZ_48000,
  val channelCount: Int = 1,
  val preferredCodec: AudioCodec = AudioCodec.OPUS,
  val opusBitrate: OpusBitrate = OpusBitrate.KBPS_64,
  val frameDurationMs: FrameDurationMs = FrameDurationMs.MS_20,
  val inputGainDb: Float = 0f,
  val noiseSuppressionEnabled: Boolean = true,
  val echoCancellationEnabled: Boolean = false,
  val automaticGainControlEnabled: Boolean = false,
  val sourceMode: AudioSourceMode = AudioSourceMode.RAW_MIC,
  val muted: Boolean = false,
) {
  val samplesPerFrame: Int
    get() = (sampleRate.hz * frameDurationMs.ms) / 1000

  val bytesPerPcmFrame: Int
    get() = samplesPerFrame * channelCount * 2
}

data class AudioLevelMetrics(
  val rmsDbfs: Float = -60f,
  val peakDbfs: Float = -60f,
  val normalizedLevel: Float = 0f,
  val isClipping: Boolean = false,
  val timestampMs: Long = 0L,
) {
  companion object {
    val SILENT = AudioLevelMetrics()
  }
}
