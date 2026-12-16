package dev.locus.feature.settings

import dev.locus.core.data.store.StoreBuild
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ProviderPresets
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the store build changes in Settings: the privacy policy row, the ChatGPT-plan preset, the reports row of the privacy map. */
class StoreBuildSettingsTest {
    @Test
    fun `the privacy policy row shows only for an https address`() {
        assertNull(privacyPolicyLink(""))
        assertNull(privacyPolicyLink("   "))
        assertNull(privacyPolicyLink("http://example.org/privacy"))
        assertEquals("https://example.org/privacy", privacyPolicyLink(" https://example.org/privacy "))
    }

    @Test
    fun `the ChatGPT plan isn't offered when the flag is off, and is otherwise`() {
        assertTrue(ProviderPresets.offered(chatGptPlan = true).any { it.format == ApiFormat.CHATGPT })
        val play = ProviderPresets.offered(chatGptPlan = false)
        assertTrue(play.none { it.format == ApiFormat.CHATGPT })
        assertEquals(ProviderPresets.all.size - 1, play.size)
    }

    @Test
    fun `the privacy map lists reports only when this build sends them`() {
        val none = privacyMap(AppSettings(), { false }, PrivacyExtras(), null, 0L, StoreBuild().reportHost)
        assertNull(none.reports)
        val play = StoreBuild(reportUrl = "https://reports.example.org/report.php")
        assertEquals("reports.example.org", privacyMap(AppSettings(), { false }, PrivacyExtras(), null, 0L, play.reportHost).reports)
    }
}
