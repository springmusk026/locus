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
 * session hasn't noticed yet. A grant on that one file (Locus's own Open with) still opens it; a tree
 * grant or the Files app gets nothing.
 */
class WorkspaceLockGateTest {
    private var now = 0L

    @Test
    fun `the Files app loses the workspace once Locus would ask for the unlock`() = runTest {
        val graph = TestGraph(backgroundScope)
        val lock = AppLock.forTest(graph.settingsRepository, DeviceSecurity { true }, backgroundScope) { now }
        suspend fun browsing(): Boolean = lock.lockedNow().let { locked -> WorkspaceLockGate.refuses(own = false, browsing = true, granted = false) { locked } }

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
        val locked = { lock.status.value!!.lockedAt(now) }
        assertFalse(WorkspaceLockGate.refuses(own = false, browsing = false, granted = true, locked), "an app holding a grant for that file")
        assertFalse(WorkspaceLockGate.refuses(own = true, browsing = false, granted = false, locked), "Locus itself")
        assertTrue(WorkspaceLockGate.refuses(own = false, browsing = false, granted = false, locked), "an app with a tree grant has none on the document")
        assertTrue(WorkspaceLockGate.refuses(own = false, browsing = true, granted = true, locked), "the Files app, whatever it holds")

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
