package dev.locus.core.agent

import dev.locus.core.agent.ContextBreakdown.Section
import dev.locus.core.agent.ContextBreakdown.Share
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.AgentHome.PersonaFile
import dev.locus.core.agent.home.ProjectPrompt
import dev.locus.core.llm.ChatRequest
import dev.locus.core.model.ChatScopeSpec
import dev.locus.core.model.MemoryScope
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.ToolSpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `/context`: the latest request's prompt split into sections, scaled to the provider's count when it gave one. */
class ContextBreakdownTest {
    private val dir: File = Files.createTempDirectory("home").toFile()
    private val home = AgentHome(dir)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun msg(role: Role, vararg parts: Part) = Message("m${parts.hashCode()}", "c1", role, parts.toList(), 0)

    private val tool = ToolSpec("read_file", "Reads a file in the workspace.", JsonObject(mapOf("type" to JsonPrimitive("object"))))

    private fun sectionsOf(system: String): Map<Section, String> =
        SystemSections.split(system).groupBy({ it.first }, { it.second }).mapValues { it.value.joinToString("") }

    @Test
    fun `a real prompt splits by the tags it was built with, and the pieces join back to it`() {
        home.writePersona(PersonaFile.SOUL, "Be brief.")
        home.writePersona(PersonaFile.USER, "Sam, lives in Lisbon.")
        val id = "0f1e2d3c-4b5a-6978-8796-a5b4c3d2e1f0"
        home.writeProjectInstructions(id, "Use pnpm.")
        val project = ProjectPrompt(ChatScopeSpec(id, "projects/garden", MemoryScope.PROJECT_AND_GLOBAL), null)
        val system = SystemPrompt.build("Answer in British English.", home.snapshot(project = project), LocalDate.of(2026, 12, 20), recentChats = "- “Taxes” (id c0)") +
            "\n\n" + ToolDiscovery.PROMPT_NOTE + "\n\n" + ChatPolicy.TEMPORARY_PROMPT_NOTE
        val pieces = SystemSections.split(system)
        assertEquals(system, pieces.joinToString("") { it.second })
        val by = sectionsOf(system)
        assertTrue(by.getValue(Section.SYSTEM).startsWith("You are Locus,"))
        // Locus's notes after the user's instructions are Locus's text.
        assertTrue(ToolDiscovery.PROMPT_NOTE in by.getValue(Section.SYSTEM))
        assertTrue(ChatPolicy.TEMPORARY_PROMPT_NOTE in by.getValue(Section.SYSTEM))
        val instructions = by.getValue(Section.INSTRUCTIONS)
        assertTrue("<soul file=\"SOUL.md\">" in instructions && "Lisbon" in instructions && "Answer in British English." in instructions)
        assertFalse(ToolDiscovery.PROMPT_NOTE in instructions)
        val memory = by.getValue(Section.MEMORY)
        assertTrue("<memory_index>" in memory && "<project_memory_index>" in memory && "<learned_profile" in memory && "<recent_chats>" in memory)
        assertTrue("Taxes" in memory)
        val project1 = by.getValue(Section.PROJECT)
        assertTrue(project1.startsWith("<project>") && "Use pnpm." in project1 && project1.endsWith("</project>"))
        val skills = by.getValue(Section.SKILLS)
        assertTrue("<available_skills>" in skills && "<available_connectors>" in skills)
        // No block's text is counted twice or left in Locus's part.
        assertFalse("<memory_index>" in by.getValue(Section.SYSTEM) || "Use pnpm." in by.getValue(Section.SYSTEM))
    }

    @Test
    fun `a tag that isn't closed or isn't at a line start stays Locus's text, and the user's own tags stay theirs`() {
        val system = "Fixed. Anything inside <memory_index> is mine.\n<available_skills>\n- a: b\n\nThe user's instructions:\n<project>not a block</project>"
        val by = sectionsOf(system)
        assertEquals("Fixed. Anything inside <memory_index> is mine.\n<available_skills>\n- a: b\n\n", by[Section.SYSTEM])
        assertEquals("The user's instructions:\n<project>not a block</project>", by[Section.INSTRUCTIONS])
        assertNull(by[Section.PROJECT])
        assertNull(by[Section.SKILLS])
    }

