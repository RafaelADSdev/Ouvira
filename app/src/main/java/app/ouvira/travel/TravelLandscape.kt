package app.ouvira

import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp

/** Small, theme-tinted illustration confined to the right edge of the offline summary. */
@Composable
internal fun TravelLandscape(modifier: Modifier) {
    val panel = MaterialTheme.colorScheme.surfaceContainer
    val accent = lilac
    val night = panel.luminance() < .5f
    Spacer(modifier.drawWithCache {
        // A fixed aspect ratio keeps the sun circular when the text wraps.
        val factor = minOf(size.width * .53f / 180, size.height / 128, 1.35.dp.toPx())
        val x = size.width - 180 * factor
        val y = size.height - 128 * factor
        val sky = Brush.radialGradient(
            listOf(lerp(accent, Color(0xffffbc93), .6f), lerp(panel, accent, .48f), panel),
            center = Offset(115f, 65f), radius = 90f
        )
        val sun = Brush.verticalGradient(listOf(Color(0xfffff4ce), Color(0xffffb283)), 27f, 73f)
        val distant = lerp(panel, accent, .75f)
        val near = lerp(panel, accent, .47f)
        val foreground = if (night) lerp(panel, accent, .14f) else lerp(panel, accent, .76f)
        val peaks = Path().apply {
            moveTo(0f, 95f)
            lineTo(58f, 50f); lineTo(71f, 58f); lineTo(80f, 55f)
            lineTo(110f, 72f); lineTo(154f, 45f); lineTo(180f, 55f)
            lineTo(180f, 128f); lineTo(0f, 128f); close()
        }
        val hills = Path().apply {
            moveTo(0f, 56f)
            cubicTo(65f, 54f, 72f, 103f, 130f, 72f)
            lineTo(180f, 48f); lineTo(180f, 128f); lineTo(0f, 128f); close()
        }
        val valley = Path().apply {
            moveTo(0f, 74f)
            cubicTo(64f, 72f, 95f, 112f, 180f, 67f)
            lineTo(180f, 128f); lineTo(0f, 128f); close()
            fun pine(cx: Float, bottom: Float, h: Float) {
                repeat(3) { layer ->
                    val tip = bottom - h + layer * h * .22f
                    val radius = (.11f + layer * .04f) * h
                    moveTo(cx, tip); lineTo(cx + radius, tip + h * .58f)
                    lineTo(cx - radius, tip + h * .58f); close()
                }
            }
            pine(145f, 84f, 18f); pine(157f, 82f, 32f); pine(173f, 79f, 49f)
            pine(71f, 90f, 19f); pine(61f, 88f, 30f)
        }
        val road = Path().apply {
            moveTo(109f, 86f)
            cubicTo(164f, 99f, 69f, 93f, 126f, 128f)
            lineTo(87f, 128f)
            cubicTo(73f, 95f, 155f, 98f, 109f, 86f)
            close()
        }
        val clear = panel.copy(alpha = 0f)
        val leftFade = Brush.horizontalGradient(listOf(panel, clear), 42f, 96f)
        val bottomFade = Brush.verticalGradient(listOf(clear, panel), 108f, 128f)
        onDrawBehind {
            withTransform({ translate(x, y); scale(factor, factor, pivot = Offset.Zero) }) {
                val bounds = androidx.compose.ui.geometry.Size(180f, 128f)
                drawRect(sky, size = bounds)
                drawCircle(sun, 22f, Offset(115f, 50f))
                drawPath(peaks, distant)
                drawPath(hills, near)
                drawPath(valley, foreground)
                drawPath(road, if (night) accent else panel)
                drawRect(leftFade, size = bounds)
                drawRect(bottomFade, size = bounds)
            }
        }
    })
}
