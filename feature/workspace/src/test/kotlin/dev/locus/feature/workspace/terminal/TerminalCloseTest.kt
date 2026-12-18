package dev.locus.feature.workspace.terminal

import dev.locus.core.terminal.TerminalTab
import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Closing a terminal asks first only while its shell still runs (#555). */
class TerminalCloseTest {
    private val tabs = listOf(TerminalTab(1, 1), TerminalTab(2, 2, exitStatus = 0), TerminalTab(3, 3, exitStatus = 137))

    @Test
    fun `a live shell asks before it's closed`() = assertTrue(closeAsks(tabs, 1))

    @Test
    fun `an ended shell closes at once, whatever its status`() {
        assertFalse(closeAsks(tabs, 2))
        assertFalse(closeAsks(tabs, 3))
    }

    @Test
    fun `a tab that's gone has nothing to ask about`() = assertFalse(closeAsks(tabs, 9))
}
