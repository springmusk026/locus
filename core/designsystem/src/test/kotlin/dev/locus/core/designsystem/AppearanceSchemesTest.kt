package dev.locus.core.designsystem

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** How [LocusTheme] builds its colours from Settings → Appearance ([LocusSchemes]), on plain colour schemes. */
class AppearanceSchemesTest {

    private val black = Color(0xFF000000)

    /** Every role of a scheme by name, so two schemes can be compared role by role. */
    private fun roles(s: ColorScheme): Map<String, Color> = mapOf(
        "primary" to s.primary, "onPrimary" to s.onPrimary, "primaryContainer" to s.primaryContainer, "onPrimaryContainer" to s.onPrimaryContainer,
        "inversePrimary" to s.inversePrimary, "surfaceTint" to s.surfaceTint,
        "secondary" to s.secondary, "onSecondary" to s.onSecondary, "secondaryContainer" to s.secondaryContainer, "onSecondaryContainer" to s.onSecondaryContainer,
        "tertiary" to s.tertiary, "onTertiary" to s.onTertiary, "tertiaryContainer" to s.tertiaryContainer, "onTertiaryContainer" to s.onTertiaryContainer,
        "background" to s.background, "onBackground" to s.onBackground, "surface" to s.surface, "onSurface" to s.onSurface,
        "surfaceVariant" to s.surfaceVariant, "onSurfaceVariant" to s.onSurfaceVariant,
        "surfaceDim" to s.surfaceDim, "surfaceBright" to s.surfaceBright,
        "surfaceContainerLowest" to s.surfaceContainerLowest, "surfaceContainerLow" to s.surfaceContainerLow, "surfaceContainer" to s.surfaceContainer,
        "surfaceContainerHigh" to s.surfaceContainerHigh, "surfaceContainerHighest" to s.surfaceContainerHighest,
        "inverseSurface" to s.inverseSurface, "inverseOnSurface" to s.inverseOnSurface,
        "outline" to s.outline, "outlineVariant" to s.outlineVariant, "scrim" to s.scrim,
        "error" to s.error, "onError" to s.onError, "errorContainer" to s.errorContainer, "onErrorContainer" to s.onErrorContainer,
    )

    /** The roles Material You may replace: neutral surfaces, their text, outlines and the primary family. */
    private val dynamicRoles = setOf(
        "primary", "onPrimary", "primaryContainer", "onPrimaryContainer", "inversePrimary", "surfaceTint",
        "background", "onBackground", "surface", "onSurface", "surfaceVariant", "onSurfaceVariant", "surfaceDim", "surfaceBright",
        "surfaceContainerLowest", "surfaceContainerLow", "surfaceContainer", "surfaceContainerHigh", "surfaceContainerHighest",
        "outline", "outlineVariant",
    )

    /** A stand-in for a wallpaper's scheme: every role a colour no Locus scheme uses, so a taken role shows. */
    private fun fakeDynamic(dark: Boolean): ColorScheme {
        var n = 0
        fun next() = Color(0xFF102030 + (n++) * 0x010203)
        val base = if (dark) darkColorScheme() else lightColorScheme()
        return base.copy(
            primary = next(), onPrimary = next(), primaryContainer = next(), onPrimaryContainer = next(), inversePrimary = next(), surfaceTint = next(),
            secondary = next(), onSecondary = next(), secondaryContainer = next(), onSecondaryContainer = next(),
            tertiary = next(), onTertiary = next(), tertiaryContainer = next(), onTertiaryContainer = next(),
            background = next(), onBackground = next(), surface = next(), onSurface = next(), surfaceVariant = next(), onSurfaceVariant = next(),
            surfaceDim = next(), surfaceBright = next(), surfaceContainerLowest = next(), surfaceContainerLow = next(), surfaceContainer = next(),
            surfaceContainerHigh = next(), surfaceContainerHighest = next(), inverseSurface = next(), inverseOnSurface = next(),
            outline = next(), outlineVariant = next(), scrim = next(),
            error = next(), onError = next(), errorContainer = next(), onErrorContainer = next(),
        )
    }

    @Test
    fun defaultsAreLocusOwnPalettes() {
        assertSame(LocusLightColors, LocusSchemes.colors(dark = false, pureBlack = false, dynamic = null))
        assertSame(LocusDarkColors, LocusSchemes.colors(dark = true, pureBlack = false, dynamic = null))
        assertSame(LightStatus, LocusSchemes.status(dark = false, pureBlack = false))
        assertSame(DarkStatus, LocusSchemes.status(dark = true, pureBlack = false))
    }

    @Test
    fun pureBlackMakesTheDarkBackgroundBlack() {
        val scheme = LocusSchemes.colors(dark = true, pureBlack = true, dynamic = null)
        assertEquals(black, scheme.background)
        assertEquals(black, scheme.surface)
        assertEquals(black, scheme.surfaceContainerLowest)
    }

