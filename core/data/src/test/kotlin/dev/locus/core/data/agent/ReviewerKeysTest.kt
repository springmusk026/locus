package dev.locus.core.data.agent

import dev.locus.core.agent.ReviewContext
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.TestVault
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A chat's reviewer is told nothing the vault holds (docs/design/auto-mode.md). */
class ReviewerKeysTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        reviewerMode = ReviewerMode.REVIEW_ASKS, toolPolicies = mapOf("write_file" to ToolPolicy.ASK),
    )
    private val write = ScriptedProvider.toolCall("c1", "write_file", """{"path":"a.txt","content":"login $KEY"}""")

    private fun TestGraph.reviews() = requests.filter { it.url.host == "llm.test" }
        .map { (it.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty() }.filter { "safety reviewer for an AI agent" in it }

    @Test
    fun `saved keys are taken out of what the reviewer is sent, also one across the cut of a long message`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.secrets.put("connector_key", KEY)
        g.script(write, ScriptedProvider.text("""{"verdict":"allow","reason":"you asked"}"""), ScriptedProvider.text("Done."))
        val chat = g.conversations.create(settings.defaultProviderId).id
        g.runner.send(chat, "x ".repeat(ReviewContext.MAX_MESSAGE_CHARS / 2 - 2) + KEY + " write a.txt")
        g.runner.states.first { g.requests.size >= 3 && it[chat]?.running != true }
        val review = g.reviews().single()
        assertTrue("[secret]" in review)
        assertFalse(KEY.take(4) in review)
    }

    @Test
    fun `while the vault can't be read there is nothing to take them out with`() = runTest {
        val vault = TestVault(open = true)
        val g = TestGraph(backgroundScope, settings, vault = vault)
        g.secrets.put("connector_key", KEY)
        assertEquals("[secret]", g.reviewer.scrubber()?.scrub(KEY))
        vault.setOpen(false)
        assertNull(g.reviewer.scrubber())
    }

    private companion object {
        /** No pattern knows it: only the vault does. */
        const val KEY = "QZVK-correct-horse"
    }
}
