package dev.locus.feature.chat.agents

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
}
