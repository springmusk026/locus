package dev.locus.core.screenshot

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.toArgb
import androidx.compose.runtime.Composer
import androidx.compose.runtime.currentComposer
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RoborazziComposeOptions
import com.github.takahirom.roborazzi.RoborazziComposeSetupOption
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.background
import com.github.takahirom.roborazzi.fontScale
import com.github.takahirom.roborazzi.inspectionMode
import com.github.takahirom.roborazzi.size
import com.github.takahirom.roborazzi.uiMode
import dev.locus.core.designsystem.LocusDarkColors
import dev.locus.core.designsystem.LocusLightColors
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.designsystem.FixWithAgentLinks
import dev.locus.core.designsystem.ProvideFixWithAgent
import dev.locus.core.designsystem.ProvideSettingsLinks
import dev.locus.core.model.AppearanceSettings
import java.io.File
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A foldable or a small tablet in portrait: Material's medium width. */
private const val MEDIUM_WIDTH_DP = 700

/** A landscape tablet or a Chromebook window (1280×800): Material's expanded width. */
private const val EXPANDED_WIDTH_DP = 1280

/*
 * Foldables, in the three shapes Google Play asks foldable screenshots in: the unfolded inner display at 1:1 and at
 * 4:3, and the folded outer display at 10:16 portrait (developer.android.com/google/play/requirements/screenshots-android-cli,
 * read 2026-12-20). Sizes in dp, at the ratio Play names:
 * - 1:1 inner, 800 × 800: book-style foldables' inner displays are close to square, around 800dp a side at their
 *   default density; medium width, so one screen at a time.
 * - 4:3 inner in landscape, 960 × 720: expanded width and taller than 480dp, so home and a chat side by side.
 * - 10:16 outer, 400 × 640: a phone's width, shorter than a phone; compact, as on a phone.
 */
private const val FOLD_SQUARE_DP = 800
private const val FOLD_WIDE_WIDTH_DP = 960
private const val FOLD_WIDE_HEIGHT_DP = 720
private const val FOLD_OUTER_WIDTH_DP = 400
private const val FOLD_OUTER_HEIGHT_DP = 640

/**
 * One way a screen is looked at. Every [snap] renders the [phone] ones by default: the two common phone widths
 * in both themes, and the narrow width at 200% font, where truncation, wrapping and overlap show first. The
 * [wide] ones are a foldable or small tablet (medium width) and a landscape tablet or Chromebook (expanded),
 * for the screens that change there (docs/design/adaptive-layout.md). The [foldable] ones have a height of their own
 * ([heightDp]); the others take [ScreenshotTest.snap]'s.
 */
enum class Variant(
    val id: String,
    val widthDp: Int,
    val dark: Boolean,
    val fontScale: Float,
    val heightDp: Int? = null,
    val appearance: AppearanceSettings = AppearanceSettings(),
) {
    Light360("360-light", 360, dark = false, fontScale = 1f),
    Dark360("360-dark", 360, dark = true, fontScale = 1f),
    Light411("411-light", 411, dark = false, fontScale = 1f),
    Dark411("411-dark", 411, dark = true, fontScale = 1f),
    Font200("360-light-font200", 360, dark = false, fontScale = 2f),

    /** Material You's blue (Android's own, with no wallpaper) on pure black: the colours of the joined look on both at once. */
    BlueOnBlack("360-blue-on-black", widthDp = 360, dark = true, fontScale = 1f, appearance = AppearanceSettings(pureBlack = true, dynamicColor = true)),
    Light700("700-light", MEDIUM_WIDTH_DP, dark = false, fontScale = 1f),
    Light1280("1280-light", EXPANDED_WIDTH_DP, dark = false, fontScale = 1f),
    Dark1280("1280-dark", EXPANDED_WIDTH_DP, dark = true, fontScale = 1f),
    FoldSquare("fold-1x1-light", FOLD_SQUARE_DP, dark = false, fontScale = 1f, heightDp = FOLD_SQUARE_DP),
    FoldWide("fold-4x3-light", FOLD_WIDE_WIDTH_DP, dark = false, fontScale = 1f, heightDp = FOLD_WIDE_HEIGHT_DP),
    FoldOuter("fold-10x16-light", FOLD_OUTER_WIDTH_DP, dark = false, fontScale = 1f, heightDp = FOLD_OUTER_HEIGHT_DP),
    ;

    companion object {
        /** What every [ScreenshotTest.snap] renders unless it asks for others. */
        val phone: List<Variant> = listOf(Light360, Dark360, Light411, Dark411, Font200)

        /** [phone] and [BlueOnBlack]: for a screen in the joined look, whose colours fill whole surfaces. */
        val look: List<Variant> = phone + BlueOnBlack

        /** Medium and expanded widths. */
        val wide: List<Variant> = listOf(Light700, Light1280, Dark1280)

        /** A foldable's inner display at 1:1 and 4:3, and its outer display at 10:16. */
        val foldable: List<Variant> = listOf(FoldSquare, FoldWide, FoldOuter)
    }
}

