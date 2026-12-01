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

private val DarkSemanticColors =
  PhoneMicSemanticColors(
    liveSignal = Color(0xFF10B981),
    liveSignalContainer = Color(0xFF0C2E24),
    linkActive = Color(0xFF38BDF8),
    linkActiveContainer = Color(0xFF0E293B),
    warningAmber = Color(0xFFF59E0B),
    warningContainer = Color(0xFF33240B),
    clipRed = Color(0xFFEF4444),
    meterTrack = Color(0xFF212936),
    hairlineBorder = Color(0xFF2B3544),
    monoReadout = Color(0xFFD1D9E6),
  )

private val LightSemanticColors =
  PhoneMicSemanticColors(
    liveSignal = Color(0xFF059669),
    liveSignalContainer = Color(0xFFD1FAE5),
    linkActive = Color(0xFF0284C7),
    linkActiveContainer = Color(0xFFE0F2FE),
    warningAmber = Color(0xFFD97706),
    warningContainer = Color(0xFFFEF3C7),
    clipRed = Color(0xFFDC2626),
    meterTrack = Color(0xFFE2E8F0),
    hairlineBorder = Color(0xFFD0D8E2),
    monoReadout = Color(0xFF1E293B),
  )

val LocalPhoneMicColors = staticCompositionLocalOf { DarkSemanticColors }

private val DarkStudioColorScheme =
  darkColorScheme(
    primary = Color(0xFF10B981),
    onPrimary = Color(0xFF032117),
    primaryContainer = Color(0xFF0C2E24),
    onPrimaryContainer = Color(0xFFA7F3D0),
    secondary = Color(0xFF38BDF8),
    onSecondary = Color(0xFF082436),
    secondaryContainer = Color(0xFF0E293B),
    onSecondaryContainer = Color(0xFFBAE6FD),
    tertiary = Color(0xFFF59E0B),
    onTertiary = Color(0xFF291800),
    tertiaryContainer = Color(0xFF33240B),
    onTertiaryContainer = Color(0xFFFDE68A),
    background = Color(0xFF0D1117),
    onBackground = Color(0xFFF0F4F8),
    surface = Color(0xFF151B23),
    onSurface = Color(0xFFF0F4F8),
    surfaceVariant = Color(0xFF1D2530),
    onSurfaceVariant = Color(0xFF9AA5B5),
    surfaceContainerLowest = Color(0xFF0A0D12),
    surfaceContainerLow = Color(0xFF12171E),
    surfaceContainer = Color(0xFF181F29),
    surfaceContainerHigh = Color(0xFF202936),
    surfaceContainerHighest = Color(0xFF283342),
    outline = Color(0xFF364254),
    outlineVariant = Color(0xFF273140),
    error = Color(0xFFEF4444),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFF3B1518),
    onErrorContainer = Color(0xFFFECACA),
  )

private val LightStudioColorScheme =
  lightColorScheme(
    primary = Color(0xFF059669),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD1FAE5),
    onPrimaryContainer = Color(0xFF064E3B),
    secondary = Color(0xFF0284C7),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE0F2FE),
    onSecondaryContainer = Color(0xFF0C4A6E),
    tertiary = Color(0xFFD97706),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFEF3C7),
    onTertiaryContainer = Color(0xFF78350F),
    background = Color(0xFFF5F7FA),
    onBackground = Color(0xFF0F172A),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFEAEFF5),
    onSurfaceVariant = Color(0xFF475569),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF8FAFC),
    surfaceContainer = Color(0xFFF1F5F9),
    surfaceContainerHigh = Color(0xFFE7EDF4),
    surfaceContainerHighest = Color(0xFFDDE5EF),
    outline = Color(0xFFCBD5E1),
    outlineVariant = Color(0xFFE2E8F0),
    error = Color(0xFFDC2626),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF7F1D1D),
  )

val PhoneMicShapes =
  Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp),
  )

fun buildPhoneMicTypography(
  displayFont: FontFamily = FontFamily.SansSerif,
  bodyFont: FontFamily = FontFamily.SansSerif,
): Typography =
  Typography(
    headlineLarge =
      TextStyle(
        fontFamily = displayFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 28.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.5).sp,
      ),
    headlineSmall =
      TextStyle(
        fontFamily = displayFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.25).sp,
      ),
    titleLarge =
      TextStyle(
        fontFamily = displayFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        lineHeight = 24.sp,
      ),
    titleMedium =
      TextStyle(
        fontFamily = bodyFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
      ),
    bodyLarge =
      TextStyle(
        fontFamily = bodyFont,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
      ),
    bodyMedium =
      TextStyle(
        fontFamily = bodyFont,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 19.sp,
      ),
    labelLarge =
      TextStyle(
        fontFamily = bodyFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
      ),
    labelMedium =
      TextStyle(
        fontFamily = bodyFont,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.6.sp,
      ),
    labelSmall =
      TextStyle(
        fontFamily = bodyFont,
        fontWeight = FontWeight.Medium,
        fontSize = 10.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.8.sp,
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
  val colorScheme = if (darkTheme) DarkStudioColorScheme else LightStudioColorScheme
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
