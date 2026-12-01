package com.t273.mic.designsystem.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.t273.mic.core.model.AudioLevelMetrics
import com.t273.mic.designsystem.theme.LocalMonoFontFamily
import com.t273.mic.designsystem.theme.LocalPhoneMicColors
import kotlin.math.roundToInt

@Composable
fun StudioCard(
  modifier: Modifier = Modifier,
  containerColor: Color = MaterialTheme.colorScheme.surface,
  borderColor: Color = LocalPhoneMicColors.current.hairlineBorder,
  content: @Composable ColumnScope.() -> Unit,
) {
  Surface(
    modifier = modifier,
    shape = MaterialTheme.shapes.medium,
    color = containerColor,
    border = BorderStroke(1.dp, borderColor),
    tonalElevation = 0.dp,
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      content = content,
    )
  }
}

@Composable
fun SectionHeader(
  title: String,
  modifier: Modifier = Modifier,
  trailing: String? = null,
) {
  Row(
    modifier = modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      text = title.uppercase(),
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      letterSpacing = 1.2.sp,
    )
    if (!trailing.isNullOrBlank()) {
      Text(
        text = trailing,
        style = MaterialTheme.typography.labelMedium,
        fontFamily = LocalMonoFontFamily.current,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Composable
fun StatusPill(
  label: String,
  dotColor: Color,
  containerColor: Color,
  contentColor: Color,
  modifier: Modifier = Modifier,
) {
  val animatedDot by animateColorAsState(dotColor, label = "status_dot")
  Row(
    modifier =
      modifier
        .clip(RoundedCornerShape(50))
        .background(containerColor)
        .padding(horizontal = 10.dp, vertical = 5.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(
      modifier =
        Modifier
          .size(7.dp)
          .clip(CircleShape)
          .background(animatedDot)
    )
    Spacer(Modifier.width(6.dp))
    Text(
      text = label,
      style = MaterialTheme.typography.labelMedium,
      color = contentColor,
      fontWeight = FontWeight.SemiBold,
    )
  }
}

@Composable
fun SegmentedAudioMeter(
  metrics: AudioLevelMetrics,
  isMuted: Boolean,
  modifier: Modifier = Modifier,
  segments: Int = 28,
) {
  val semantic = LocalPhoneMicColors.current
  val mono = LocalMonoFontFamily.current
  val targetLevel = if (isMuted) 0f else metrics.normalizedLevel.coerceIn(0f, 1f)
  val animatedLevel by
    animateFloatAsState(
      targetValue = targetLevel,
      animationSpec = spring(stiffness = Spring.StiffnessMedium),
      label = "vu_meter",
    )

  Column(
    modifier =
      modifier
        .fillMaxWidth()
        .semantics {
          contentDescription =
            if (isMuted) "Microphone muted"
            else "Audio input level ${metrics.rmsDbfs.roundToInt()} decibels"
        }
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = if (isMuted) "INPUT MUTED" else "INPUT LEVEL",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (metrics.isClipping && !isMuted) {
          Box(
            modifier =
              Modifier
                .clip(RoundedCornerShape(4.dp))
                .background(semantic.clipRed)
                .padding(horizontal = 6.dp, vertical = 2.dp)
          ) {
            Text(
              text = "CLIP",
              style = MaterialTheme.typography.labelSmall,
              color = Color.White,
              fontWeight = FontWeight.Bold,
            )
          }
        }
        Text(
          text =
            if (isMuted) "-\u221E dBFS"
            else "${metrics.rmsDbfs.roundToInt()} dBFS",
          style = MaterialTheme.typography.labelLarge,
          fontFamily = mono,
          color =
            when {
              isMuted -> MaterialTheme.colorScheme.onSurfaceVariant
              metrics.isClipping -> semantic.clipRed
              else -> semantic.monoReadout
            },
        )
      }
    }

    Spacer(Modifier.height(8.dp))

    Canvas(
      modifier =
        Modifier
          .fillMaxWidth()
          .height(20.dp)
    ) {
      val gapPx = 3.dp.toPx()
      val totalGaps = gapPx * (segments - 1)
      val segWidth = ((size.width - totalGaps) / segments).coerceAtLeast(2f)
      val activeCount = (animatedLevel * segments).roundToInt()
      val radius = CornerRadius(2.dp.toPx(), 2.dp.toPx())

      for (i in 0 until segments) {
        val x = i * (segWidth + gapPx)
        val fraction = (i + 1).toFloat() / segments
        val litColor =
          when {
            fraction > 0.86f -> semantic.clipRed
            fraction > 0.68f -> semantic.warningAmber
            else -> semantic.liveSignal
          }
        val color = if (i < activeCount) litColor else semantic.meterTrack
        drawRoundRect(
          color = color,
          topLeft = Offset(x, 0f),
          size = Size(segWidth, size.height),
          cornerRadius = radius,
        )
      }
    }

    Spacer(Modifier.height(4.dp))
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      listOf("-60", "-36", "-24", "-12", "-3", "0 dB").forEach { mark ->
        Text(
          text = mark,
          style = MaterialTheme.typography.labelSmall,
          fontFamily = mono,
          color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
        )
      }
    }
  }
}

@Composable
fun MonoReadoutTile(
  label: String,
  value: String,
  modifier: Modifier = Modifier,
  accentColor: Color = MaterialTheme.colorScheme.onSurface,
) {
  Column(
    modifier =
      modifier
        .clip(MaterialTheme.shapes.small)
        .background(MaterialTheme.colorScheme.surfaceContainer)
        .border(1.dp, LocalPhoneMicColors.current.hairlineBorder, MaterialTheme.shapes.small)
        .padding(horizontal = 12.dp, vertical = 10.dp),
  ) {
    Text(
      text = label.uppercase(),
      style = MaterialTheme.typography.labelSmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(4.dp))
    Text(
      text = value,
      style = MaterialTheme.typography.titleMedium,
      fontFamily = LocalMonoFontFamily.current,
      color = accentColor,
      fontWeight = FontWeight.SemiBold,
    )
  }
}
