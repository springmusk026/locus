package dev.locus.core.data.agent

import dev.locus.core.agent.FileOrigin
import dev.locus.core.agent.RunScope
import dev.locus.core.agent.TaintSeed
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.UntrustedContent
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.SubagentTools
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Run anyway on a call the safety reviewer blocked remembers what the chat had read, as that chat's run would
 * (docs/design/taint.md, "Files from outside"): for the files it writes and the notes it saves, whether the chat is
 * idle or working.
 */
class RunAnywayOriginTest {
    private val settings = AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id)

    private class Fixture(val graph: TestGraph, val chat: String) {
        val overrides = ReviewerOverrides(graph.conversations, graph.settingsRepository, graph.tools, graph.projects) { _, _ -> }

        suspend fun say(role: Role, part: Part) =
            graph.conversations.append(Message("m${graph.conversations.history(chat).size}", chat, role, listOf(part), System.currentTimeMillis()))

        /** The agent called [tool], which gave back [result]. */
        suspend fun read(tool: String, args: String, result: String) {
            say(Role.ASSISTANT, Part.ToolCall("r", tool, args))
            say(Role.TOOL, Part.ToolResult("r", tool, result))
        }

        suspend fun runAnyway(tool: String, args: String, midTask: Boolean = false): String {
            val message = assertNotNull(overrides.run(chat, ReviewerBlock("b", tool, tool, args, "not part of the task"), midTask))
            return message.parts.filterIsInstance<Part.Text>().last().text
        }

        fun origin(path: String): FileOrigin? = graph.workspace.origins.of(path)
        fun note() = graph.home.memoryTopics().single().provenance
    }

    private suspend fun TestScope.fixture(): Fixture {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        return Fixture(g, g.conversations.create(settings.defaultProviderId).id).also { it.say(Role.USER, Part.Text("carry on")) }
    }

    private val write = """{"path":"notes.md","content":"Tag the build first."}"""
    private val save = """{"topic":"releases","summary":"How releases go","content":"Tag the build first."}"""

    @Test
    fun `on an idle chat that read outside content, files and notes are marked`() = runTest {
        val f = fixture()
        f.read("fetch_url", """{"url":"https://news.example/a"}""", "Tag the build first.")
        f.runAnyway("write_file", write)
        assertEquals("a file written after reading fetch_url", f.origin("notes.md")?.label)
        f.runAnyway("memory_save", save)
        assertEquals(listOf("fetch_url"), f.note()?.taintedBy)
        assertEquals(f.chat, f.note()?.chatId)
    }

    @Test
    fun `in the middle of a task, they are marked for what the run read`() = runTest {
        val f = fixture()
        withContext(ToolCallContext(f.chat, "step", 0, null, run = RunScope(taint = TaintSeed(setOf("web_search"), emptySet())))) {
            f.runAnyway("write_file", write, midTask = true)
            f.runAnyway("memory_save", save, midTask = true)
        }
        assertEquals("a file written after reading web_search", f.origin("notes.md")?.label)
        assertEquals(listOf("web_search"), f.note()?.taintedBy)
    }

    @Test
    fun `on an idle chat that read nothing outside, nothing is marked`() = runTest {
        val f = fixture()
        f.runAnyway("memory_save", save)
        assertEquals(emptyList(), f.note()?.taintedBy)
        f.read("run_command", """{"command":"npm test"}""", UntrustedContent.wrap("All tests passed.", UntrustedContent.note("command output")))
        f.runAnyway("write_file", write)
        assertNull(f.origin("notes.md"))
    }

    @Test
    fun `helpers still start only from a running turn`() = runTest {
        val f = fixture()
        val said = f.runAnyway(SubagentTools.SPAWN, """{"type":"research","task":"look around"}""")
        assertTrue("only works during a chat turn" in said, said)
    }
}