/**
 * Base class for a module's screenshot tests: Robolectric with native graphics (real Skia drawing on the
 * JVM), at SDK 36. Subclasses call [snap] from ordinary `@Test` methods.
 *
 * Images are only drawn when Roborazzi is asked to record (`recordRoborazziDebug`, as CI's screenshots
 * job does): each render goes to the module's `build/screenshots` and the render guard checks it. There
 * are no goldens: no screenshot is committed or uploaded (docs/design/design-system.md, "Review gate").
 * A plain `testDebugUnitTest` skips the drawing and stays fast. `tools/render-screens.sh` records every
 * screen to a local folder for a person to look at.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "mdpi")
@Category(ScreenshotCategory::class)
abstract class ScreenshotTest {

    /**
     * Renders [content] in every [Variant.phone] variant (or [variants]) as `<module>/build/screenshots/<name>_<variant>.png`.
     * [content] gets the theme and nothing else: no Surface, no padding. A screen that doesn't paint its
     * own background, or text that relies on a Surface it isn't in, shows up as such.
     *
     * [heightDp] is the window's height: a phone (800) by default; a sheet or a component can ask for less.
     */
    @OptIn(ExperimentalRoborazziApi::class)
    fun snap(
        name: String,
        heightDp: Int = PHONE_HEIGHT_DP,
        variants: List<Variant> = Variant.phone,
        steps: List<Step> = emptyList(),
        /** The activity to render in instead of Roborazzi's own: [HiltHostActivity] for a route that asks Hilt for its view model. */
        activity: Class<out ComponentActivity>? = null,
        content: @Composable () -> Unit,
    ) {
        require(NAME.matches(name)) { "Screenshot names are lower-case words joined by dashes: $name" }
        // "Remove animations": Compose reads this scale, so entrances land at once and looping motion
        // (spinners, the live dot, voice mode's breathing) stops on a still frame instead of keeping
        // the main looper busy forever.
        Settings.Global.putFloat(
            ApplicationProvider.getApplicationContext<Context>().contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            0f,
        )
        // As the app's manifest says (`supportsRtl`), which a library module's test manifest doesn't: without it Android
        // draws Arabic words in a left-to-right layout.
        ApplicationProvider.getApplicationContext<Context>().applicationInfo.let { it.flags = it.flags or ApplicationInfo.FLAG_SUPPORTS_RTL }
        val problems = ArrayList<String>()
        for (v in variants) {
            val shot = "${name}_${v.id}"
            val guard = RenderGuardOption(shot)
            val options = RoborazziComposeOptions {
                size(widthDp = v.widthDp, heightDp = v.heightDp ?: heightDp)
                uiMode(if (v.dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
                fontScale(v.fontScale)
                addOption(DensityOption(density))
                // Previews' mode: sheets draw in place and nothing reaches for real services.
                inspectionMode(true)
                // The window is the theme's background, as the app's is: a sheet or a component drawn on its
                // own then sits on the page colour, not on transparent pixels a viewer shows as white.
                background(showBackground = true, backgroundColor = (if (v.dark) LocusDarkColors else LocusLightColors).background.toArgb().toLong() and 0xFFFFFFFFL)
                if (steps.isNotEmpty()) addOption(StepsOption(steps))
                if (activity != null) addOption(ActivityOption(activity))
                addOption(guard)
            }
            captureRoboImage(
                file = File(outputDir, "$shot.png"),
                roborazziComposeOptions = options,
            ) {
                // Settings links as in the app (tappable, so drawn enabled); a tap goes nowhere. "Fix with …" on failures
                // as the app offers it, with a coding agent ready (docs/design/fix-with-agent.md).
                LocusTheme(v.appearance, darkTheme = v.dark) { ProvideSettingsLinks({}) { ProvideFixWithAgent(SCREENSHOT_FIX_LINKS) { content() } } }
            }
            // Only a drawn image is checked: without record or verify, nothing was rendered.
            // A review render (another folder, another density) only reports: the baseline counts 1x renders.
            if (guard.ran) RenderGuard.enforce(shot, guard.findings, reportOnly = reviewRender)?.let(problems::add)
        }
        // After every variant, so a finding in one doesn't leave the others unrecorded.
        if (problems.isNotEmpty()) throw AssertionError(problems.joinToString("\n\n"))
    }

    /**
     * [snap] with [steps] taken on the screen before each capture (a tap, typing, a state change): for a
     * sheet or confirmation only a tap opens.
     */
    fun snapAfter(
        name: String,
        steps: List<Step>,
        heightDp: Int = PHONE_HEIGHT_DP,
        variants: List<Variant> = Variant.phone,
        activity: Class<out ComponentActivity>? = null,
        content: @Composable () -> Unit,
    ) = snap(name, heightDp, variants, steps, activity, content)

    /**
     * Renders an existing `@Preview` function, which is usually private: [fileClass] is its file's class
     * (`dev.locus.feature.x.FooScreenKt`) and [function] its name. The preview supplies its own theme
     * and fake state; [snap] still applies the width, theme and font scale of each variant.
     */
    fun snapPreview(name: String, fileClass: String, function: String, heightDp: Int = PHONE_HEIGHT_DP, variants: List<Variant> = Variant.phone) {
        val method = Class.forName(fileClass).getDeclaredMethod(function, Composer::class.java, Int::class.javaPrimitiveType)
        method.isAccessible = true
        snap(name, heightDp, variants) { method.invoke(null, currentComposer, 0) }
    }

    /** A Robolectric density qualifier: `mdpi` (1x) for CI and the render guard's baseline, higher for a human review render. */
    @OptIn(ExperimentalRoborazziApi::class)
    private class DensityOption(private val qualifier: String) : RoborazziComposeSetupOption {
        override fun configure(configBuilder: RoborazziComposeSetupOption.ConfigBuilder) {
            configBuilder.addRobolectricQualifier(qualifier)
        }
    }

    private companion object {
        const val PHONE_HEIGHT_DP = 800

        val NAME = Regex("[a-z0-9]+(-[a-z0-9]+)*")

        /**
         * `locus.screenshots.dir` sends a review render elsewhere. Otherwise renders go to `build/`, which
         * git ignores: screenshots are never committed.
         */
        val outputDir: File get() = File(System.getProperty("locus.screenshots.dir")?.takeIf { it.isNotBlank() } ?: "build/screenshots")

        val reviewRender: Boolean get() = !System.getProperty("locus.screenshots.dir").isNullOrBlank()

        val density: String get() = System.getProperty("locus.screenshots.density")?.takeIf { it.isNotBlank() } ?: "mdpi"
    }
}

/** "Fix with …" in renders: a ready agent's name, and a tap that goes nowhere. */
private val SCREENSHOT_FIX_LINKS = FixWithAgentLinks(kotlinx.coroutines.flow.MutableStateFlow("Codex"), fix = {})
