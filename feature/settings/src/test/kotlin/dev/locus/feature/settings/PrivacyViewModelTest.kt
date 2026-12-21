package dev.locus.feature.settings

import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.data.store.StoreBuild
import dev.locus.core.datastore.SecretStore
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Settings → About & privacy → Where your data goes: no map until the page has read what's saved, and each
 * refresh reads it again. What the map says for a given setup is [PrivacyMapTest]'s.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PrivacyViewModelTest {
    @get:Rule
    val main = MainDispatcherRule(StandardTestDispatcher())

    private val host = ViewModelHost()

    private fun test(block: suspend TestScope.(PrivacyViewModel, TestGraph) -> Unit) = runTest(main.dispatcher) {
        val g = TestGraph(backgroundScope)
        val vm = host.add(
            PrivacyViewModel(
                g.settingsRepository, g.telegram, g.updates(now = { NOW }), g.home, g.email, g.reachMe, g.io,
                StoreBuild(reportUrl = "https://reports.example.test/v1"), g.storeUpdates(),
            ),
        )
        backgroundScope.launch { vm.uiState.collect {} }
        try {
            runCurrent()
            block(vm, g)
        } finally {
            host.clear()
        }
    }

    private suspend fun saveGotify(g: TestGraph) =
        g.secrets.put(SecretStore.connectorSecret(Integrations.gotify.secret), "https://push.example.test fakeToken123")

    @Test
    fun `there is no map until the page reads what is saved`() = test { vm, _ ->
        assertNull(vm.uiState.value.map)
        vm.refresh()
        runCurrent()
        val map = assertNotNull(vm.uiState.value.map)
        assertTrue(map.channels.isEmpty())
        assertEquals("reports.example.test", map.reports)
    }

    @Test
    fun `a channel's saved address is shown by its host`() = test { vm, g ->
        saveGotify(g)
        vm.refresh()
        runCurrent()
        val gotify = vm.uiState.value.map?.channels?.single()
        assertEquals(Integrations.gotify.id, gotify?.integration?.id)
        assertEquals("push.example.test", gotify?.host)
    }

    @Test
    fun `a channel set up elsewhere shows its host after the next refresh`() = test { vm, g ->
        vm.refresh()
        runCurrent()
        saveGotify(g)
        runCurrent()
        // The key is seen at once; its address only once read again.
        assertNull(vm.uiState.value.map?.channels?.single()?.host)
        vm.refresh()
        runCurrent()
        assertEquals("push.example.test", vm.uiState.value.map?.channels?.single()?.host)
    }

    @Test
    fun `a saved mailbox that can't be read still gives a map`() = test { vm, g ->
        g.secrets.put(SecretStore.connectorSecret(Integrations.email.secret), "fake, not a saved mailbox")
        vm.refresh()
        runCurrent()
        val email = vm.uiState.value.map?.channels?.single { it.integration.id == Integrations.email.id }
        assertNotNull(email)
        assertNull(email.host)
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
    }
}
