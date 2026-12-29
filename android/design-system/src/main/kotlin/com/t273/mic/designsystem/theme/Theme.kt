package com.t273.mic.designsystem.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Immutable
data class PhoneMicSemanticColors(
  val liveSignal: Color,
  val liveSignalContainer: Color,
  val linkActive: Color,
  val linkActiveContainer: Color,
  val warningAmber: Color,
  val warningContainer: Color,
  val clipRed: Color,
  val meterTrack: Color,
  val hairlineBorder: Color,
  val monoReadout: Color,
)

private val LightSemanticColors =
  PhoneMicSemanticColors(
    liveSignal = Color(0xFF006C4B),
    liveSignalContainer = Color(0xFFCDE9DB),
    linkActive = Color(0xFF004534),
    linkActiveContainer = Color(0xFFCDE9DB),
    warningAmber = Color(0xFF9B4500),
    warningContainer = Color(0xFFFFDBCA),
    clipRed = Color(0xFFBA1A1A),
    meterTrack = Color(0xFFE7E2D9),
    hairlineBorder = Color(0xFFDBE5DE),
    monoReadout = Color(0xFF1D1C16),
  )

private val DarkSemanticColors =
  PhoneMicSemanticColors(
    liveSignal = Color(0xFF6DDBAA),
    liveSignalContainer = Color(0xFF005137),
    linkActive = Color(0xFF93D4BA),
    linkActiveContainer = Color(0xFF1B5E4A),
    warningAmber = Color(0xFFFFB68E),
    warningContainer = Color(0xFF763300),
    clipRed = Color(0xFFFFB4AB),
    meterTrack = Color(0xFF36352F),
    hairlineBorder = Color(0xFF404944),
    monoReadout = Color(0xFFE7E2D9),
  )

val LocalPhoneMicColors = staticCompositionLocalOf { LightSemanticColors }

private val LightPhonemicColorScheme =
  lightColorScheme(
    primary = Color(0xFF004534),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF1B5E4A),
    onPrimaryContainer = Color(0xFF94D5BC),
    secondary = Color(0xFF4B6459),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFCDE9DB),
    onSecondaryContainer = Color(0xFF516A5F),
    tertiary = Color(0xFF194150),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFF335868),
    onTertiaryContainer = Color(0xFFA7CDE0),
    background = Color(0xFFFEF9F0),
    onBackground = Color(0xFF1D1C16),
    surface = Color(0xFFFEF9F0),
    onSurface = Color(0xFF1D1C16),
    surfaceVariant = Color(0xFFDBE5DE),
    onSurfaceVariant = Color(0xFF404944),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF8F3EA),
    surfaceContainer = Color(0xFFF2EDE5),
    surfaceContainerHigh = Color(0xFFEDE8DF),
    surfaceContainerHighest = Color(0xFFE7E2D9),
    outline = Color(0xFF707974),
    outlineVariant = Color(0xFFBFC9C3),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD5),
    onErrorContainer = Color(0xFF930009),
    inverseSurface = Color(0xFF32302B),
    inverseOnSurface = Color(0xFFF5F0E7),
    inversePrimary = Color(0xFF93D4BA),
    scrim = Color(0xFF000000),
  )

