package dev.locus.core.data.acp

import dev.locus.core.data.ReadRace
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A file a message to a coding agent names goes inline only while it is small (#597): the read is capped, so a file
 * a Linux program grows between Locus's size check and its read goes as a link instead of filling the prompt.
 */
class MentionEmbedTest {
    @Test
    fun `small text goes inline, and a file grown past the cap at the read goes as a link`() = runTest {
        val g = TestGraph(backgroundScope)
        val notes = g.workspace.resolve("notes.md").apply { writeText("short notes\n") }
        val where = ExternalWhere.Phone("")
        val (inline, _) = g.externalAgents.mentionBlocks(where, listOf("notes.md"), embed = true).single()
        assertEquals("short notes\n", assertIs<AcpPromptBlock.Resource>(inline).text)

        ReadRace().use { race ->
            race.atNextOpen { notes.appendText("x".repeat(ExternalAgents.MAX_EMBED.toInt())) }
            val (block, _) = g.externalAgents.mentionBlocks(where, listOf("notes.md"), embed = true).single()
            assertTrue(race.opens > 0, "read through the checked opener")
            assertIs<AcpPromptBlock.Link>(block)
        }
    }
}
