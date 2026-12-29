package dev.locus.core.data.repository

import dev.locus.core.agent.home.LearnedProfile
import dev.locus.core.agent.home.MemoryAuthor
import dev.locus.core.agent.home.NotedSave
import dev.locus.core.agent.home.UndoOutcome
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * "About you" (docs/design/learning.md): what the agent saves to the profile reaches new chats' prompts only. A chat
 * that already exists keeps its prompt byte for byte, so its cached prefix stays valid; a temporary chat never gets
 * the profile. Also Library's side of it: the user's edits are checked like the agent's, Undo from the chat, lessons.
 */
class LearnedProfilePromptTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        toolPolicies = mapOf("memory_save" to ToolPolicy.ALLOW),
    )
    private val provider = ScriptedProvider.config.id

    private fun TestGraph.lastBody(): String =
        (requests.last { it.url.host == "llm.test" }.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()

    private suspend fun TestGraph.turn(chat: String, text: String) {
        val before = conversations.history(chat).count { it.role == Role.ASSISTANT && it.parts.none { p -> p is Part.ToolCall } }
        runner.send(chat, text)
        conversations.observeMessages(chat).first { m -> m.count { it.role == Role.ASSISTANT && it.parts.none { p -> p is Part.ToolCall } } > before }
    }

    private fun TestGraph.learning() = LearningRepository(home, settingsRepository, library, secrets, database.conversationDao, database.projectDao, io)

    private val save = ScriptedProvider.toolCall(
        "p1", "memory_save", """{"topic":"learned profile","summary":"Vegetarian","content":"- Vegetarian"}""",
    )

    @Test
    fun `a profile save reaches new chats only, an existing chat's prompt is unchanged, temporary chats never`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.script(ScriptedProvider.text("one"), save, ScriptedProvider.text("Noted."), ScriptedProvider.text("three"))
        val old = g.conversations.create(provider)
        assertTrue("<learned_profile" in old.systemPrompt)
        assertFalse("- Vegetarian" in old.systemPrompt)
        g.turn(old.id, "hi")
        val firstSystem = old.systemPrompt

        g.turn(old.id, "I'm vegetarian")
        assertEquals(listOf("Vegetarian"), g.home.profile.lines().map { it.text })
        assertEquals(MemoryAuthor.AGENT, g.home.profile.lines().single().origin?.by)
        assertEquals(old.id, g.home.profile.lines().single().origin?.chatId)

        // The existing chat keeps its prompt and sends it unchanged.
        assertEquals(firstSystem, assertNotNull(g.conversations.get(old.id)).systemPrompt)
        g.turn(old.id, "again")
        assertFalse("- Vegetarian" in g.lastBody().substringBefore("I'm vegetarian"))

        // A new chat has the line; a temporary chat has no profile at all.
        val fresh = g.conversations.create(provider)
        assertTrue("<learned_profile file=\"PROFILE.md\">" in fresh.systemPrompt)
        assertTrue("- Vegetarian" in fresh.systemPrompt)
        val temporary = g.conversations.create(provider, temporary = true)
        assertFalse("learned_profile" in temporary.systemPrompt)
        assertFalse("Vegetarian" in temporary.systemPrompt)
    }

    @Test
    fun `undo from the chat restores the profile while it is as the save left it`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.script(save, ScriptedProvider.text("Noted."))
        val chat = g.conversations.create(provider)
        g.turn(chat.id, "I'm vegetarian")
        val noted = NotedSave("p1", LearnedProfile.SLUG, "Vegetarian", profile = true)

        assertEquals(setOf("p1"), g.library.notedUndoable(chat.id, listOf(noted), null))
        assertEquals(UndoOutcome.UNDONE, g.library.undoNoted(chat.id, noted, null))
        assertTrue(g.home.profile.lines().isEmpty())
        assertEquals(emptySet(), g.library.notedUndoable(chat.id, listOf(noted), null))
    }

    @Test
    fun `undo of a note the user changed since keeps their change`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.script(
            ScriptedProvider.toolCall("n1", "memory_save", """{"topic":"units","summary":"Metric units","content":"Prefers metric."}"""),
            ScriptedProvider.text("Noted."),
        )
        val chat = g.conversations.create(provider)
        g.turn(chat.id, "use metric")
        val noted = NotedSave("n1", "units", "Metric units", profile = false)
        assertEquals(setOf("n1"), g.library.notedUndoable(chat.id, listOf(noted), null))

        g.home.saveMemory("units", "Metric units", "Prefers metric, except feet for altitude.", by = MemoryAuthor.USER)
        assertEquals(emptySet(), g.library.notedUndoable(chat.id, listOf(noted), null))
        assertEquals(UndoOutcome.CHANGED, g.library.undoNoted(chat.id, noted, null))
        assertTrue("feet for altitude" in g.home.readMemory("units").orEmpty())
    }

    @Test
    fun `lines the user types are checked like the agent's`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.secrets.put("connector.bank", "hunter2-correct-horse")
        val learning = g.learning()

        assertNull(learning.add("Lives in Lisbon"))
        assertEquals(LineRefusal.EMPTY, learning.add("   "))
        assertEquals(LineRefusal.TOO_LONG, learning.add("y".repeat(LearnedProfile.MAX_LINE + 1)))
        assertEquals(LineRefusal.SECRET, learning.add("My bank password is hunter2-correct-horse"))
        assertEquals(LineRefusal.SECRET, learning.add("Card 4111 1111 1111 1111"))
        assertEquals(LineRefusal.GONE, learning.edit("Not there", "Lives in Porto"))
        assertNull(learning.edit("Lives in Lisbon", "Lives in Porto"))
        assertEquals(listOf("Lives in Porto"), g.home.profile.lines().map { it.text })
        assertEquals(MemoryAuthor.USER, g.home.profile.lines().single().origin?.by)

        // Up to the cap, then no more.
        var i = 0
        while (learning.add("Fact $i " + "z".repeat(LearnedProfile.MAX_LINE - 10)) == null) i++
        assertEquals(LineRefusal.FULL, learning.add("Fact ${i + 1} " + "z".repeat(LearnedProfile.MAX_LINE - 10)))
        assertTrue(g.home.profile.size() <= LearnedProfile.MAX_CHARS)
        val about = learning.aboutYou.first { it.lines.size == i + 1 }
        assertTrue(about.full)

        assertTrue(learning.forget("Lives in Porto"))
        learning.forgetAll()
        assertTrue(g.home.profile.lines().isEmpty())
        assertTrue(learning.aboutYou.first { it.lines.isEmpty() }.lines.isEmpty())
    }

    @Test
    fun `About you follows every change while it's open`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val learning = g.learning()
        g.home.lessonProposals.add(
            dev.locus.core.agent.home.LessonProposal(
                id = "a", projectId = null, topic = "site-quirks", summary = "s", content = "c", replaces = false,
                chatId = null, taintedBy = listOf("web_read"), createdAt = 1L,
            ),
        )
        val shown = learning.aboutYou.stateIn(backgroundScope)
        suspend fun shows(what: String, check: (AboutYou) -> Boolean) =
            assertNotNull(withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { shown.first(check) } }, "$what doesn't show: ${shown.value}")

        assertNull(learning.add("Lives in Lisbon"))
        shows("a new line") { it.lines.map { l -> l.line.text } == listOf("Lives in Lisbon") }
        assertNull(learning.edit("Lives in Lisbon", "Lives in Porto"))
        shows("an edit") { it.lines.map { l -> l.line.text } == listOf("Lives in Porto") }
        assertNull(learning.add("Is vegetarian"))
        shows("a second line") { it.lines.size == 2 }
        assertTrue(learning.forget("Lives in Porto"))
        shows("forgetting a line") { it.lines.map { l -> l.line.text } == listOf("Is vegetarian") }
        learning.dismissLesson("a")
        shows("dismissing a lesson") { it.lessons.isEmpty() }
        learning.forgetAll()
        shows("forgetting everything") { it.lines.isEmpty() }
    }

    @Test
    fun `pausing learning shows, and the agent's profile saves are refused`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val learning = g.learning()
        learning.setPaused(true)
        assertTrue(learning.aboutYou.first { it.paused }.paused)

        g.script(save, ScriptedProvider.text("Paused."))
        val chat = g.conversations.create(provider)
        g.turn(chat.id, "I'm vegetarian")
        assertTrue(g.home.profile.lines().isEmpty())
        val result = g.conversations.history(chat.id).flatMap { it.parts }.filterIsInstance<Part.ToolResult>().single()
        assertTrue(result.isError, result.content)

        learning.setPaused(false)
        assertFalse(learning.aboutYou.first { !it.paused }.paused)
    }

    @Test
    fun `a kept lesson is saved flagged with what its run read, a dismissed one is gone`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val learning = g.learning()
        fun proposal(id: String, topic: String) = dev.locus.core.agent.home.LessonProposal(
            id = id, projectId = null, topic = topic, summary = "s", content = "c", replaces = false,
            chatId = null, taintedBy = listOf("web_read"), createdAt = 1L,
        )
        g.home.lessonProposals.add(proposal("a", "site-quirks"))
        g.home.lessonProposals.add(proposal("b", "other"))
        assertEquals(2, learning.aboutYou.first { it.lessons.size == 2 }.lessons.size)

        assertTrue(learning.keepLesson("a"))
        assertFalse(learning.keepLesson("a"))
        val kept = g.home.memoryTopics().single()
        assertEquals("site-quirks", kept.name)
        assertEquals(listOf("web_read"), kept.provenance?.taintedBy)
        assertTrue(learning.dismissLesson("b"))
        assertTrue(g.home.lessonProposals.all().isEmpty())
        assertEquals(1, g.home.memoryTopics().size)
    }
}
