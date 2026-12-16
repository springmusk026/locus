package dev.locus.core.data.updates

import dev.locus.core.testing.FakeStoreUpdates
import dev.locus.core.testing.InMemoryUpdateCache
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * When Locus lets Google Play update it (docs/design/updates.md, "Play build"): only for a release copy
 * Play installed, never a restart in the middle of an agent task, Play's own prompt once per version
 * and only when due, the full-screen update only when urgent and idle.
 */
class StoreUpdateCoordinatorTest {
    private val busy = MutableStateFlow(false)
    private var foreground = true
    private val cache = InMemoryUpdateCache()
    private val launcher = UpdateFlowLauncher { _, _, _, _ -> }

    private fun TestScope.coordinator(store: StoreUpdates?): StoreUpdateCoordinator =
        StoreUpdateCoordinator(store, { busy.value }, busy, { foreground }, cache, backgroundScope, restartDelayMillis = 5_000)
            .also { it.attach(launcher); runCurrent() }

    @Test
    fun `only a release copy that Play installed asks Play`() {
        assertTrue(StoreUpdateCoordinator.gate(present = true, debug = false, installerName = "Google Play"))
        // The GitHub and F-Droid builds have no Play module at all.
        assertFalse(StoreUpdateCoordinator.gate(present = false, debug = false, installerName = "Google Play"))
        // dev.locus.debug is never on Play.
        assertFalse(StoreUpdateCoordinator.gate(present = true, debug = true, installerName = "Google Play"))
        // Sideloaded (adb, a browser) or installed by another store: Play would only answer "not owned".
        assertFalse(StoreUpdateCoordinator.gate(present = true, debug = false, installerName = null))
        assertFalse(StoreUpdateCoordinator.gate(present = true, debug = false, installerName = "F-Droid"))
    }

    @Test
    fun `without the store nothing is asked or shown`() = runTest {
        val c = coordinator(null)
        assertFalse(c.enabled)
        c.onResume(canPrompt = true)
        c.update()
        c.requestRestart()
        runCurrent()
        assertEquals(StoreUpdateState.Idle, c.state.value)
        assertEquals(StoreRestart.None, c.restart.value)
    }

    @Test
    fun `restart waits for the running task, then restarts after a notice the user can stop`() = runTest {
        val store = FakeStoreUpdates(StoreUpdateState.Downloaded)
        val c = coordinator(store)
        busy.value = true
        runCurrent()
        c.requestRestart()
        runCurrent()
        assertEquals(StoreRestart.WaitingForTask, c.restart.value)
        assertEquals(0, store.completed, "never restarted under a running task")

        busy.value = false
        runCurrent()
        assertEquals(StoreRestart.Restarting, c.restart.value, "on screen: say so first")
        assertEquals(0, store.completed)
        advanceTimeBy(5_001)
        runCurrent()
        assertEquals(1, store.completed)
        assertEquals(StoreRestart.None, c.restart.value)
    }

    @Test
    fun `not now during the notice keeps the update for later`() = runTest {
        val store = FakeStoreUpdates(StoreUpdateState.Downloaded)
        val c = coordinator(store)
        busy.value = true
        runCurrent()
        c.requestRestart()
        busy.value = false
        runCurrent()
        assertEquals(StoreRestart.Restarting, c.restart.value)
        c.cancelRestart()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(0, store.completed)
        assertEquals(StoreUpdateState.Downloaded, c.state.value)
    }

    @Test
    fun `a task that starts during the notice puts the restart back to waiting`() = runTest {
        val store = FakeStoreUpdates(StoreUpdateState.Downloaded)
        val c = coordinator(store)
        busy.value = true
        runCurrent()
        c.requestRestart()
        busy.value = false
        runCurrent()
        busy.value = true
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(StoreRestart.WaitingForTask, c.restart.value)
        assertEquals(0, store.completed)
    }

    @Test
    fun `in the background the restart happens as soon as the task ends`() = runTest {
        val store = FakeStoreUpdates(StoreUpdateState.Downloaded)
        val c = coordinator(store)
        busy.value = true
        runCurrent()
        c.requestRestart()
        foreground = false
        busy.value = false
        runCurrent()
        assertEquals(1, store.completed, "Play installs it silently; nobody is interrupted")
    }