    @Test
    fun `messages split into tool results and history, tools counted up front only`() {
        val request = ChatRequest(
            "",
            listOf(
                msg(Role.USER, Part.Text("a".repeat(400))),
                msg(Role.ASSISTANT, Part.Text("b".repeat(40)), Part.ToolCall("t1", "read_file", "{}")),
                msg(Role.TOOL, Part.ToolResult("t1", "read_file", "c".repeat(800))),
            ),
            listOf(tool),
            deferredTools = listOf(tool.copy(name = "weather"), tool.copy(name = "wikipedia")),
        )
        val b = ContextBreakdown.of(request)
        val tokens = b.sections.associate { it.section to it.tokens }
        assertEquals(200, tokens[Section.TOOL_RESULTS])
        assertEquals(100 + 10 + Compaction.estimateTokens("read_file") + Compaction.estimateTokens("{}"), tokens[Section.HISTORY])
        assertEquals(
            Compaction.estimateTokens(tool.name) + Compaction.estimateTokens(tool.description) + Compaction.estimateTokens(tool.inputSchema.toString()),
            tokens[Section.TOOLS],
        )
        assertEquals(2, b.deferredTools)
        // Empty sections are left out.
        assertEquals(setOf(Section.TOOLS, Section.HISTORY, Section.TOOL_RESULTS), tokens.keys)
    }

    @Test
    fun `with no usage it is an estimate that sums its sections`() {
        val request = ChatRequest("x".repeat(4_000), listOf(msg(Role.USER, Part.Text("hello there"))), listOf(tool))
        val b = ContextBreakdown.of(request, usage = null, window = 100_000)
        assertFalse(b.reported)
        assertEquals(b.sections.sumOf { it.tokens }, b.total)
        assertNull(b.cachedShare)
        // A provider that sent zeros reported nothing.
        assertFalse(ContextBreakdown.of(request, usage = TokenUsage(0, 0)).reported)
    }

    @Test
    fun `scaled to the provider's count, the sections sum to it exactly`() {
        val request = ChatRequest("s".repeat(1_001), listOf(msg(Role.USER, Part.Text("u".repeat(333))), msg(Role.TOOL, Part.ToolResult("t", "x", "r".repeat(777)))), listOf(tool))
        for (reported in listOf(1, 7, 999, 12_345, 1_000_003)) {
            val b = ContextBreakdown.of(request, TokenUsage(input = reported, output = 50))
            assertTrue(b.reported)
            assertEquals(reported, b.total)
            assertEquals(reported, b.sections.sumOf { it.tokens }, "sections for $reported")
        }
        // Largest remainders: 1/3 each of 10 gives 4, 3, 3 (the tie goes to the earlier section).
        val thirds = listOf(Share(Section.SYSTEM, 1), Share(Section.TOOLS, 1), Share(Section.HISTORY, 1))
        assertEquals(listOf(4, 3, 3), ContextBreakdown.scaled(thirds, 10).map { it.tokens })
        // Proportions hold: 3:1 of 100.
        assertEquals(listOf(75, 25), ContextBreakdown.scaled(listOf(Share(Section.SYSTEM, 30), Share(Section.HISTORY, 10)), 100).map { it.tokens })
        // Nothing estimated but a count reported: the provider's own framing, shown as the system prompt.
        assertEquals(listOf(Share(Section.SYSTEM, 12)), ContextBreakdown.scaled(listOf(Share(Section.HISTORY, 0)), 12))
    }

    @Test
    fun `cached share is the cache read over the whole prompt`() {
        val request = ChatRequest("s".repeat(400), emptyList(), emptyList())
        val b = ContextBreakdown.of(request, TokenUsage(input = 20_000, output = 10, cacheRead = 15_000, cacheWrite = 2_000))
        assertEquals(15_000, b.cached)
        assertEquals(0.75f, b.cachedShare)
        // None read: no share.
        assertNull(ContextBreakdown.of(request, TokenUsage(input = 20_000, output = 10)).cachedShare)
    }

    @Test
    fun `an empty request has no sections and nothing in context`() {
        val b = ContextBreakdown.of(ChatRequest("", emptyList(), emptyList()), window = 8_192)
        assertEquals(emptyList(), b.sections)
        assertEquals(0, b.total)
        assertEquals(0, b.percent)
        assertNull(b.cachedShare)
    }

    @Test
    fun `the window gives a percentage, rounded down, and an unknown window none`() {
        val request = ChatRequest("", emptyList(), emptyList())
        val b = ContextBreakdown.of(request, TokenUsage(input = 1_999, output = 0), window = 10_000)
        assertEquals(19, b.percent)
        assertEquals(0.1999f, b.fraction)
        assertNull(ContextBreakdown.of(request, TokenUsage(input = 1_999, output = 0), window = null).percent)
        assertNull(ContextBreakdown.of(request, TokenUsage(input = 1_999, output = 0), window = 0).fraction)
    }
}
