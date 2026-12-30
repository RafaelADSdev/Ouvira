package app.ouvira

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp

internal fun Skin.resolve(systemDark: Boolean): Skin =
    if (this == Skin.SYSTEM) {
        if (systemDark) Skin.DARK else Skin.LIGHT
    } else this

internal fun skinColors(skin: Skin, systemDark: Boolean = true): ColorScheme =
    when (val resolved = skin.resolve(systemDark)) {
        Skin.LIGHT -> lightColorScheme(
            primary = Color(0xff6543ae), onPrimary = Color.White,
            surface = Color(0xfffaf9ff), background = Color(0xfffaf9ff),
            onSurface = Color(0xff211e30), onSurfaceVariant = Color(0xff666078),
            secondaryContainer = Color(0xffeae4fc), surfaceContainer = Color(0xfff4f0ff),
            surfaceContainerHigh = Color(0xffeee9f8)
        )
        Skin.DARK, Skin.AMOLED, Skin.SYSTEM -> {
            val background = if (resolved == Skin.AMOLED) Color.Black else Color(0xff101016)
            darkColorScheme(
                primary = Color(0xffbca8ff), onPrimary = Color(0xff21163e),
                surface = background, background = background,
                onSurface = Color(0xfff7f6ff), onSurfaceVariant = Color(0xffb8b5c8),
                secondaryContainer = Color(0xff312d47), surfaceContainer = Color(0xff1b1925),
                surfaceContainerHigh = Color(0xff252233)
            )
        }
        Skin.OCEAN -> tintedColors(resolved, 0xff0b1826, 0xffe9f5ff, 0xff92d1ff)
        Skin.FOREST -> tintedColors(resolved, 0xff111d17, 0xffedf8ef, 0xff99d9ad)
        Skin.WINE -> tintedColors(resolved, 0xff26131e, 0xffffeef6, 0xfff6a9cf)
        Skin.SAND -> tintedColors(resolved, 0xfffff7eb, 0xff322119, 0xff8a461d)
        Skin.LAVENDER -> tintedColors(resolved, 0xfff8f2ff, 0xff291f39, 0xff6746a1)
        Skin.MINT -> tintedColors(resolved, 0xffeefaf4, 0xff192d28, 0xff216955)
    }

private fun tintedColors(skin: Skin, background: Long, foreground: Long, accent: Long): ColorScheme {
    val surface = Color(background)
    val content = Color(foreground)
    val primary = Color(accent)
    val container = lerp(surface, primary, .18f)
    val defaults = if (skin.light) lightColorScheme() else darkColorScheme()
    return defaults.copy(
        primary = primary,
        onPrimary = surface,
        primaryContainer = container,
        onPrimaryContainer = content,
        inversePrimary = lerp(surface, primary, .24f),
        secondary = primary,
        onSecondary = surface,
        secondaryContainer = container,
        onSecondaryContainer = content,
        tertiary = primary,
        onTertiary = surface,
        tertiaryContainer = container,
        onTertiaryContainer = content,
        background = surface,
        onBackground = content,
        surface = surface,
        onSurface = content,
        surfaceVariant = container,
        onSurfaceVariant = lerp(content, surface, .24f),
        surfaceTint = primary,
        inverseSurface = content,
        inverseOnSurface = surface,
        outline = lerp(content, surface, .46f),
        outlineVariant = lerp(content, surface, .76f),
        surfaceBright = if (skin.light) Color.White else lerp(surface, content, .16f),
        surfaceDim = if (skin.light) lerp(surface, content, .08f) else surface,
        surfaceContainerLowest = surface,
        surfaceContainerLow = lerp(surface, primary, .035f),
        surfaceContainer = lerp(surface, primary, .07f),
        surfaceContainerHigh = lerp(surface, primary, .11f),
        surfaceContainerHighest = lerp(surface, primary, .15f)
    )
}