    @Test
    fun `restart with nothing running is immediate`() = runTest {
        val store = FakeStoreUpdates(StoreUpdateState.Downloaded)
        val c = coordinator(store)
        c.requestRestart()
        assertEquals(1, store.completed)
    }

    @Test
    fun `Play's prompt is offered once per version, and only when due`() = runTest {
        val store = FakeStoreUpdates()
        val c = coordinator(store)
        // Just out, no priority: only About offers it.
        store.answer = StoreUpdateState.Available(versionCode = 110, stalenessDays = 1)
        c.onResume(canPrompt = true)
        runCurrent()
        assertEquals(emptyList(), store.flows)
        // Out for three days: Play's prompt, once.
        store.answer = StoreUpdateState.Available(versionCode = 110, stalenessDays = 3)
        c.onResume(canPrompt = true)
        runCurrent()
        c.onResume(canPrompt = true)
        runCurrent()
        assertEquals(listOf(StoreUpdateType.FLEXIBLE), store.flows)
        // A newer version with priority 2 is asked about again.
        store.answer = StoreUpdateState.Available(versionCode = 120, priority = 2)
        c.onResume(canPrompt = true)
        runCurrent()
        assertEquals(listOf(StoreUpdateType.FLEXIBLE, StoreUpdateType.FLEXIBLE), store.flows)
        assertEquals(120, cache.value.storePromptedVersion)
    }

    @Test
    fun `never prompts during setup or a task`() = runTest {
        val store = FakeStoreUpdates()
        store.answer = StoreUpdateState.Available(versionCode = 110, priority = 3)
        val c = coordinator(store)
        c.onResume(canPrompt = false)
        runCurrent()
        busy.value = true
        runCurrent()
        c.onResume(canPrompt = true)
        runCurrent()
        assertEquals(emptyList(), store.flows)
        assertEquals(0, cache.value.storePromptedVersion, "still to be asked")
    }

    @Test
    fun `an urgent update goes full screen only when nothing runs`() = runTest {
        val store = FakeStoreUpdates()
        store.answer = StoreUpdateState.Available(versionCode = 110, priority = 4, immediateAllowed = true)
        val c = coordinator(store)
        busy.value = true
        runCurrent()
        c.onResume(canPrompt = true)
        runCurrent()
        assertEquals(emptyList(), store.flows, "a running task isn't cut off")
        busy.value = false
        runCurrent()
        c.onResume(canPrompt = true)
        runCurrent()
        assertEquals(listOf(StoreUpdateType.IMMEDIATE), store.flows)
    }

    @Test
    fun `a full-screen update that stopped part way is resumed`() = runTest {
        val store = FakeStoreUpdates()
        store.answer = StoreUpdateState.Stalled
        val c = coordinator(store)
        c.onResume(canPrompt = false)
        runCurrent()
        assertEquals(listOf(StoreUpdateType.IMMEDIATE), store.flows)
    }

    @Test
    fun `Update starts Play's flexible screen, and not without a screen to start it from`() = runTest {
        val store = FakeStoreUpdates(StoreUpdateState.Available(versionCode = 110))
        val c = StoreUpdateCoordinator(store, { busy.value }, busy, { foreground }, cache, backgroundScope)
        c.update()
        runCurrent()
        assertEquals(emptyList(), store.flows)
        val detach = c.attach(launcher)
        c.update()
        runCurrent()
        assertEquals(listOf(StoreUpdateType.FLEXIBLE), store.flows)
        detach()
        c.update()
        runCurrent()
        assertEquals(1, store.flows.size)
    }

    @Test
    fun `the update-ready notice stays away after Not now`() = runTest {
        val c = coordinator(FakeStoreUpdates(StoreUpdateState.Downloaded))
        assertFalse(c.noticeDismissed.value)
        c.dismissNotice()
        assertTrue(c.noticeDismissed.value)
    }
}
