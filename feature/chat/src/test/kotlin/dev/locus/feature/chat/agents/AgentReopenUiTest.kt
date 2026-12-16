package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpSessionInfo
import dev.locus.core.data.acp.AcpSessionPage
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPhase
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The chat while its agent starts by itself, and the earlier sessions sheet from its last list (docs/design/external-agents.md, "Reopening a chat"). */
class AgentReopenUiTest {
    private val connecting = ExternalPhase.Connecting(ExternalPhase.Connecting.Step.HANDSHAKE)

    @Test
    fun `the box sends while the agent starts, and holds once a message waits`() {
        assertFalse(ExternalChatState(phase = connecting).busy)
        assertTrue(ExternalChatState(phase = connecting, queued = "Fix it").busy)
        assertTrue(ExternalChatState(phase = ExternalPhase.Working(0)).busy)
        assertFalse(ExternalChatState(phase = ExternalPhase.SignIn(emptyList(), null), queued = "Fix it").busy)
    }

    private fun info(id: String) = AcpSessionInfo(id, "/workspace", "Session $id", null)

    @Test
    fun `the sheet opens on the last list while the agent is asked again, without the chat's own session`() {
        assertEquals(SessionsUi.Loading, SessionsUi.opening(null))
        val opened = SessionsUi.opening(AcpSessionPage(listOf(info("a"), info("own"), info("b")), next = "p2"), own = "own")
        assertEquals(SessionsUi.Loaded(listOf(info("a"), info("b")), "p2", refreshing = true), opened)
    }

    @Test
    fun `a new answer replaces the last list, a failed one keeps it and says so`() {
        val shown = SessionsUi.Loaded(listOf(info("a")), null, refreshing = true)
        val fresh = SessionsUi.answered(shown, null, Result.success(AcpSessionPage(listOf(info("c"), info("a")), null)))
        assertEquals(SessionsUi.Loaded(listOf(info("c"), info("a")), null), fresh)
        val failed = SessionsUi.answered(shown, null, Result.failure(IllegalStateException("The agent isn't running.")))
        assertEquals(SessionsUi.Loaded(listOf(info("a")), null, refreshFailed = true), failed)
        // With nothing from last time, the error itself.
        assertEquals(SessionsUi.Failed("boom"), SessionsUi.answered(SessionsUi.Loading, null, Result.failure(IllegalStateException("boom"))))
        // Closed meanwhile: dropped.
        assertEquals(null, SessionsUi.answered(null, null, Result.success(AcpSessionPage(emptyList(), null))))
    }

    @Test
    fun `a later page goes after the ones shown`() {
        val shown = SessionsUi.Loaded(listOf(info("a")), "p2", loadingMore = true)
        val more = SessionsUi.answered(shown, "p2", Result.success(AcpSessionPage(listOf(info("b")), null)))
        assertEquals(SessionsUi.Loaded(listOf(info("a"), info("b")), null), more)
    }
}
