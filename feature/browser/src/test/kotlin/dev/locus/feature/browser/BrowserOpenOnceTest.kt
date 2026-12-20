package dev.locus.feature.browser

import dev.locus.core.browser.AddressRefusal
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A page the screen was opened for (a reply's source; docs/design/web-sources.md) opens once, as if typed in the bar. */
class BrowserOpenOnceTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    @Test
    fun `the page opens once per screen, and the address bar's checks apply`() = runTest {
        try {
            check()
        } finally {
            host.clear()
        }
    }

    private suspend fun kotlinx.coroutines.test.TestScope.check() {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val vm = host.add(BrowserViewModel(g.browser, g.runner))
        vm.showStandalone()
        val refused = mutableListOf<AddressRefusal>()
        // Not a web address: refused as the bar refuses it, before any page is touched.
        assertTrue(vm.openOnce("file:///etc/hosts") { refused += it })
        runCurrent()
        assertEquals(listOf(AddressRefusal.NOT_WEB), refused)
        // The same screen again (a rotation, coming back to it): nothing more.
        assertFalse(vm.openOnce("file:///etc/hosts") { refused += it })
        runCurrent()
        assertEquals(1, refused.size)
    }
}
