package com.t273.mic.audio

import com.t273.mic.core.model.AudioCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioProcessingTest {

  @Test
  fun `muted frame zeros all samples and reports silent level`() {
    val samples = ShortArray(960) { 12_000 }
    val metrics =
      PcmAudioProcessor.processFrame(
        samples = samples,
        sampleCount = samples.size,
        gainDb = 12f,
        muted = true,
        timestampMs = 100L,
      )

    assertTrue(samples.all { it == 0.toShort() })
    assertEquals(0f, metrics.normalizedLevel, 0.001f)
    assertFalse(metrics.isClipping)
  }

  @Test
  fun `excessive positive gain triggers clipping detection and soft limits output`() {
    val samples = ShortArray(480) { 28_000 }
    val metrics =
      PcmAudioProcessor.processFrame(
        samples = samples,
        sampleCount = samples.size,
        gainDb = 12f,
        muted = false,
        timestampMs = 200L,
      )

    assertTrue(metrics.isClipping)
    assertTrue(metrics.normalizedLevel > 0.8f)
    assertTrue(samples.all { it <= Short.MAX_VALUE && it >= Short.MIN_VALUE })
  }

  @Test
  fun `ring buffer drops oldest frame on overrun and counts underruns`() {
    val buffer = OutgoingAudioRingBuffer(capacity = 2)
    val f1 = EncodedAudioFrame(1, 10, AudioCodec.OPUS, 960, byteArrayOf(1), false)
    val f2 = EncodedAudioFrame(2, 20, AudioCodec.OPUS, 960, byteArrayOf(2), false)
    val f3 = EncodedAudioFrame(3, 30, AudioCodec.OPUS, 960, byteArrayOf(3), false)

    assertTrue(buffer.push(f1))
    assertTrue(buffer.push(f2))
    assertFalse(buffer.push(f3))

    assertEquals(2L, buffer.poll()?.sequence)
    assertEquals(3L, buffer.poll()?.sequence)
    assertEquals(null, buffer.poll())

    val snap = buffer.snapshot()
    assertEquals(1L, snap.overruns)
    assertEquals(1L, snap.underruns)
  }
}
