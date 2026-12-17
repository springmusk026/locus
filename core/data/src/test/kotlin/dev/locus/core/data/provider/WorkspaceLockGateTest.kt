package dev.locus.core.data.provider

import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Lock Locus covers the workspace in the Files app and other apps' pickers (#541): browsing is refused
 * whenever Locus would ask for the unlock, including while it's away past "Lock after", when its own
 * session hasn't noticed yet. A grant for one file (Locus's own Open with) isn't browsing.
 */
class WorkspaceLockGateTest {
    private var now = 0L

    @Test
    fun `the Files app loses the workspace once Locus would ask for the unlock`() = runTest {
        val graph = TestGraph(backgroundScope)
        val lock = AppLock.forTest(graph.settingsRepository, DeviceSecurity { true }, backgroundScope) { now }
        suspend fun browsing(): Boolean = lock.lockedNow().let { locked -> WorkspaceLockGate.refuses(browsing = true) { locked } }

        // Off: open.
        runCurrent()
        assertFalse(lock.lockedNow())

        lock.setEnabled(true)
        lock.setLockAfter(5)
        runCurrent()
        assertFalse(browsing(), "just unlocked, on screen")

        now = 1_000; lock.onBackground()
        runCurrent()
        now = 200_000
        assertFalse(browsing(), "away less than five minutes")
        now = 301_000
        assertTrue(browsing(), "away five minutes: locked although Locus hasn't come back")
        assertFalse(WorkspaceLockGate.refuses(browsing = false) { lock.status.value!!.lockedAt(now) }, "an app holding a grant for one file")

        now = 302_000; lock.onForeground(); lock.unlocked()
        runCurrent()
        assertFalse(browsing(), "unlocked again")
    }

    @Test
    fun `a new process is locked until the user unlocks`() = runTest {
        val graph = TestGraph(backgroundScope)
        AppLock.forTest(graph.settingsRepository, DeviceSecurity { true }, backgroundScope) { now }.setEnabled(true)
        val fresh = AppLock.forTest(graph.settingsRepository, DeviceSecurity { true }, backgroundScope) { now }
        runCurrent()
        assertTrue(fresh.lockedNow())
    }
}
