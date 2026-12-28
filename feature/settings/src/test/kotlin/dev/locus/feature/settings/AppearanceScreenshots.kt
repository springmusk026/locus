package dev.locus.feature.settings

import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.AppearanceSettings
import dev.locus.core.model.ThemeMode
import dev.locus.core.model.TranscriptTextSize
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test

/** Settings → Appearance in each state: the defaults, choices made, pure black, and a phone without Material You. */
class AppearanceScreenshots : ScreenshotTest() {

    @Test
    fun defaults() = snap("settings-appearance", heightDp = 1300) {
        AppearanceSettingsPage(AppearanceSettings(), onBack = {}, onChange = {}, dynamicAvailable = true)
    }

    /** Before the stored choice is read: the spinner, not the defaults. */
    @Test
    fun loading() = snap("settings-appearance-loading") {
        AppearanceOrLoading(appearance = null, onBack = {}, onChange = {})
    }

    @Test
    fun chosen() = snap("settings-appearance-chosen", heightDp = 1300) {
        AppearanceSettingsPage(
            AppearanceSettings(theme = ThemeMode.DARK, pureBlack = true, dynamicColor = true, transcriptText = TranscriptTextSize.LARGER, startInLastChat = true),
            onBack = {},
            onChange = {},
            dynamicAvailable = true,
        )
    }

    /** The page in the theme it sets: dark on pure black. */
    @Test
    fun pureBlack() = snap("settings-appearance-pure-black", heightDp = 1300, variants = listOf(Variant.Dark360, Variant.Dark411)) {
        val appearance = AppearanceSettings(theme = ThemeMode.DARK, pureBlack = true)
        LocusTheme(appearance) { AppearanceSettingsPage(appearance, onBack = {}, onChange = {}, dynamicAvailable = true) }
    }

    /** Below Android 12: the Material You switch shows, off and disabled, and says why. */
    @Test
    fun noDynamicColour() = snap("settings-appearance-no-dynamic", heightDp = 1300) {
        AppearanceSettingsPage(AppearanceSettings(dynamicColor = true), onBack = {}, onChange = {}, dynamicAvailable = false)
    }
}
