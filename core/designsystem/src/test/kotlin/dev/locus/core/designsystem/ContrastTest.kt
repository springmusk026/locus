package dev.locus.core.designsystem

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * WCAG AA for the theme's text roles (docs/design/design-system.md, "Review gate"): every colour that
 * text is drawn in, on every surface it's drawn on, reaches 4.5:1 in both themes, and in the dark theme on pure black. Text that keeps to
 * these roles (and to a Surface, so it inherits one) can't be unreadable; a new role or surface goes
 * in [pairs] with its use.
 */
class ContrastTest {

    private class Pair(val use: String, val text: Color, val background: Color)

    private fun pairs(scheme: ColorScheme, status: StatusColors): List<Pair> {
        val bg = scheme.background
        val card = status.card.compositeOver(bg)
        val surfaces = mapOf("background" to bg, "surface" to scheme.surface, "card" to card)
        val text = mapOf(
            "onBackground" to scheme.onBackground,
            "onSurface" to scheme.onSurface,
            "onSurfaceVariant (SupportingText)" to scheme.onSurfaceVariant,
            "primary (links, text buttons)" to scheme.primary,
        )
        val roles = text.flatMap { (t, tc) -> surfaces.map { (s, sc) -> Pair("$t on $s", tc, sc) } }
        val tones = mapOf(
            "Brand" to (scheme.primary to scheme.primary),
            "Live" to (status.live to status.onLiveContainer),
            "Caution" to (status.caution to status.onCautionContainer),
            "Critical" to (status.critical to status.onCriticalContainer),
            "Info" to (status.info to status.onInfoContainer),
            "Neutral" to (scheme.onSurfaceVariant to scheme.onSurfaceVariant),
        ).flatMap { (name, colours) ->
            val (tone, on) = colours
            val alpha = if (name == "Neutral") Emphasis.neutralContainer else Emphasis.toneContainer
            surfaces.map { (s, sc) -> Pair("$name chip text on its container over $s", on, tone.copy(alpha = alpha).compositeOver(sc)) }
        }
        val filled = listOf(
            Pair("onPrimary on primary (buttons)", scheme.onPrimary, scheme.primary),
            Pair("surface on critical (destructive buttons)", scheme.surface, status.critical),
            Pair("onError on error", scheme.onError, scheme.error),
            Pair("onSurface on surfaceVariant (tonal buttons)", scheme.onSurface, scheme.surfaceVariant),
            Pair("onSurface on raised (segmented selection)", scheme.onSurface, status.raised.compositeOver(bg)),
        )
        // A state colour is also text on its own: a warning line, a failed count, a script's name.
        val stateText = mapOf("live" to status.live, "caution" to status.caution, "critical" to status.critical, "info" to status.info)
            .flatMap { (n, c) -> surfaces.map { (sn, sc) -> Pair("$n text on $sn", c, sc) } }
        return roles + tones + filled + stateText
    }

    @Test
    fun textRolesMeetAaInBothThemes() {
        val failures = listOf(
            "light" to (LocusLightColors to LightStatus),
            "dark" to (LocusDarkColors to DarkStatus),
            // Settings → Appearance → Pure black: the same checks on black and its darker cards.
            "pure black" to (LocusSchemes.colors(dark = true, pureBlack = true, dynamic = null) to LocusSchemes.status(dark = true, pureBlack = true)),
        )
            .flatMap { (theme, schemes) ->
                pairs(schemes.first, schemes.second).mapNotNull { p ->
                    val ratio = contrast(p.text, p.background)
                    if (ratio < AA) "$theme: ${p.use} is ${"%.2f".format(ratio)}:1" else null
                }
            }
        assertTrue(failures.isEmpty(), "Below WCAG AA ($AA:1):\n" + failures.joinToString("\n"))
    }

    @Test
    fun pureBlackContainersKeepTextReadable() {
        val s = LocusSchemes.colors(dark = true, pureBlack = true, dynamic = null)
        val containers = mapOf(
            "surfaceContainerLowest" to s.surfaceContainerLowest, "surfaceContainerLow" to s.surfaceContainerLow,
            "surfaceContainer" to s.surfaceContainer, "surfaceContainerHigh" to s.surfaceContainerHigh,
            "surfaceContainerHighest" to s.surfaceContainerHighest, "surfaceVariant" to s.surfaceVariant,
        )
        val failures = listOf("onSurface" to s.onSurface, "onSurfaceVariant" to s.onSurfaceVariant).flatMap { (t, tc) ->
            containers.mapNotNull { (c, cc) ->
                val ratio = contrast(tc, cc)
                if (ratio < AA) "pure black: $t on $c is ${"%.2f".format(ratio)}:1" else null
            }
        }
        assertTrue(failures.isEmpty(), "Below WCAG AA ($AA:1):\n" + failures.joinToString("\n"))
    }

