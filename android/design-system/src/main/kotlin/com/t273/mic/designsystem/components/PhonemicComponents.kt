package com.t273.mic.designsystem.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.t273.mic.core.model.AudioLevelMetrics
import com.t273.mic.core.model.MicStreamState
import com.t273.mic.designsystem.theme.LocalMonoFontFamily
import com.t273.mic.designsystem.theme.LocalPhoneMicColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
fun PhonemicLogoMark(
  modifier: Modifier = Modifier,
  size: Dp = 44.dp,
  background: Color = MaterialTheme.colorScheme.primary,
  foreground: Color = MaterialTheme.colorScheme.onPrimary,
) {
  Canvas(
    modifier =
      modifier
        .size(size)
        .clip(RoundedCornerShape(size * 0.28f))
        .background(background)
        .semantics { contentDescription = "Phonemic" }
  ) {
    val barCount = 5
    val gap = this.size.width * 0.09f
    val barWidth = (this.size.width - gap * (barCount + 1)) / barCount
    val heights = listOf(0.34f, 0.58f, 0.8f, 0.52f, 0.3f)
    heights.forEachIndexed { index, fraction ->
      val h = this.size.height * fraction
      val x = gap + index * (barWidth + gap)
      drawRoundRect(
        color = foreground,
        topLeft = Offset(x, (this.size.height - h) / 2f),
        size = Size(barWidth, h),
        cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
      )
    }
  }
}