    @Test
    fun pureBlackChangesNothingInTheLightTheme() {
        assertSame(LocusLightColors, LocusSchemes.colors(dark = false, pureBlack = true, dynamic = null))
        assertSame(LightStatus, LocusSchemes.status(dark = false, pureBlack = true))
    }

    @Test
    fun pureBlackLadderStaysInOrderAndApart() {
        val s = LocusSchemes.colors(dark = true, pureBlack = true, dynamic = null)
        val ladder = listOf(s.surfaceContainerLowest, s.surfaceContainerLow, s.surfaceContainer, s.surfaceContainerHigh, s.surfaceContainerHighest)
        val lum = ladder.map { it.luminance() }
        lum.zipWithNext().forEach { (a, b) -> assertTrue(b > a, "the ladder goes up: $lum") }
        // Darker than the dark theme's own steps, but none of them black but the lowest.
        val dark = LocusDarkColors
        assertTrue(s.surfaceContainer.luminance() < dark.surfaceContainer.luminance())
        assertTrue(s.surfaceContainerLow.luminance() > black.luminance())
    }

    @Test
    fun pureBlackKeepsTextAndStateColours() {
        val s = LocusSchemes.colors(dark = true, pureBlack = true, dynamic = null)
        val d = LocusDarkColors
        listOf("onBackground", "onSurface", "onSurfaceVariant", "primary", "tertiary", "error", "outline", "outlineVariant", "surfaceVariant")
            .forEach { assertEquals(roles(d).getValue(it), roles(s).getValue(it), it) }
        val status = LocusSchemes.status(dark = true, pureBlack = true)
        assertEquals(DarkStatus.copy(card = status.card, hairline = status.hairline), status)
        // Cards and hairlines are lifted, so they still show on black.
        assertTrue(status.card.alpha > DarkStatus.card.alpha)
        assertTrue(status.hairline.alpha > DarkStatus.hairline.alpha)
    }

    @Test
    fun dynamicReplacesOnlyNeutralsAndThePrimaryFamily() {
        for (dark in listOf(false, true)) {
            val dynamic = fakeDynamic(dark)
            val base = if (dark) LocusDarkColors else LocusLightColors
            val out = roles(LocusSchemes.colors(dark, pureBlack = false, dynamic = dynamic))
            val from = roles(dynamic)
            val locus = roles(base)
            out.forEach { (role, colour) ->
                if (role in dynamicRoles) {
                    assertEquals(from.getValue(role), colour, "$role comes from the wallpaper (dark=$dark)")
                } else {
                    assertEquals(locus.getValue(role), colour, "$role stays Locus's (dark=$dark)")
                }
            }
        }
    }

    @Test
    fun dynamicKeepsErrorTertiaryAndStatusColours() {
        val dynamic = fakeDynamic(dark = true)
        val out = LocusSchemes.colors(dark = true, pureBlack = false, dynamic = dynamic)
        assertEquals(LocusDarkColors.error, out.error)
        assertEquals(LocusDarkColors.errorContainer, out.errorContainer)
        assertEquals(LocusDarkColors.tertiary, out.tertiary)
        assertEquals(LocusDarkColors.tertiaryContainer, out.tertiaryContainer)
        assertNotEquals(dynamic.tertiary, out.tertiary)
        // The state colours don't depend on dynamic colour at all.
        assertSame(DarkStatus, LocusSchemes.status(dark = true, pureBlack = false))
        assertSame(LightStatus, LocusSchemes.status(dark = false, pureBlack = false))
    }

    @Test
    fun pureBlackAppliesOnTopOfDynamic() {
        val dynamic = fakeDynamic(dark = true)
        val out = LocusSchemes.colors(dark = true, pureBlack = true, dynamic = dynamic)
        assertEquals(black, out.background)
        assertEquals(black, out.surface)
        // The accent and text are still the wallpaper's.
        assertEquals(dynamic.primary, out.primary)
        assertEquals(dynamic.onSurface, out.onSurface)
        assertEquals(LocusDarkColors.error, out.error)
    }

    @Test
    fun textScaleMultipliesSizesAndLeavesUnsetOnesUnset() {
        val style = TextStyle(fontSize = 16.sp, lineHeight = 24.sp)
        val big = style.scaledBy(1.25f)
        assertEquals(20.sp, big.fontSize)
        assertEquals(30.sp, big.lineHeight)
        assertSame(style, style.scaledBy(1f))
        val unset = TextStyle(fontSize = 0.9f.em).scaledBy(1.25f)
        assertEquals(TextUnit.Unspecified, unset.lineHeight)
    }
}