    /** Where code is drawn: Files on the page, chat's and Files' blocks, diffs on cards and in sheets. */
    @Test
    fun codeColoursMeetAaWhereverCodeIsDrawn() {
        val themes = mapOf(
            "light" to Triple(LocusLightColors, LightStatus, CodeColors.of(dark = false)),
            "dark" to Triple(LocusDarkColors, DarkStatus, CodeColors.of(dark = true)),
            "pure black" to Triple(LocusSchemes.colors(dark = true, pureBlack = true, dynamic = null), LocusSchemes.status(dark = true, pureBlack = true), CodeColors.of(dark = true)),
        )
        val failures = themes.flatMap { (theme, parts) ->
            val (scheme, status, code) = parts
            val under = mapOf(
                "page" to scheme.background, "card" to status.card.compositeOver(scheme.background), "sheet" to scheme.surfaceContainerLow,
            )
            val over = mapOf(
                "" to Color.Transparent, " in a code block" to scheme.onSurface.copy(alpha = Emphasis.subtleFill),
                " on an added line" to status.live.copy(alpha = 0.12f), " on a removed line" to status.critical.copy(alpha = 0.12f),
                " on the marked line" to scheme.primary.copy(alpha = Emphasis.subtleFill),
            )
            val roles = mapOf(
                "keyword" to code.keyword, "string" to code.string, "literal" to code.literal, "comment" to code.comment, "metadata" to code.metadata,
                "punctuation" to code.punctuation, "mark" to code.mark, "tag" to code.tag, "attribute" to code.attribute,
            )
            roles.flatMap { (role, colour) ->
                under.flatMap { (u, base) -> over.map { (o, tint) -> "$theme: $role on the $u$o" to contrast(colour, tint.compositeOver(base)) } }
            }
        }.filter { it.second < AA }
        assertTrue(failures.isEmpty(), "Below WCAG AA ($AA:1):\n" + failures.joinToString("\n") { "${it.first} is ${"%.2f".format(it.second)}:1" })
    }

    /**
     * Text on a state's fill ([Tone.fill]): in Locus's own colours, on pure black, and with a wallpaper's accents and greys,
     * a pale and a loud one among them. Icons in their shapes and the chosen one of a [ChoiceRow] are read on the state's
     * solid colour.
     */
    @Test
    fun textOnEveryFillMeetsAa() {
        val failures = LookThemes.all.flatMap { (theme, scheme, status) ->
            val on = Tone.entries.flatMap { tone ->
                val fill = stateFill(tone, scheme, status).compositeOver(scheme.background)
                fillTexts(tone, scheme, status).map { "$theme: text on $tone" to contrast(it, fill) } +
                    // A choice that isn't taken sits on a card on the fill.
                    ("$theme: a choice on $tone" to contrast(scheme.onSurface, status.card.compositeOver(fill)))
            }
            val solid = listOf(status.live, status.caution, status.critical).map { "$theme: an icon in its shape" to contrast(scheme.background, it) }
            on + solid + listOf(
                "$theme: onPrimary on primary" to contrast(scheme.onPrimary, scheme.primary),
                "$theme: offers" to contrast(scheme.onSurface, scheme.secondaryContainer),
                "$theme: offers' second line" to contrast(scheme.onSurfaceVariant, scheme.secondaryContainer),
                "$theme: a quiet button that removes" to contrast(status.onCriticalContainer, scheme.secondaryContainer),
            )
        }.filter { it.second < AA }
        assertTrue(failures.isEmpty(), "Below WCAG AA ($AA:1):\n" + failures.joinToString("\n") { "${it.first} is ${"%.2f".format(it.second)}:1" })
    }

    /** With Locus's own colours a fill is exactly the state's: fitting only moves it for a wallpaper that needs it. */
    @Test
    fun ownColoursNeedNoFitting() {
        for ((theme, scheme, status) in LookThemes.all.take(3)) {
            assertEquals(listOf(status.liveFill, status.cautionFill, status.criticalFill), listOf(Tone.Live, Tone.Caution, Tone.Critical).map { stateFill(it, scheme, status) }, theme)
        }
    }

    companion object {
        const val AA = 4.5

        fun contrast(a: Color, b: Color): Double {
            val la = a.luminance() + 0.05
            val lb = b.luminance() + 0.05
            return (maxOf(la, lb) / minOf(la, lb)).toDouble()
        }
    }
}
