package com.example

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.t273.mic.core.model.ConnectionState
import com.t273.mic.core.model.MicStreamState
import com.t273.mic.core.model.ReceiverEndpoint
import com.t273.mic.core.model.TransportType
import com.t273.mic.designsystem.theme.PhoneMicTheme
import com.t273.mic.ui.PhoneMicUiState
import com.t273.mic.ui.PhonemicPairingDialog
import com.t273.mic.ui.screens.MicrophoneScreen
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Compose checks for the redesigned screens. These tests are intentionally not executed as part of
 * the implementation task that added them; run them with a connected device or Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h891dp-xxhdpi")
class PhonemicUiTest {

  @get:Rule val composeTestRule = createComposeRule()

  private val receiver =
    ReceiverEndpoint(
      id = "rx-test",
      name = "Studio MacBook Pro",
      transportType = TransportType.WIFI,
      host = "192.168.1.42",
      isTrusted = true,
    )

  @Test
  fun `microphone error state does not look live and offers recovery`() {
    composeTestRule.setContent {
      PhoneMicTheme {
        MicrophoneScreen(
          state =
            PhoneMicUiState(
              micStreamState = MicStreamState.ERROR,
              connectionState = ConnectionState.Disconnected,
            ),
          hasMicPermission = true,
          onRequestMicPermission = {},
          onToggleStreaming = {},
          onToggleMute = {},
          onOpenComputers = {},
          onOpenSettings = {},
          onOpenAudioSettings = {},
        )
      }
    }

    composeTestRule.onNodeWithText("Microphone needs attention").assertIsDisplayed()
    composeTestRule.onNodeWithTag("stream_toggle_button").performClick()
    composeTestRule.onNodeWithText("Try again").assertIsDisplayed()
  }

  @Test
  fun `microphone idle state shows start action and mute stays available`() {
    composeTestRule.setContent {
      PhoneMicTheme {
        MicrophoneScreen(
          state =
            PhoneMicUiState(
              micStreamState = MicStreamState.IDLE,
              connectionState =
                ConnectionState.Connected(
                  receiver = receiver,
                  transport = TransportType.WIFI,
                  encrypted = true,
                  negotiatedCodec = com.t273.mic.core.model.AudioCodec.OPUS,
                  sampleRateHz = 48_000,
                  connectedSinceEpochMs = System.currentTimeMillis(),
                ),
            ),
          hasMicPermission = true,
          onRequestMicPermission = {},
          onToggleStreaming = {},
          onToggleMute = {},
          onOpenComputers = {},
          onOpenSettings = {},
          onOpenAudioSettings = {},
        )
      }
    }

    composeTestRule.onNodeWithText("Start Microphone").assertIsDisplayed()
    composeTestRule.onNodeWithTag("mute_button").assertIsDisplayed()
  }

  @Test
  fun `pairing dialog shows six digit code and actions from any screen`() {
    var confirmed = false
    var cancelled = false
    composeTestRule.setContent {
      PhoneMicTheme {
        PhonemicPairingDialog(
          pairing =
            ConnectionState.PairingRequired(
              receiver = receiver,
              transport = TransportType.WIFI,
              verificationCode = "482917",
              challengeHex = "fingerprint",
            ),
          onConfirm = { confirmed = true },
          onCancel = { cancelled = true },
        )
      }
    }

    composeTestRule.onNodeWithTag("pairing_dialog").assertIsDisplayed()
    composeTestRule.onNodeWithText("482  917").assertIsDisplayed()
    composeTestRule.onNodeWithTag("confirm_pairing_button").performClick()
    assertTrue(confirmed)
    assertTrue(!cancelled)
  }
}
