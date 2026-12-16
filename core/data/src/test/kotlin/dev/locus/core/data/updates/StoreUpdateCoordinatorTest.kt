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
private const val RESULT_CANCELED = 0
private const val RESULT_IN_APP_UPDATE_FAILED = 1

class StoreUpdateCoordinatorTest {
    private val busy = MutableStateFlow(false)

    /** A task that started a moment ago and hasn't reached [busy] yet: AgentRunner counts it first. */
    private var startingTask = false
    private val locked = MutableStateFlow(false)
    private var foreground = true
    private val cache = InMemoryUpdateCache()
    private val launcher = UpdateFlowLauncher { _, _, _, _ -> }

    private fun TestScope.coordinator(store: StoreUpdates?): StoreUpdateCoordinator =
        StoreUpdateCoordinator(store, { busy.value || startingTask }, busy, { foreground }, cache, backgroundScope, restartDelayMillis = 5_000, locked = locked)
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
    fun `a full-screen update that stopped part way is resumed, but not during setup`() = runTest {
        val store = FakeStoreUpdates()
        store.answer = StoreUpdateState.Stalled
        val c = coordinator(store)
        c.onResume(canPrompt = false)
        runCurrent()
        assertEquals(emptyList(), store.flows, "setup isn't taken over by Play's screen")
        c.onResume(canPrompt = true)
        runCurrent()
        assertEquals(listOf(StoreUpdateType.IMMEDIATE), store.flows)
    }

    @Test
    fun `an urgent update doesn't go full screen during setup`() = runTest {
        val store = FakeStoreUpdates()
        store.answer = StoreUpdateState.Available(versionCode = 110, priority = 5, immediateAllowed = true)
        val c = coordinator(store)
        c.onResume(canPrompt = false)
        runCurrent()
        assertEquals(emptyList(), store.flows)
        assertEquals(0, cache.value.storePromptedVersion)
    }

    @Test
    fun `a full-screen update the user closed isn't forced again, Play's prompt is offered instead`() = runTest {
        val store = FakeStoreUpdates()
        store.answer = StoreUpdateState.Available(versionCode = 110, priority = 4, immediateAllowed = true)
        val c = coordinator(store)
        c.onResume(canPrompt = true)
        runCurrent()
        assertEquals(listOf(StoreUpdateType.IMMEDIATE), store.flows)
        c.onFlowResult(RESULT_CANCELED)
        c.onResume(canPrompt = true)
        runCurrent()
        c.onResume(canPrompt = true)
        runCurrent()
        assertEquals(listOf(StoreUpdateType.IMMEDIATE, StoreUpdateType.FLEXIBLE), store.flows, "no loop of full-screen updates")
        assertEquals(listOf(RESULT_CANCELED), store.results)
    }

    @Test
    fun `a full-screen update that failed isn't started again by itself`() = runTest {
        val store = FakeStoreUpdates()
        store.answer = StoreUpdateState.Available(versionCode = 110, priority = 5, immediateAllowed = true, flexibleAllowed = false)
        val c = coordinator(store)
        c.onResume(canPrompt = true)
        runCurrent()
        c.onFlowResult(RESULT_IN_APP_UPDATE_FAILED)
        repeat(3) {
            c.onResume(canPrompt = true)
            runCurrent()
        }
        assertEquals(listOf(StoreUpdateType.IMMEDIATE), store.flows)
        // A newer version is urgent in its own right.
        store.answer = StoreUpdateState.Available(versionCode = 120, priority = 5, immediateAllowed = true, flexibleAllowed = false)
        c.onResume(canPrompt = true)
        runCurrent()
        assertEquals(listOf(StoreUpdateType.IMMEDIATE, StoreUpdateType.IMMEDIATE), store.flows)
    }

    @Test
    fun `a stalled update the user closed again waits for Resume`() = runTest {
        val store = FakeStoreUpdates()
        store.answer = StoreUpdateState.Stalled
        val c = coordinator(store)
        c.onResume(canPrompt = true)
        runCurrent()
        c.onFlowResult(RESULT_CANCELED)
        c.onResume(canPrompt = true)
        runCurrent()
        assertEquals(listOf(StoreUpdateType.IMMEDIATE), store.flows)
        c.update()
        runCurrent()
        assertEquals(listOf(StoreUpdateType.IMMEDIATE, StoreUpdateType.IMMEDIATE), store.flows, "Resume in About")
    }

    @Test
    fun `Update uses the full-screen flow when Play allows only that, and not under a task`() = runTest {
        val store = FakeStoreUpdates(StoreUpdateState.Available(versionCode = 110, flexibleAllowed = false, immediateAllowed = true))
        val c = coordinator(store)
        startingTask = true
        c.update()
        runCurrent()
        assertEquals(emptyList(), store.flows, "the full-screen update restarts Locus")
        startingTask = false
        c.update()
        runCurrent()
        assertEquals(listOf(StoreUpdateType.IMMEDIATE), store.flows)
    }

    @Test
    fun `a task that just started is seen before every restart`() = runTest {
        val store = FakeStoreUpdates(StoreUpdateState.Downloaded)
        val c = coordinator(store)
        // Tapped Restart as a task started.
        startingTask = true
        c.requestRestart()
        runCurrent()
        assertEquals(StoreRestart.WaitingForTask, c.restart.value)
        assertEquals(0, store.completed)
        // The task ends and the notice starts; another starts within its seconds, unannounced.
        startingTask = false
        advanceTimeBy(3_001)
        runCurrent()
        assertEquals(StoreRestart.Restarting, c.restart.value)
        startingTask = true
        advanceTimeBy(5_001)
        runCurrent()
        assertEquals(0, store.completed, "the notice's end looks again")
        assertEquals(StoreRestart.WaitingForTask, c.restart.value)
        // In the background, the same.
        foreground = false
        startingTask = false
        advanceTimeBy(3_001)
        runCurrent()
        assertEquals(1, store.completed)
    }

    @Test
    fun `in the background a task that just started still holds the restart`() = runTest {
        val store = FakeStoreUpdates(StoreUpdateState.Downloaded)
        val c = coordinator(store)
        busy.value = true
        runCurrent()
        c.requestRestart()
        foreground = false
        startingTask = true
        busy.value = false
        runCurrent()
        assertEquals(0, store.completed)
        assertEquals(StoreRestart.WaitingForTask, c.restart.value)
    }

    @Test
    fun `the restart notice doesn't run out while Locus is locked`() = runTest {
        val store = FakeStoreUpdates(StoreUpdateState.Downloaded)
        val c = coordinator(store)
        busy.value = true
        runCurrent()
        c.requestRestart()
        busy.value = false
        runCurrent()
        assertEquals(StoreRestart.Restarting, c.restart.value)
        advanceTimeBy(3_000)
        locked.value = true
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(0, store.completed, "nobody can see the notice or say Not now")
        locked.value = false
        runCurrent()
        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(0, store.completed, "the notice starts over after unlocking")
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(1, store.completed)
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
