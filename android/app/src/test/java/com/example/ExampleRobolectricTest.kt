package com.example

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.t273.mic.service.PhoneMicForegroundService
import com.t273.mic.transport.wifi.WifiAudioTransport
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h891dp-xxhdpi")
class ExampleRobolectricTest {

  @get:Rule val composeTestRule = createAndroidComposeRule<MainActivity>()

  @Test
  fun `app identity permissions and microphone foreground service are configured`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    assertEquals("PhoneMic", context.getString(R.string.app_name))
    assertEquals("com.t273.mic", context.packageName)

    val pkgInfo =
      context.packageManager.getPackageInfo(
        context.packageName,
        PackageManager.GET_PERMISSIONS or PackageManager.GET_SERVICES,
      )
    val permissions = pkgInfo.requestedPermissions.orEmpty().toSet()
    assertTrue(permissions.contains(Manifest.permission.RECORD_AUDIO))
    assertTrue(permissions.contains(Manifest.permission.FOREGROUND_SERVICE))
    assertTrue(permissions.contains(Manifest.permission.FOREGROUND_SERVICE_MICROPHONE))

    val svcInfo =
      context.packageManager.getServiceInfo(
        ComponentName(context, PhoneMicForegroundService::class.java),
        PackageManager.GET_META_DATA,
      )
    assertTrue(
      (svcInfo.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0
    )
  }

  @Test
  fun `local network security filter allows private LAN and blocks public IPs`() {
    assertTrue(WifiAudioTransport.isLocalNetworkAddress(InetAddress.getByName("192.168.1.42")))
    assertTrue(WifiAudioTransport.isLocalNetworkAddress(InetAddress.getByName("10.0.0.15")))
    assertTrue(WifiAudioTransport.isLocalNetworkAddress(InetAddress.getByName("127.0.0.1")))
    assertFalse(WifiAudioTransport.isLocalNetworkAddress(InetAddress.getByName("8.8.8.8")))
  }

  @Test
  fun `navigation across all three main tabs works cleanly`() {
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("stream_toggle_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("mute_button").assertIsDisplayed()

    composeTestRule.onNodeWithTag("nav_computers").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithText("Manual IP connection").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("manual_ip_input").performTextInput("192.168.1.99")
    composeTestRule.onNodeWithTag("manual_connect_button").assertIsDisplayed()

    composeTestRule.onNodeWithTag("nav_settings").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithText("Microphone & sound").assertIsDisplayed()

    composeTestRule.onNodeWithTag("nav_microphone").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("stream_toggle_button").assertIsDisplayed()
  }

  @Test
  fun `microphone settings screen exposes presets and voice clarity`() {
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("nav_settings").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithText("Microphone & sound").performClick()
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithText("Microphone settings").assertIsDisplayed()
    composeTestRule.onNodeWithText("Input volume").assertIsDisplayed()
    composeTestRule.onNodeWithText("Voice clarity").assertIsDisplayed()
  }
}
