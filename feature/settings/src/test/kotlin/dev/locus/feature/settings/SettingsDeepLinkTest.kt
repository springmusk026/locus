package dev.locus.feature.settings

import dev.locus.core.model.SettingsDestination
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** "Settings → X" links: which page they open, and where back goes from it. */
class SettingsDeepLinkTest {
    @Test
    fun `every link opens its own page`() {
        assertEquals(SettingsPage.Hub, settingsPageFor(null))
        // Automation is a part of Phone and automation since 2026-12-30, and on-device models have a screen of their own whose
        // way in is on Models and network: a link to either opens the page it is on, at that row.
        val onAnotherPage = mapOf(SettingsDestination.Automation to Setting.Automation, SettingsDestination.OnDeviceModels to Setting.OnDeviceModels)
        SettingsDestination.entries.forEach { d ->
            val row = onAnotherPage[d]
            assertEquals(row, settingFor(d), d.name)
            // Same names on both sides: a destination without a page would silently open the hub.
            assertEquals(row?.page?.name ?: d.name, settingsPageFor(d).name)
        }
        assertEquals(SettingsPage.Phone, settingsPageFor(SettingsDestination.Automation))
        assertEquals(SettingsPage.Models, settingsPageFor(SettingsDestination.OnDeviceModels))
        assertEquals(SettingsPage.Ssh, settingsPageFor(SettingsDestination.Ssh))
        assertEquals(SettingsPage.Diagnostics, settingsPageFor(SettingsDestination.Diagnostics))
    }

    @Test
    fun `from the hub, back goes through the hub as before`() {
        val start = SettingsPage.Hub
        assertNull(settingsBack(SettingsPage.Hub, start))
        assertEquals(SettingsPage.Hub, settingsBack(SettingsPage.Models, start))
        assertEquals(SettingsPage.Hub, settingsBack(SettingsPage.About, start))
        // Helper model and extras, and Network, are opened from Models and network since 2026-12-30.
        assertEquals(SettingsPage.Models, settingsBack(SettingsPage.Extras, start))
        assertEquals(SettingsPage.Models, settingsBack(SettingsPage.Network, start))
        assertEquals(SettingsPage.About, settingsBack(SettingsPage.Diagnostics, start))
        assertEquals(SettingsPage.Diagnostics, settingsBack(SettingsPage.SelfTest, start))
        assertEquals(SettingsPage.Diagnostics, settingsBack(SettingsPage.Storage, start))
    }

    @Test
    fun `back from a linked page returns to the link, not to a hub never seen`() {
        assertNull(settingsBack(SettingsPage.Models, start = SettingsPage.Models))
        assertNull(settingsBack(SettingsPage.Ssh, start = SettingsPage.Ssh))
        assertNull(settingsBack(SettingsPage.Diagnostics, start = SettingsPage.Diagnostics))
        assertNull(settingsBack(SettingsPage.Network, start = SettingsPage.Network))
        assertNull(settingsBack(SettingsPage.Extras, start = SettingsPage.Extras))
        // Opened on About, Diagnostics is still a step below it.
        assertEquals(SettingsPage.About, settingsBack(SettingsPage.Diagnostics, start = SettingsPage.About))
        assertNull(settingsBack(SettingsPage.About, start = SettingsPage.About))
        // Self-test and Storage sit below Diagnostics; opened by a link, back leaves Settings.
        assertNull(settingsBack(SettingsPage.SelfTest, start = SettingsPage.SelfTest))
        assertNull(settingsBack(SettingsPage.Storage, start = SettingsPage.Storage))
        assertEquals(SettingsPage.Diagnostics, settingsBack(SettingsPage.Storage, start = SettingsPage.Diagnostics))
        // The import's own page, from onboarding or Home's card (#324): back returns there; reached in Settings, to Backup & restore.
        assertEquals(SettingsPage.ImportChats, settingsPageFor(SettingsDestination.ImportChats))
        assertNull(settingsBack(SettingsPage.ImportChats, start = SettingsPage.ImportChats))
        assertEquals(SettingsPage.Backup, settingsBack(SettingsPage.ImportChats, start = SettingsPage.Hub))
    }
}