private val DarkPhonemicColorScheme =
  darkColorScheme(
    primary = Color(0xFF93D4BA),
    onPrimary = Color(0xFF003829),
    primaryContainer = Color(0xFF1B5E4A),
    onPrimaryContainer = Color(0xFF94D5BC),
    secondary = Color(0xFFB1CDBF),
    onSecondary = Color(0xFF1D352C),
    secondaryContainer = Color(0xFF334C42),
    onSecondaryContainer = Color(0xFFA0BBAE),
    tertiary = Color(0xFFA6CCDF),
    onTertiary = Color(0xFF093543),
    tertiaryContainer = Color(0xFF335868),
    onTertiaryContainer = Color(0xFFA7CDE0),
    background = Color(0xFF15130F),
    onBackground = Color(0xFFE7E2D9),
    surface = Color(0xFF15130F),
    onSurface = Color(0xFFE7E2D9),
    surfaceVariant = Color(0xFF404944),
    onSurfaceVariant = Color(0xFFBFC9C3),
    surfaceContainerLowest = Color(0xFF0F0E0A),
    surfaceContainerLow = Color(0xFF1D1C16),
    surfaceContainer = Color(0xFF21201A),
    surfaceContainerHigh = Color(0xFF2C2A24),
    surfaceContainerHighest = Color(0xFF36352F),
    outline = Color(0xFF89938D),
    outlineVariant = Color(0xFF404944),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690004),
    errorContainer = Color(0xFF930009),
    onErrorContainer = Color(0xFFFFDAD5),
    inverseSurface = Color(0xFFE7E2D9),
    inverseOnSurface = Color(0xFF32302B),
    inversePrimary = Color(0xFF286955),
    scrim = Color(0xFF000000),
  )

val PhoneMicShapes =
  Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(24.dp),
  )

fun buildPhoneMicTypography(
  displayFont: FontFamily = FontFamily.SansSerif,
  bodyFont: FontFamily = FontFamily.SansSerif,
): Typography =
  Typography(
    displayLarge =
      TextStyle(
        fontFamily = displayFont,
        fontWeight = FontWeight.Bold,
        fontSize = 34.sp,
        lineHeight = 40.sp,
        letterSpacing = (-0.4).sp,
      ),
    headlineLarge =
      TextStyle(
        fontFamily = displayFont,
        fontWeight = FontWeight.Bold,
        fontSize = 30.sp,
        lineHeight = 36.sp,
        letterSpacing = (-0.3).sp,
      ),
    headlineMedium =
      TextStyle(
        fontFamily = displayFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
      ),
    headlineSmall =
      TextStyle(
        fontFamily = displayFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 21.sp,
        lineHeight = 27.sp,
        letterSpacing = (-0.2).sp,
      ),
    titleLarge =
      TextStyle(
        fontFamily = bodyFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        lineHeight = 24.sp,
      ),
    titleMedium =
      TextStyle(
        fontFamily = bodyFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
      ),
    bodyLarge =
      TextStyle(
        fontFamily = bodyFont,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
      ),
    bodyMedium =
      TextStyle(
        fontFamily = bodyFont,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
      ),
    bodySmall =
      TextStyle(
        fontFamily = bodyFont,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
      ),
    labelLarge =
      TextStyle(
        fontFamily = bodyFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
      ),
    labelMedium =
      TextStyle(
        fontFamily = bodyFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
        lineHeight = 16.sp,
      ),
    labelSmall =
      TextStyle(
        fontFamily = bodyFont,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
      ),
  )

val LocalMonoFontFamily = staticCompositionLocalOf<FontFamily> { FontFamily.Monospace }

@Composable
fun PhoneMicTheme(
  darkTheme: Boolean = isSystemInDarkTheme(),
  displayFontFamily: FontFamily = FontFamily.SansSerif,
  bodyFontFamily: FontFamily = FontFamily.SansSerif,
  monoFontFamily: FontFamily = FontFamily.Monospace,
  content: @Composable () -> Unit,
) {
  val colorScheme = if (darkTheme) DarkPhonemicColorScheme else LightPhonemicColorScheme
  val semanticColors = if (darkTheme) DarkSemanticColors else LightSemanticColors
  val typography = buildPhoneMicTypography(displayFontFamily, bodyFontFamily)

  CompositionLocalProvider(
    LocalPhoneMicColors provides semanticColors,
    LocalMonoFontFamily provides monoFontFamily,
  ) {
    MaterialTheme(
      colorScheme = colorScheme,
      typography = typography,
      shapes = PhoneMicShapes,
      content = content,
    )
  }
}
