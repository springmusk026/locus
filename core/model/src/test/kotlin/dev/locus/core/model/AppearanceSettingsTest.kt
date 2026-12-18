package dev.locus.core.model

import kotlinx.serialization.json.Json
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Settings → Appearance: stored with the settings, read back from older ones, and never part of a seal. */
class AppearanceSettingsTest {

    /** The settings store's own format (core/datastore JsonSerializer). */
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun settingsSavedBeforeAppearanceReadAsTodaysLook() {
        val old = """{"customInstructions":"Be brief","voice":{"speechRate":1.25},"importOfferClosed":true}"""
        val settings = json.decodeFromString(AppSettings.serializer(), old)
        assertEquals(AppearanceSettings(), settings.appearance)
        assertEquals(ThemeMode.SYSTEM, settings.appearance.theme)
        assertFalse(settings.appearance.pureBlack)
        assertFalse(settings.appearance.dynamicColor)
        assertEquals(TranscriptTextSize.DEFAULT, settings.appearance.transcriptText)
        assertEquals("Be brief", settings.customInstructions)
    }

    @Test
    fun aPartialAppearanceKeepsTheOtherDefaults() {
        val settings = json.decodeFromString(AppSettings.serializer(), """{"appearance":{"theme":"DARK"}}""")
        assertEquals(AppearanceSettings(theme = ThemeMode.DARK), settings.appearance)
    }

    @Test
    fun appearanceRoundTrips() {
        val appearance = AppearanceSettings(ThemeMode.LIGHT, pureBlack = true, dynamicColor = true, transcriptText = TranscriptTextSize.LARGER)
        val text = json.encodeToString(AppSettings.serializer(), AppSettings(appearance = appearance))
        assertEquals(appearance, json.decodeFromString(AppSettings.serializer(), text).appearance)
    }

    @Test
    fun themeModeResolvesAgainstThePhone() {
        assertTrue(ThemeMode.SYSTEM.isDark(systemDark = true))
        assertFalse(ThemeMode.SYSTEM.isDark(systemDark = false))
        assertFalse(ThemeMode.LIGHT.isDark(systemDark = true))
        assertFalse(ThemeMode.LIGHT.isDark(systemDark = false))
        assertTrue(ThemeMode.DARK.isDark(systemDark = true))
        assertTrue(ThemeMode.DARK.isDark(systemDark = false))
    }

    @Test
    fun textSizesGrowInOrderAroundTodaysSize() {
        assertEquals(1f, TranscriptTextSize.DEFAULT.scale)
        val scales = TranscriptTextSize.entries.map { it.scale }
        assertEquals(scales.sorted(), scales)
        assertEquals(scales.size, scales.distinct().size)
    }

    @Test
    fun appearanceIsInNeitherSeal() {
        // Changing how Locus looks grants nothing, so it must never break (or need) a seal.
        val before = AppSettings(toolPolicies = mapOf("run_command" to ToolPolicy.ASK))
        val after = before.copy(appearance = AppearanceSettings(ThemeMode.DARK, pureBlack = true, dynamicColor = true, transcriptText = TranscriptTextSize.SMALL))
        assertContentEquals(PolicySeal.payload(before), PolicySeal.payload(after))
        assertContentEquals(EndpointSeal.payload(before), EndpointSeal.payload(after))
        assertTrue(PolicySeal.isDefault(after.copy(toolPolicies = emptyMap())))
        assertTrue(EndpointSeal.isDefault(after))
    }
}
