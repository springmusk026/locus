package dev.locus.core.data.acp

import dev.locus.core.data.acp.FakeAcpAgent.Companion.text
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The SSH link's watch ([ExternalLinkWatch]; docs/design/external-agents.md, "When the SSH connection drops"): checked
 * after a network switch and after a silence in a turn, cut when nothing answers, and quiet while the chat is idle.
 */
class ExternalLinkWatchTest {
    private class Watched(val agent: FakeAcpAgent, val watch: ExternalLinkWatch, val switches: MutableStateFlow<Long>, val turn: MutableStateFlow<Boolean>)

    private fun TestScope.watched(): Watched {
        val agent = FakeAcpAgent(backgroundScope)
        val switches = MutableStateFlow(0L)
        val turn = MutableStateFlow(false)
        val watch = ExternalLinkWatch(agent, switches, turn, ExternalLinkTimings(now = { testScheduler.currentTime }))
        backgroundScope.launch { watch.run() }
        // Every line the agent writes is read, as the connection does.
        backgroundScope.launch { while (watch.readLine() != null) Unit }
        runCurrent()
        return Watched(agent, watch, switches, turn)
    }

    @Test
    fun `after a network switch the link is checked at once, twice within 10 s each, then cut`() = runTest {
        val w = watched()
        w.agent.answering = null
        w.switches.value = 1
        runCurrent()
        assertEquals(1, w.agent.checks.get())
        advanceTimeBy(10_001)
        assertEquals(2, w.agent.checks.get())
        assertTrue(w.agent.drops.isEmpty())
        advanceTimeBy(10_000)
        assertEquals(listOf(ExternalLinkWatch.SWITCHED), w.agent.drops)
        assertIs<AcpEnd.Disconnected>(w.agent.ended())
    }

    @Test
    fun `a switch the machine answers keeps the link`() = runTest {
        val w = watched()
        w.switches.value = 1
        advanceTimeBy(60_000)
        assertEquals(1, w.agent.checks.get())
        assertTrue(w.agent.drops.isEmpty())
    }

    @Test
    fun `a turn silent for 45 s is checked, then again after 20 s, then cut`() = runTest {
        val w = watched()
        w.agent.answering = null
        w.turn.value = true
        advanceTimeBy(44_999)
        assertEquals(0, w.agent.checks.get())
        advanceTimeBy(2)
        assertEquals(1, w.agent.checks.get())
        advanceTimeBy(20_000)
        assertEquals(2, w.agent.checks.get())
        advanceTimeBy(20_000)
        assertEquals(listOf(ExternalLinkWatch.SILENT), w.agent.drops)
    }

    @Test
    fun `anything heard starts the 45 s again, and an answered check too`() = runTest {
        val w = watched()
        w.turn.value = true
        advanceTimeBy(40_000)
        w.agent.update(text("still working"))
        advanceTimeBy(40_000)
        assertEquals(0, w.agent.checks.get(), "a line 40 s in: 45 s from then")
        advanceTimeBy(6_000)
        assertEquals(1, w.agent.checks.get())
        // Answered: the next check is 45 s later, not 20.
        advanceTimeBy(44_000)
        assertEquals(1, w.agent.checks.get())
        advanceTimeBy(2_000)
        assertEquals(2, w.agent.checks.get())
        assertTrue(w.agent.drops.isEmpty())
    }

    @Test
    fun `a line during a check counts as an answer`() = runTest {
        val w = watched()
        w.agent.answering = null
        w.turn.value = true
        advanceTimeBy(45_001)
        assertEquals(1, w.agent.checks.get())
        w.agent.update(text("here"))
        advanceTimeBy(60_000)
        assertTrue(w.agent.drops.isEmpty())
    }

    @Test
    fun `nothing is sent while the chat is idle`() = runTest {
        val w = watched()
        w.agent.answering = null
        advanceTimeBy(30 * 60_000L)
        assertEquals(0, w.agent.checks.get())
        // A turn that ended before its silence was up isn't checked either.
        w.turn.value = true
        advanceTimeBy(30_000)
        w.turn.value = false
        advanceTimeBy(30 * 60_000L)
        assertEquals(0, w.agent.checks.get())
        assertTrue(w.agent.drops.isEmpty())
    }
}
