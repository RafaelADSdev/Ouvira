package app.ouvira

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeTest {
    @Test
    fun customThemesKeepTextReadableOnCoreSurfaces() {
        val themes = listOf(Skin.OCEAN, Skin.FOREST, Skin.WINE, Skin.SAND, Skin.LAVENDER, Skin.MINT)
        for (skin in themes) {
            val colors = skinColors(skin)
            val pairs = listOf(
                colors.onSurface to colors.surface,
                colors.onSurface to colors.surfaceContainerHighest,
                colors.onSurfaceVariant to colors.surfaceContainerHighest,
                colors.primary to colors.surfaceContainer,
                colors.onPrimary to colors.primary,
                colors.onSecondaryContainer to colors.secondaryContainer,
                colors.inverseOnSurface to colors.inverseSurface,
                colors.inversePrimary to colors.inverseSurface
            )
            for ((text, background) in pairs) {
                val contrast = contrastRatio(text, background)
                assertTrue("${skin.title}: contrast ratio $contrast for $text on $background", contrast >= 4.5f)
            }
        }
    }

    private fun contrastRatio(first: Color, second: Color): Float {
        val a = first.luminance()
        val b = second.luminance()
        return (maxOf(a, b) + .05f) / (minOf(a, b) + .05f)
    }
}
