package dev.locus.core.designsystem

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

/**
 * Every kind of theme the app can have, for checks on colours: Locus's own (light, dark, pure black), then wallpapers'.
 * Material You's second text is tone 30 in light and 80 in dark; the last set has it weaker (43 and 70) than any wallpaper gives.
 */
internal object LookThemes {
    data class Look(val name: String, val scheme: ColorScheme, val status: StatusColors)

    private class Wallpaper(val name: String, val light: ColorScheme, val dark: ColorScheme)

    private fun wallpaper(name: String, light: List<Long>, dark: List<Long>) = Wallpaper(
        name,
        light.map { Color(it) }.let { lightColorScheme(primary = it[0], onPrimary = it[1], primaryContainer = it[2], onPrimaryContainer = it[3], background = it[4], surface = it[4], onBackground = it[5], onSurface = it[5], onSurfaceVariant = it[6]) },
        dark.map { Color(it) }.let { darkColorScheme(primary = it[0], onPrimary = it[1], primaryContainer = it[2], onPrimaryContainer = it[3], background = it[4], surface = it[4], onBackground = it[5], onSurface = it[5], onSurfaceVariant = it[6]) },
    )

    /** Primary, on it, its container, on that, page, text, second text. */
    private val wallpapers = listOf(
        wallpaper(
            "blue",
            listOf(0xFF0B57D0, 0xFFFFFFFF, 0xFFD3E3FD, 0xFF041E49, 0xFFFEF7FF, 0xFF1F1F1F, 0xFF444746),
            listOf(0xFFA8C7FA, 0xFF062E6F, 0xFF0842A0, 0xFFD3E3FD, 0xFF131314, 0xFFE3E3E3, 0xFFC4C7C5),
        ),
        wallpaper(
            "yellow",
            listOf(0xFF6D5E0F, 0xFFFFFFFF, 0xFFF8E287, 0xFF221B00, 0xFFFFF9EE, 0xFF1E1B13, 0xFF4B4739),
            listOf(0xFFDBC66E, 0xFF3A3000, 0xFF534600, 0xFFF8E287, 0xFF15130B, 0xFFE8E2D4, 0xFFCDC6B4),
        ),
        wallpaper(
            "red",
            listOf(0xFF904A43, 0xFFFFFFFF, 0xFFFFDAD6, 0xFF3B0907, 0xFFFFF8F7, 0xFF231918, 0xFF534341),
            listOf(0xFFFFB4AB, 0xFF561E19, 0xFF73332D, 0xFFFFDAD6, 0xFF1A1110, 0xFFF1DEDC, 0xFFD8C2BF),
        ),
        wallpaper(
            "grey with weak second text",
            listOf(0xFF555555, 0xFFFFFFFF, 0xFFE2E2E2, 0xFF1A1A1A, 0xFFFCFCFC, 0xFF1B1B1B, 0xFF666666),
            listOf(0xFFC6C6C6, 0xFF303030, 0xFF474747, 0xFFE2E2E2, 0xFF131313, 0xFFE2E2E2, 0xFFABABAB),
        ),
    )

    val all: List<Look> = looks("own", null, null) + wallpapers.flatMap { looks(it.name, it.light, it.dark) }

    private fun looks(name: String, light: ColorScheme?, dark: ColorScheme?) = listOf(
        Look("$name, light", LocusSchemes.colors(dark = false, pureBlack = false, dynamic = light), LocusSchemes.status(dark = false, pureBlack = false)),
        Look("$name, dark", LocusSchemes.colors(dark = true, pureBlack = false, dynamic = dark), LocusSchemes.status(dark = true, pureBlack = false)),
        Look("$name, pure black", LocusSchemes.colors(dark = true, pureBlack = true, dynamic = dark), LocusSchemes.status(dark = true, pureBlack = true)),
    )
}
