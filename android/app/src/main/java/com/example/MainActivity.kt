package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.t273.mic.designsystem.theme.PhoneMicTheme
import com.t273.mic.ui.PhoneMicApp

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()

    val displayFont = FontFamily(Font(R.font.space_grotesk, FontWeight.SemiBold))
    val bodyFont = FontFamily(Font(R.font.inter, FontWeight.Normal))
    val monoFont = FontFamily(Font(R.font.jetbrains_mono, FontWeight.Medium))

    setContent {
      PhoneMicTheme(
        displayFontFamily = displayFont,
        bodyFontFamily = bodyFont,
        monoFontFamily = monoFont,
      ) {
        PhoneMicApp()
      }
    }
  }
}
