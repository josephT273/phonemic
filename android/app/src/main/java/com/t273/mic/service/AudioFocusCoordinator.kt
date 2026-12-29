package com.t273.mic.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import com.t273.mic.diagnostics.DiagnosticsRecorder

enum class FocusEvent {
  GAINED,
  TRANSIENT_LOST,
  PERMANENTLY_LOST,
}

class AudioFocusCoordinator(
  context: Context,
  private val diagnostics: DiagnosticsRecorder,
) {
  private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
  private var focusRequest: AudioFocusRequest? = null

  @Volatile private var holdingFocus = false

  fun requestFocus(onFocusEvent: (FocusEvent) -> Unit): Boolean {
    if (holdingFocus) return true

    val attrs =
      AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    val req =
      AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attrs)
        .setWillPauseWhenDucked(false)
        .setOnAudioFocusChangeListener { change ->
          when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
              diagnostics.info("AudioFocus", "Audio focus regained")
              onFocusEvent(FocusEvent.GAINED)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
              diagnostics.warn("AudioFocus", "Transient audio focus loss (e.g. incoming call)")
              onFocusEvent(FocusEvent.TRANSIENT_LOST)
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
              diagnostics.warn("AudioFocus", "Permanent audio focus loss")
              holdingFocus = false
              onFocusEvent(FocusEvent.PERMANENTLY_LOST)
            }
          }
        }
        .build()

    focusRequest = req
    val result = audioManager.requestAudioFocus(req)
    val granted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    if (granted) {
      holdingFocus = true
    } else {
      focusRequest = null
      diagnostics.warn("AudioFocus", "Audio focus request denied (code $result)")
    }
    return granted
  }

  fun abandonFocus() {
    if (!holdingFocus) {
      focusRequest = null
      return
    }
    focusRequest?.let { req ->
      runCatching { audioManager.abandonAudioFocusRequest(req) }
    }
    focusRequest = null
    holdingFocus = false
  }
}
