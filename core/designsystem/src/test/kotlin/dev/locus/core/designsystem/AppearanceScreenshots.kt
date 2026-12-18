package dev.locus.core.designsystem

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import dev.locus.core.model.AppearanceSettings
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test

/**
 * The theme under Settings → Appearance: pure black, Material You colours (from a stand-in wallpaper
 * scheme, since a render has no wallpaper), and the transcript's text sizes. Each shows the same sample:
 * surfaces, cards and hairlines, the accent, and every state colour, which must not change with dynamic colour.
 */
class AppearanceScreenshots : ScreenshotTest() {

    private val dark = listOf(Variant.Dark360, Variant.Dark411)
    private val light = listOf(Variant.Light360, Variant.Light411, Variant.Font200)

    @Test
    fun pureBlack() = snap("theme-pure-black", heightDp = 760, variants = dark) {
        LocusTheme(AppearanceSettings(pureBlack = true), darkTheme = true) { Sample() }
    }

    @Test
    fun dynamicLight() = snap("theme-dynamic-light", heightDp = 760, variants = light) {
        Dynamic(dark = false, pureBlack = false) { Sample() }
    }

    @Test
    fun dynamicDark() = snap("theme-dynamic-dark", heightDp = 760, variants = dark) {
        Dynamic(dark = true, pureBlack = false) { Sample() }
    }

    @Test
    fun dynamicPureBlack() = snap("theme-dynamic-pure-black", heightDp = 760, variants = dark) {
        Dynamic(dark = true, pureBlack = true) { Sample() }
    }

    @Test
    fun transcriptSmall() = snap("theme-transcript-small", heightDp = 420) {
        CompositionLocalProvider(LocalTranscriptTextScale provides 0.9f) { Transcript() }
    }

    @Test
    fun transcriptLarger() = snap("theme-transcript-larger", heightDp = 520) {
        CompositionLocalProvider(LocalTranscriptTextScale provides 1.3f) { Transcript() }
    }

    /** [LocusTheme] as it is with Material You on, the wallpaper's scheme being [FakeWallpaper]. */
    @Composable
    private fun Dynamic(dark: Boolean, pureBlack: Boolean, content: @Composable () -> Unit) {
        val colors = LocusSchemes.colors(dark, pureBlack, if (dark) FakeWallpaper.dark else FakeWallpaper.light)
        LocusThemeWith(colors, LocusSchemes.status(dark, pureBlack), dark, textScale = 1f, content = content)
    }

    @Composable
    private fun Sample() {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                SectionLabel("Settings")
                CardGroup {
                    ListRow("Models", subtitle = "OpenAI · default", leading = { IconTile(LocusIcons.Key) }, trailing = { RowChevron() }, onClick = {})
                    GroupDivider(inset = Insets.iconRow)
                    SwitchRow("Pure black", checked = true, onCheckedChange = {}, subtitle = "Only affects the dark theme", icon = LocusIcons.Contrast)
                }
                Segmented(listOf("System", "Light", "Dark"), selected = 2, onSelect = {}, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    StatusPill("Running", Tone.Live, dot = true)
                    StatusPill("Needs you", Tone.Caution)
                    StatusPill("Failed", Tone.Critical)
                    StatusPill("Info", Tone.Info)
                }
                Banner("Approve to run npm test in garden-app.", Tone.Caution, title = "Waiting for approval")
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Button(onClick = {}) { Text("Allow") }
                    OutlinedButton(onClick = {}) { Text("Deny") }
                }
            }
        }
    }

    /** A user message and a reply in the transcript's styles, at [LocalTranscriptTextScale]. */
    @Composable
    private fun Transcript() {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    shape = UserBubbleShape,
                    modifier = Modifier.align(Alignment.End).widthIn(max = Sizes.readable),
                ) {
                    Text("How do I debounce a search field?", Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md), style = LocusType.rowTitle.inTranscript())
                }
                Text("Collect the text as a Flow and let debounce drop the keystrokes in between.", style = LocusType.body.inTranscript())
                CodeSurface(Modifier.fillMaxWidth()) {
                    Text("query.debounce(300)", Modifier.padding(Spacing.md), style = LocusType.code.inTranscript())
                }
                // Chrome stays at its own size whatever the transcript's is.
                SupportingText("Chrome: 1.2k tokens · 4 s", style = LocusType.mono)
            }
        }
    }

    /** A stand-in for a blue wallpaper's Material You schemes, so the render is the same on every machine. */
    private object FakeWallpaper {
        val light: ColorScheme = lightColorScheme(
            primary = Color(0xFF3A5BA9), onPrimary = Color(0xFFFFFFFF), primaryContainer = Color(0xFFD9E2FF), onPrimaryContainer = Color(0xFF001945),
            inversePrimary = Color(0xFFB0C6FF), surfaceTint = Color(0xFF3A5BA9),
            background = Color(0xFFFAF8FF), onBackground = Color(0xFF1A1B21), surface = Color(0xFFFAF8FF), onSurface = Color(0xFF1A1B21),
            surfaceVariant = Color(0xFFE1E2EC), onSurfaceVariant = Color(0xFF44464F), surfaceDim = Color(0xFFDAD9E0), surfaceBright = Color(0xFFFAF8FF),
            surfaceContainerLowest = Color(0xFFFFFFFF), surfaceContainerLow = Color(0xFFF4F3FA), surfaceContainer = Color(0xFFEEEDF4),
            surfaceContainerHigh = Color(0xFFE9E7EF), surfaceContainerHighest = Color(0xFFE3E2E9),
            outline = Color(0xFF757780), outlineVariant = Color(0xFFC5C6D0),
            // Never used: Locus keeps its own tertiary and error.
            tertiary = Color(0xFFFF00FF), error = Color(0xFF00FF00),
        )
        val dark: ColorScheme = darkColorScheme(
            primary = Color(0xFFB0C6FF), onPrimary = Color(0xFF002D6E), primaryContainer = Color(0xFF1F438F), onPrimaryContainer = Color(0xFFD9E2FF),
            inversePrimary = Color(0xFF3A5BA9), surfaceTint = Color(0xFFB0C6FF),
            background = Color(0xFF121318), onBackground = Color(0xFFE3E2E9), surface = Color(0xFF121318), onSurface = Color(0xFFE3E2E9),
            surfaceVariant = Color(0xFF44464F), onSurfaceVariant = Color(0xFFC5C6D0), surfaceDim = Color(0xFF121318), surfaceBright = Color(0xFF38393F),
            surfaceContainerLowest = Color(0xFF0D0E13), surfaceContainerLow = Color(0xFF1A1B21), surfaceContainer = Color(0xFF1E1F25),
            surfaceContainerHigh = Color(0xFF292A2F), surfaceContainerHighest = Color(0xFF34343A),
            outline = Color(0xFF8F9099), outlineVariant = Color(0xFF44464F),
            tertiary = Color(0xFFFF00FF), error = Color(0xFF00FF00),
        )
    }
}
