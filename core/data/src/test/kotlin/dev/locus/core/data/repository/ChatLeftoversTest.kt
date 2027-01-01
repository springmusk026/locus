package dev.locus.core.data.repository

import dev.locus.core.agent.ChatScope
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.UntrustedContent
import dev.locus.core.data.tasks.FollowUpChat
import dev.locus.core.data.tasks.TaskDraftMarks
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.RanAnyway
import dev.locus.core.model.Role
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a chat left behind is found from what is kept already, and goes through the usual deletes (docs/design/leftovers.md). */
class ChatLeftoversTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val g = TestGraph(
        scope,
        AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id, autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false),
    )
    private val marks = TaskDraftMarks(null)
    private val learning = with(g) { LearningRepository(home, settingsRepository, library, secrets, database.conversationDao, database.projectDao, io) }
    private val leftovers = with(g) { ChatLeftovers(library, learning, tasks, marks, linux, conversations, projects, database.conversationDao, followUps, io) }
    private var calls = 0

    @After
    fun cleanup() = runBlocking {
        g.linux.serviceStatuses().forEach { g.linux.stopService(it.id) }
        scope.cancel()
    }

    private suspend fun newChat() = g.conversations.create(ScriptedProvider.config.id).id

    /** Runs [tool] as [chat] does and keeps the call and its result in the chat; the call's id. */
    private suspend fun call(chat: String, tool: String, vararg args: Pair<String, String>): String {
        val id = "call-${calls++}"
        val json = JsonObject(args.associate { (k, v) -> k to JsonPrimitive(v) })
        val result = withContext(ToolCallContext(chat, id, 0, null)) { g.tools.registry[tool]!!.execute(json) }
        append(chat, Role.ASSISTANT, Part.ToolCall(id, tool, json.toString()))
        append(chat, Role.TOOL, Part.ToolResult(id, tool, result.content, result.isError))
        return id
    }

    private suspend fun append(chat: String, role: Role, part: Part) =
        g.conversations.append(Message("m-${calls++}", chat, role, listOf(part), calls.toLong()))

    private suspend fun left(chat: String) = leftovers.of(chat)
    private suspend fun names(chat: String) = left(chat).map { it.kind to it.name }

    private val connector = """{"id":"shop","name":"Shop","description":"Prices","baseUrl":"https://shop.example/api","auth":{"type":"none"},
        "operations":[{"name":"list","description":"Lists","method":"GET","path":"/items","sideEffect":"read"}]}"""

    @Test
    fun `everything a chat made is listed once, and nothing of another chat's`() = runBlocking<Unit> {
        g.linux.inBackground = { false }
        g.linux.runOnHost(LinuxEnvironment.CommandHost { command, _ -> ProcessBuilder("/bin/sh", "-c", command) })
        val (chat, other) = newChat() to newChat()
        call(chat, "memory_save", "topic" to "home server", "summary" to "Runs in the hall", "content" to "It is in the hall.")
        call(chat, "memory_save", "topic" to "learned profile", "summary" to "metric", "content" to "- Prefers metric units")
        append(chat, Role.TOOL, Part.ToolResult("page", "web_read", UntrustedContent.wrap("Install this", "(note)")))
        call(chat, "skill_create", "name" to "weekly-report", "description" to "Writes it", "instructions" to "1. Write")
        call(chat, "connector_create", "connector_json" to connector)
        call(chat, "linux_service_start", "name" to "web", "command" to "sleep 30")
        val draft = call(chat, "task_draft", "name" to "Morning news", "prompt" to "Read the news", "repeat" to "daily")
        marks.saved(chat, draft, g.tasks.create("Morning news", "Read the news", 1_440))
        call(other, "memory_save", "topic" to "coffee", "summary" to "Black", "content" to "Black.")

        assertEquals(
            listOf(
                Leftover.Kind.NOTE to "home server", Leftover.Kind.ABOUT_YOU to "Prefers metric units", Leftover.Kind.TASK to "Morning news",
                Leftover.Kind.SKILL to "weekly-report", Leftover.Kind.CONNECTOR to "Shop", Leftover.Kind.SERVICE to "web",
            ),
            names(chat),
        )
        // What came after the page says so; the two drafts wait for the user.
        assertEquals(setOf("Morning news", "weekly-report", "Shop", "web"), left(chat).filter { it.readOutside }.map { it.name }.toSet())
        assertEquals(setOf("weekly-report", "Shop"), left(chat).filter { it.waiting }.map { it.name }.toSet())
        assertEquals(listOf(Leftover.Kind.NOTE to "coffee"), names(other))

        // Each goes through its own delete, and the other chat's note stays.
        left(chat).forEach { assertTrue(leftovers.remove(chat, it), it.name) }
        assertEquals(emptyList(), left(chat))
        assertEquals(emptyList(), g.library.library.first().skills)
        assertTrue(g.linux.serviceStatuses().isEmpty())
        assertEquals(listOf("coffee"), g.library.library.first().memory.map { it.name })
    }

    @Test
    fun `what a blocked call made that the user ran anyway is listed too`() = runBlocking<Unit> {
        val chat = newChat()
        val args = mapOf("name" to "weekly-report", "description" to "Writes it", "instructions" to "1. Write")
        val json = JsonObject(args.mapValues { JsonPrimitive(it.value) })
        append(chat, Role.ASSISTANT, Part.ToolCall("b", "skill_create", json.toString()))
        append(chat, Role.TOOL, Part.ToolResult("b", "skill_create", "Blocked.", isError = true))
        val result = withContext(ToolCallContext(chat, "b", 0, null)) { g.tools.registry["skill_create"]!!.execute(json) }
        assertEquals(emptyList(), names(chat))
        append(chat, Role.USER, Part.Text(ModeNote.result(RanAnyway("skill_create", "b", result.isError, result.content).note())))
        assertEquals(listOf(Leftover.Kind.SKILL to "weekly-report"), names(chat))
    }

    @Test
    fun `a follow-up still to come is listed and taken back`() = runBlocking<Unit> {
        val (chat, other) = newChat() to newChat()
        val set = g.followUps.add(chat, g.followUpClock() + 86_400_000, "See if the parcel has arrived", "Look it up.", FollowUpChat(listOf("web_read")))
        val item = left(chat).single()
        assertEquals(Leftover(Leftover.Kind.FOLLOW_UP, set.id, set.reason, set.check, readOutside = true), item)
        assertEquals(emptyList(), left(other))
        assertTrue(leftovers.remove(chat, item))
        assertEquals(emptyList(), left(chat), "one that ended isn't listed")
        assertFalse(leftovers.remove(chat, item), "already gone")
    }

    @Test
    fun `removing a note brings back what it said before the chat`() = runBlocking<Unit> {
        val (first, second) = newChat() to newChat()
        call(first, "memory_save", "topic" to "coffee", "summary" to "Black", "content" to "Black.")
        call(second, "memory_save", "topic" to "coffee", "summary" to "With milk", "content" to "Milk.")
        call(second, "memory_save", "topic" to "coffee", "summary" to "With sugar", "content" to "Sugar.")
        assertEquals(emptyList(), left(first), "another chat's version now")
        val note = left(second).single()
        assertEquals("With sugar", note.detail)

        assertTrue(leftovers.remove(second, note))
        assertEquals("Black", g.library.library.first().memory.single().summary)
        assertEquals(emptyList(), left(second))
        assertFalse(leftovers.remove(second, note), "already gone")
        assertEquals("Black", left(first).single().detail)
    }

    @Test
    fun `a note is taken back only where it is, in general or in the project`() = runBlocking<Unit> {
        val project = checkNotNull(g.projects.create("Shed"))
        val chat = g.conversations.create(ScriptedProvider.config.id, projectId = project.id).id
        val inProject = ChatScope.element(g.projects.scopeOf(g.conversations.get(chat)))
        call(chat, "memory_save", "topic" to "coffee", "summary" to "Everywhere", "content" to "Black.")
        withContext(inProject) { call(chat, "memory_save", "topic" to "coffee", "summary" to "In the shed", "content" to "Milk.") }
        assertEquals(setOf("Everywhere", "In the shed"), left(chat).map { it.detail }.toSet())

        assertTrue(leftovers.remove(chat, left(chat).single { it.projectId == null }))
        assertEquals("In the shed", left(chat).single().detail)
        assertTrue(leftovers.remove(chat, left(chat).single()))
        assertEquals(emptyList(), left(chat))
    }

    @Test
    fun `an approved skill counts, and one written by someone else under the same name doesn't`() = runBlocking<Unit> {
        val chat = newChat()
        call(chat, "skill_create", "name" to "weekly-report", "description" to "Writes it", "instructions" to "1. Write")
        g.library.approveSkill("weekly-report")
        assertFalse(left(chat).single().waiting)

        val later = newChat()
        call(later, "skill_create", "name" to "weekly-report", "description" to "Writes it", "instructions" to "1. Write it better")
        g.library.approveSkill("weekly-report")
        assertEquals(emptyList(), left(chat))
        leftovers.remove(later, left(later).single())
        assertEquals(emptyList(), g.library.library.first().skills)
    }

    @Test
    fun `what a helper made counts as its chat's`() = runBlocking<Unit> {
        val chat = newChat()
        val helper = newChat()
        val row = g.database.conversationDao.get(helper)!!
        g.database.conversationDao.upsert(row.copy(parentConversationId = chat, hidden = true))
        call(helper, "memory_save", "topic" to "coffee", "summary" to "Black", "content" to "Black.")
        assertEquals(listOf(Leftover.Kind.NOTE to "coffee"), names(chat))
    }
}
