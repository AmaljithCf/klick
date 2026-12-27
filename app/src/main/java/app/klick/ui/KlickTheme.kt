package app.klick.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object RadioColors {
    val Pine = Color(0xFF101714)
    val PineRaised = Color(0xFF19231E)
    val PineDeep = Color(0xFF0C120F)
    val PineLine = Color(0xFF2A3931)
    val Lime = Color(0xFFC9F36B)
    val Cream = Color(0xFFF1F0E6)
    val Muted = Color(0xFF9DA99F)
    val Amber = Color(0xFFE5AD66)
    val Coral = Color(0xFFF1A58E)
    val Moss = Color(0xFF26362C)
}

@Composable
fun KlickTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = RadioColors.Lime,
            onPrimary = RadioColors.Pine,
            background = RadioColors.Pine,
            onBackground = RadioColors.Cream,
            surface = RadioColors.PineRaised,
            onSurface = RadioColors.Cream,
            error = RadioColors.Coral
        ),
        content = content
    )
}

@Composable
fun BrandMark(size: Int = 32) {
    Box(
        modifier = Modifier
            .height(size.dp)
            .width(size.dp)
            .clip(RoundedCornerShape((size / 3f).dp))
            .background(RadioColors.Lime),
        contentAlignment = Alignment.Center
    ) {
        WaveMark(level = 0.45f, active = false, color = RadioColors.Pine)
    }
}

@Composable
fun WaveMark(
    level: Float = 0f,
    active: Boolean = false,
    color: Color = if (active) RadioColors.Pine else RadioColors.Lime,
    barCount: Int = 5
) {
    val base = if (barCount == 5) listOf(0.32f, 0.58f, 0.85f, 0.52f, 0.28f) else listOf(0.25f, 0.45f, 0.7f, 1.0f, 0.72f, 0.48f, 0.26f)
    Row(
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        base.take(barCount).forEachIndexed { idx, factor ->
            val boost = if (active) (0.35f + level * 1.15f) else 0.72f
            val h = (10f + 26f * factor * boost).coerceIn(6f, 40f)
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(h.dp)
                    .clip(CircleShape)
                    .background(color.copy(alpha = if (active && idx == barCount / 2) 1f else 0.92f))
            )
        }
    }
}

@Composable
fun PrimaryRadioButton(
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp)
            .clip(RoundedCornerShape(15.dp))
            .background(if (enabled) RadioColors.Lime else RadioColors.PineLine)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (enabled) RadioColors.Pine else RadioColors.Muted,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}