@Composable
fun AppHeader(
  title: String,
  modifier: Modifier = Modifier,
  subtitle: String? = null,
  showLogo: Boolean = false,
  action: @Composable RowScope.() -> Unit = {},
) {
  Row(
    modifier = modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (showLogo) {
      PhonemicLogoMark()
      Spacer(Modifier.width(12.dp))
    }
    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = title,
        style = if (showLogo) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineLarge,
        color = MaterialTheme.colorScheme.onBackground,
      )
      if (!subtitle.isNullOrBlank()) {
        Text(
          text = subtitle,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
    action()
  }
}

@Composable
fun BackHeader(
  title: String,
  onBack: () -> Unit,
  modifier: Modifier = Modifier,
  subtitle: String? = null,
) {
  Row(
    modifier = modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Surface(
      shape = CircleShape,
      color = MaterialTheme.colorScheme.surfaceContainerLowest,
      border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
      IconButton(onClick = onBack, modifier = Modifier.size(46.dp)) {
        Icon(
          imageVector = Icons.AutoMirrored.Filled.ArrowBack,
          contentDescription = "Back",
          tint = MaterialTheme.colorScheme.onSurface,
        )
      }
    }
    Spacer(Modifier.width(14.dp))
    Column {
      Text(text = title, style = MaterialTheme.typography.headlineSmall)
      if (!subtitle.isNullOrBlank()) {
        Text(
          text = subtitle,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}

@Composable
fun PhonemicCard(
  modifier: Modifier = Modifier,
  containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLowest,
  borderColor: Color = MaterialTheme.colorScheme.outlineVariant,
  content: @Composable ColumnScope.() -> Unit,
) {
  Surface(
    modifier = modifier,
    shape = MaterialTheme.shapes.large,
    color = containerColor,
    border = BorderStroke(1.dp, borderColor),
    tonalElevation = 0.dp,
  ) {
    Column(modifier = Modifier.padding(16.dp), content = content)
  }
}

@Composable
fun StatusBadge(
  label: String,
  color: Color,
  containerColor: Color,
  modifier: Modifier = Modifier,
  showDot: Boolean = true,
) {
  Row(
    modifier =
      modifier
        .clip(RoundedCornerShape(50))
        .background(containerColor)
        .padding(horizontal = 10.dp, vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (showDot) {
      Box(Modifier.size(7.dp).clip(CircleShape).background(color))
      Spacer(Modifier.width(6.dp))
    }
    Text(
      text = label,
      style = MaterialTheme.typography.labelMedium,
      color = color,
      fontWeight = FontWeight.SemiBold,
    )
  }
}

@Composable
fun PrimaryActionButton(
  text: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  icon: ImageVector? = null,
  enabled: Boolean = true,
  containerColor: Color = MaterialTheme.colorScheme.primary,
  contentColor: Color = MaterialTheme.colorScheme.onPrimary,
) {
  Button(
    onClick = onClick,
    enabled = enabled,
    modifier = modifier.height(56.dp),
    shape = RoundedCornerShape(50),
    colors = ButtonDefaults.buttonColors(containerColor = containerColor, contentColor = contentColor),
  ) {
    if (icon != null) {
      Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(20.dp))
      Spacer(Modifier.width(10.dp))
    }
    Text(text = text, style = MaterialTheme.typography.labelLarge)
  }
}

@Composable
fun SecondaryActionButton(
  text: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  icon: ImageVector? = null,
  enabled: Boolean = true,
  contentColor: Color = MaterialTheme.colorScheme.onSurface,
) {
  OutlinedButton(
    onClick = onClick,
    enabled = enabled,
    modifier = modifier.height(56.dp),
    shape = RoundedCornerShape(50),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    colors = ButtonDefaults.outlinedButtonColors(contentColor = contentColor),
  ) {
    if (icon != null) {
      Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(20.dp))
      Spacer(Modifier.width(10.dp))
    }
    Text(text = text, style = MaterialTheme.typography.labelLarge)
  }
}

@Composable
fun SettingGroup(
  title: String,
  modifier: Modifier = Modifier,
  content: @Composable ColumnScope.() -> Unit,
) {
  Column(modifier = modifier.fillMaxWidth()) {
    Text(
      text = title,
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
    )
    Surface(
      shape = MaterialTheme.shapes.large,
      color = MaterialTheme.colorScheme.surfaceContainerLowest,
      border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
      Column { content() }
    }
  }
}

@Composable
fun SettingRow(
  title: String,
  modifier: Modifier = Modifier,
  subtitle: String? = null,
  onClick: (() -> Unit)? = null,
  enabled: Boolean = true,
  trailing: @Composable (() -> Unit)? = null,
) {
  Row(
    modifier =
      modifier
        .fillMaxWidth()
        .then(
          if (onClick != null) {
            Modifier.clickable(
              enabled = enabled,
              role = Role.Button,
              onClick = onClick,
            )
          } else {
            Modifier
          }
        )
        .padding(horizontal = 16.dp, vertical = 14.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface,
      )
      if (!subtitle.isNullOrBlank()) {
        Text(
          text = subtitle,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
    if (trailing != null) {
      Spacer(Modifier.width(12.dp))
      trailing()
    }
  }
}

@Composable
fun PhonemicSwitch(
  checked: Boolean,
  onCheckedChange: (Boolean) -> Unit,
  modifier: Modifier = Modifier,
  contentDescription: String? = null,
) {
  Switch(
    checked = checked,
    onCheckedChange = onCheckedChange,
    modifier =
      if (contentDescription != null) {
        modifier.semantics { this.contentDescription = contentDescription }
      } else {
        modifier
      },
    colors =
      SwitchDefaults.colors(
        checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
        checkedTrackColor = MaterialTheme.colorScheme.primary,
        uncheckedThumbColor = MaterialTheme.colorScheme.outline,
        uncheckedTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
      ),
  )
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier, trailing: String? = null) {
  Row(
    modifier = modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      text = text,
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (!trailing.isNullOrBlank()) {
      Text(
        text = trailing,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Composable
fun WaveformBars(
  metrics: AudioLevelMetrics,
  active: Boolean,
  modifier: Modifier = Modifier,
  barCount: Int = 15,
  barColor: Color = LocalPhoneMicColors.current.liveSignal,
  inactiveColor: Color = MaterialTheme.colorScheme.outlineVariant,
  height: Dp = 34.dp,
) {
  val level by
    animateFloatAsState(
      targetValue = if (active) metrics.normalizedLevel.coerceIn(0f, 1f) else 0f,
      animationSpec = tween(120),
      label = "waveform_level",
    )
  val color = if (active) barColor else inactiveColor
  Row(
    modifier = modifier.height(height).semantics {
      contentDescription =
        if (active) "Audio input level ${metrics.rmsDbfs.roundToInt()} decibels"
        else "Audio input inactive"
    },
    horizontalArrangement = Arrangement.spacedBy(4.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    repeat(barCount) { index ->
      val variation = 0.35f + 0.65f * ((sin(index * 1.7f) + 1f) / 2f)
      val fraction =
        if (active) (0.16f + level * variation).coerceIn(0.12f, 1f) else 0.22f
      Box(
        modifier =
          Modifier
            .width(4.dp)
            .height(height * fraction)
            .clip(RoundedCornerShape(50))
            .background(color)
      )
    }
  }
}

@Composable
fun MicrophoneOrb(
  micState: MicStreamState,
  muted: Boolean,
  modifier: Modifier = Modifier,
  size: Dp = 230.dp,
) {
  val semantic = LocalPhoneMicColors.current
  val live = micState == MicStreamState.STREAMING || micState == MicStreamState.STARTING
  val paused = micState == MicStreamState.PAUSED_AUDIO_FOCUS
  val inactiveColor = MaterialTheme.colorScheme.surfaceContainerLowest
  val fill =
    when {
      muted -> semantic.warningContainer
      live || paused -> MaterialTheme.colorScheme.primary
      else -> inactiveColor
    }
  val iconTint =
    when {
      muted -> semantic.warningAmber
      live || paused -> MaterialTheme.colorScheme.onPrimary
      else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
  val ringColor = MaterialTheme.colorScheme.primary
  val outline = MaterialTheme.colorScheme.outlineVariant

  val transition = rememberInfiniteTransition(label = "orb_breathe")
  val breathe by
    transition.animateFloat(
      initialValue = 0f,
      targetValue = 1f,
      animationSpec =
        infiniteRepeatable(
          animation = tween(durationMillis = 2400, easing = FastOutSlowInEasing),
          repeatMode = RepeatMode.Reverse,
        ),
      label = "orb_breath",
    )

  Box(modifier = modifier.size(size), contentAlignment = Alignment.Center) {
    Canvas(Modifier.size(size)) {
      val center = Offset(this.size.width / 2f, this.size.height / 2f)
      if (live && !muted) {
        val ringAlpha = 0.10f + 0.08f * breathe
        drawCircle(
          color = ringColor.copy(alpha = ringAlpha),
          radius = this.size.width * (0.47f + 0.02f * breathe),
          center = center,
        )
        drawCircle(
          color = ringColor.copy(alpha = 0.12f),
          radius = this.size.width * 0.41f,
          center = center,
        )
      } else {
        drawCircle(
          color = outline.copy(alpha = 0.35f),
          radius = this.size.width * 0.47f,
          center = center,
          style =
            Stroke(
              width = 1.5.dp.toPx(),
              pathEffect =
                if (muted) PathEffect.dashPathEffect(floatArrayOf(9.dp.toPx(), 7.dp.toPx()))
                else null
            ),
        )
      }
    }
    Box(
      modifier =
        Modifier
          .size(size * 0.62f)
          .clip(CircleShape)
          .background(fill),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        imageVector = if (muted) Icons.Filled.MicOff else Icons.Filled.Mic,
        contentDescription =
          when {
            muted -> "Microphone muted"
            live -> "Microphone live"
            else -> "Microphone inactive"
          },
        tint = iconTint,
        modifier = Modifier.size(size * 0.2f),
      )
    }
  }
}

@Composable
fun MonoText(
  text: String,
  modifier: Modifier = Modifier,
  color: Color = MaterialTheme.colorScheme.onSurface,
  fontSize: Int = 14,
  letterSpacing: Int = 0,
) {
  Text(
    text = text,
    modifier = modifier,
    fontFamily = LocalMonoFontFamily.current,
    fontSize = fontSize.sp,
    letterSpacing = letterSpacing.sp,
    color = color,
  )
}

fun formatRelativeTime(epochMs: Long, nowMs: Long = System.currentTimeMillis()): String {
  if (epochMs <= 0L) return "Never"
  val delta = (nowMs - epochMs).coerceAtLeast(0L)
  val minutes = delta / 60_000L
  return when {
    minutes < 1L -> "Just now"
    minutes < 60L -> "$minutes min ago"
    minutes < 24L * 60L -> "${minutes / 60L} h ago"
    else -> "${minutes / (24L * 60L)} days ago"
  }
}

fun formatConnectedDuration(connectedSinceEpochMs: Long): String {
  val elapsed = (System.currentTimeMillis() - connectedSinceEpochMs).coerceAtLeast(0L) / 1000L
  val minutes = elapsed / 60
  val seconds = elapsed % 60
  return String.format(Locale.US, "%02d:%02d", minutes, seconds)
}

fun formatClock(epochMs: Long): String =
  SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(epochMs))

@Composable
fun CenteredMessage(
  title: String,
  message: String,
  modifier: Modifier = Modifier,
  icon: ImageVector? = null,
  iconTint: Color = MaterialTheme.colorScheme.primary,
  iconBackground: Color = MaterialTheme.colorScheme.secondaryContainer,
) {
  Column(
    modifier = modifier.fillMaxWidth().padding(horizontal = 20.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    if (icon != null) {
      Box(
        modifier = Modifier.size(104.dp).clip(CircleShape).background(iconBackground),
        contentAlignment = Alignment.Center,
      ) {
        Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(44.dp))
      }
      Spacer(Modifier.height(20.dp))
    }
    Text(
      text = title,
      style = MaterialTheme.typography.headlineMedium,
      textAlign = TextAlign.Center,
      color = MaterialTheme.colorScheme.onBackground,
    )
    Spacer(Modifier.height(8.dp))
    Text(
      text = message,
      style = MaterialTheme.typography.bodyMedium,
      textAlign = TextAlign.Center,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}
