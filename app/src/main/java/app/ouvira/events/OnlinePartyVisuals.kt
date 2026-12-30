package app.ouvira

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun PartyHero(title: String, description: String, icon: ImageVector = I.GraphicEq) {
    val colors = MaterialTheme.colorScheme
    val accent = colors.primary
    val shape = RoundedCornerShape(28.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(
            Brush.verticalGradient(
                listOf(colors.surfaceContainerHigh, colors.surfaceContainerLow)
            )
        )
    ) {
        Box(Modifier.fillMaxWidth().height(94.dp)) {
            Canvas(Modifier.matchParentSize()) {
                val center = Offset(size.width * 0.79f, size.height * 0.40f)
                val radius = 19.dp.toPx()
                repeat(5) { index ->
                    drawCircle(
                        color = accent.copy(alpha = 0.30f - index * 0.046f),
                        radius = radius + index * 13.dp.toPx(),
                        center = center,
                        style = Stroke(1.dp.toPx())
                    )
                }
                val bars = listOf(7, 16, 29, 20, 10)
                bars.forEachIndexed { index, height ->
                    val x = center.x + (index - 2) * 5.dp.toPx()
                    val half = height.dp.toPx() / 2f
                    drawLine(accent, Offset(x, center.y - half), Offset(x, center.y + half),
                        strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                }
            }
            Box(
                Modifier.padding(start = 20.dp, top = 20.dp).size(48.dp)
                    .background(colors.primaryContainer, RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, null, tint = colors.onPrimaryContainer)
            }
        }
        Column(
            Modifier.padding(start = 22.dp, end = 22.dp, bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Text(title, Modifier.semantics { heading() }, color = colors.onSurface,
                style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.ExtraBold)
            PartyBody(description)
        }
    }
}

@Composable
internal fun PartyPanel(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content
        )
    }
}

@Composable
internal fun PartyHeading(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.ExtraBold)
}

@Composable
internal fun PartyBody(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun PartyDetail(icon: ImageVector, title: String, description: String, action: (@Composable () -> Unit)? = null) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(
            Modifier.size(40.dp).background(
                MaterialTheme.colorScheme.secondaryContainer,
                RoundedCornerShape(13.dp)
            ),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            PartyBody(description)
        }
        action?.invoke()
    }
}
