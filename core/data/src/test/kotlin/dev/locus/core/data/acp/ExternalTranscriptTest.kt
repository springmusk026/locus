package dev.locus.core.data.acp

import org.junit.Test
import kotlin.test.assertEquals

/** How the agent's chunks become messages: one message's chunks join, separate messages never run together. */
class ExternalTranscriptTest {
    private fun ExternalTranscript.text(t: String, id: String? = null) = apply(AcpUpdate.AgentText(t, id))

    private val agentTexts: ExternalTranscript.() -> List<String> = { items.filterIsInstance<ExternalItem.Agent>().map { it.text } }

    @Test
    fun `chunks of one message join, with or without an id`() {
        val noIds = ExternalTranscript().user("Hi", 0).text("Hel").text("lo.")
        assertEquals(listOf("Hello."), noIds.agentTexts())
        val ids = ExternalTranscript().user("Hi", 0).text("Hel", "m1").text("lo.", "m1")
        assertEquals(listOf("Hello."), ids.agentTexts())
    }

    @Test
    fun `a message with another id starts its own item`() {
        val t = ExternalTranscript().user("Hi", 0).text("I read the file.", "m1").text("Now I'll fix it.", "m2")
        assertEquals(listOf("I read the file.", "Now I'll fix it."), t.agentTexts())
    }

    @Test
    fun `a message with an id after one without starts its own item, and the other way round`() {
        val t = ExternalTranscript().user("Hi", 0).text("I read the file.").text("Now I'll fix it.", "m2").text("Done.")
        assertEquals(listOf("I read the file.", "Now I'll fix it.", "Done."), t.agentTexts())
    }

    @Test
    fun `text after a turn has ended is a new message, not the end of the last one`() {
        val t = ExternalTranscript().user("Hi", 0).text("I read the file.").settle().text("Anything else?")
        assertEquals(listOf("I read the file.", "Anything else?"), t.agentTexts())
    }

    @Test
    fun `a file in the same message joins it`() {
        val file = ExternalFile("a.png", "image/png", "/root/a.png", stored = false)
        val t = ExternalTranscript().user("Hi", 0).text("Here:", "m1").apply(AcpUpdate.AgentFile(file, "m1"))
        assertEquals(1, t.items.filterIsInstance<ExternalItem.Agent>().single().files.size)
    }
}
