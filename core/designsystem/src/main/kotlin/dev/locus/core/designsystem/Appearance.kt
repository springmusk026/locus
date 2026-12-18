package dev.locus.core.designsystem

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.isSpecified

/**
 * How [LocusTheme] builds its colours from the user's appearance settings (docs/design/design-system.md,
 * "Appearance"). Plain functions of colour schemes, so they are tested without a device.
 */
internal object LocusSchemes {
    /** Pure black: what the dark surfaces become. */
    private val Black = Color(0xFF000000)

    /** How far the surfaceContainer ladder moves towards black: half, so its steps still separate. */
    private const val LADDER_TO_BLACK = 0.5f

    /**
     * The colour scheme for [dark], [pureBlack] (dark only) and [dynamic] (Material You's scheme for the
     * same brightness, or null for Locus's own colours).
     */
    fun colors(dark: Boolean, pureBlack: Boolean, dynamic: ColorScheme?): ColorScheme {
        val base = if (dark) LocusDarkColors else LocusLightColors
        val coloured = if (dynamic != null) withDynamic(base, dynamic) else base
        return if (dark && pureBlack) pureBlack(coloured) else coloured
    }

    /** The state colours, cards and hairlines; pure black lifts cards and hairlines so they still show on black. */
    fun status(dark: Boolean, pureBlack: Boolean): StatusColors = when {
        !dark -> LightStatus
        pureBlack -> PureBlackStatus
        else -> DarkStatus
    }

    /**
     * [scheme] on black: the background and surfaces are #000000 and the surfaceContainer ladder moves
     * halfway to black, keeping its order and hue (a dynamic scheme's tint too). Everything else stays.
     */
    fun pureBlack(scheme: ColorScheme): ColorScheme = scheme.copy(
        background = Black,
        surface = Black,
        surfaceDim = Black,
        surfaceContainerLowest = Black,
        surfaceContainerLow = toBlack(scheme.surfaceContainerLow),
        surfaceContainer = toBlack(scheme.surfaceContainer),
        surfaceContainerHigh = toBlack(scheme.surfaceContainerHigh),
        surfaceContainerHighest = toBlack(scheme.surfaceContainerHighest),
        surfaceBright = toBlack(scheme.surfaceBright),
    )

    /**
     * Locus's [base] with Material You's neutrals and accent from [dynamic]. Only the neutral surfaces, their
     * text colours, the outlines and the primary family are taken; error, tertiary (the "needs approval"
     * amber) and secondary stay Locus's, and [StatusColors] isn't touched, so a state never changes colour.
     */
    fun withDynamic(base: ColorScheme, dynamic: ColorScheme): ColorScheme = base.copy(
        primary = dynamic.primary,
        onPrimary = dynamic.onPrimary,
        primaryContainer = dynamic.primaryContainer,
        onPrimaryContainer = dynamic.onPrimaryContainer,
        inversePrimary = dynamic.inversePrimary,
        surfaceTint = dynamic.surfaceTint,
        background = dynamic.background,
        onBackground = dynamic.onBackground,
        surface = dynamic.surface,
        onSurface = dynamic.onSurface,
        surfaceVariant = dynamic.surfaceVariant,
        onSurfaceVariant = dynamic.onSurfaceVariant,
        surfaceDim = dynamic.surfaceDim,
        surfaceBright = dynamic.surfaceBright,
        surfaceContainerLowest = dynamic.surfaceContainerLowest,
        surfaceContainerLow = dynamic.surfaceContainerLow,
        surfaceContainer = dynamic.surfaceContainer,
        surfaceContainerHigh = dynamic.surfaceContainerHigh,
        surfaceContainerHighest = dynamic.surfaceContainerHighest,
        outline = dynamic.outline,
        outlineVariant = dynamic.outlineVariant,
    )

    private fun toBlack(c: Color): Color = lerp(c, Black, LADDER_TO_BLACK)
}

/**
 * The dark theme's state colours on pure black. The states are the dark theme's own (they pass on black
 * too, ContrastTest); a card and a hairline are a little lighter, since 5% white on black barely shows.
 */
internal val PureBlackStatus = DarkStatus.copy(
    card = Color(0x14FFFFFF),
    hairline = Color(0x24FFFFFF),
)

/** Material You colours: Android 12 (API 31) and later. */
object DynamicColour {
    val available: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    /** The wallpaper's scheme for [dark]; only call when [available]. */
    @RequiresApi(Build.VERSION_CODES.S)
    internal fun scheme(context: Context, dark: Boolean): ColorScheme =
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
}

/**
 * The chat transcript's text size as a factor (Settings → Appearance → Text size), on top of the phone's
 * own font size. [LocusTheme] sets it; only the transcript's message text reads it ([inTranscript]).
 */
@Suppress("CompositionLocalAllowlist") // A theme value like LocalStatusColors: set once by LocusTheme, read by the transcript.
val LocalTranscriptTextScale = staticCompositionLocalOf { 1f }

/** This style at the transcript's text size ([LocalTranscriptTextScale]): for a message's text, never for chrome. */
@Composable
@ReadOnlyComposable
fun TextStyle.inTranscript(): TextStyle = scaledBy(LocalTranscriptTextScale.current)

/** This style with its font size and line height times [factor]; unset sizes stay unset. */
fun TextStyle.scaledBy(factor: Float): TextStyle {
    if (factor == 1f) return this
    return copy(fontSize = fontSize.scaled(factor), lineHeight = lineHeight.scaled(factor))
}

private fun TextUnit.scaled(factor: Float): TextUnit = if (isSpecified) this * factor else this
