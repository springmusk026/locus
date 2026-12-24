package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpCommand
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A lone `/context` where Locus offers it opens the sheet and isn't sent to the agent. */
class SendOrContextTest {
    @Test
    fun `a lone context word opens the sheet and clears the box`() {
        var opened = 0
        val sent = mutableListOf<String>()
        assertTrue(sendOrContext("  /context \n", { opened++ }) { sent += it; true })
        assertEquals(1, opened)
        assertEquals(emptyList(), sent)
    }

    @Test
    fun `other text and an agent's own context go to the agent`() {
        var opened = 0
        val sent = mutableListOf<String>()
        sendOrContext("/context please", { opened++ }) { sent += it; true }
        sendOrContext("/context", null) { sent += it; true }
        assertEquals(0, opened)
        assertEquals(listOf("/context please", "/context"), sent)
    }

    @Test
    fun `a lone usage word opens Usage and limits, unless it's the agent's`() {
        var opened = 0
        val sent = mutableListOf<String>()
        val usage = { commands: List<AcpCommand> -> UsageCommand(freeUsageWords(commands)) { opened++ } }
        val send = { text: String -> sent += text; true }
        assertTrue(sendOrContext(" /usage ", null, usage(emptyList()), send))
        assertTrue(sendOrContext("/limits", null, usage(emptyList()), send))
        assertEquals(2, opened)
        // Kiro and Claude Code have a /usage of their own: it goes to them, and Locus keeps /limits.
        val own = usage(listOf(AcpCommand("Usage", null)))
        sendOrContext("/usage", null, own, send)
        sendOrContext("/limits", null, own, send)
        sendOrContext("/usage today", null, usage(emptyList()), send)
        assertEquals(3, opened)
        assertEquals(listOf("/usage", "/usage today"), sent)
    }
}
