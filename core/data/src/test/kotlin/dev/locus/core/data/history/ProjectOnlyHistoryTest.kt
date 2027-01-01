package dev.locus.core.data.history

import dev.locus.core.agent.ChatScope
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ChatScopeSpec
import dev.locus.core.model.MemoryScope
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A chat of a project whose memory is "Project only" sees only that project's earlier chats (docs/design/projects.md,
 * "Memory scope"): chat_history_search finds no other, and chat_history_read answers another's id as it answers one
 * that doesn't exist, unless the user named that chat in the same chat ("Continue in a project…").
 */
class ProjectOnlyHistoryTest {
    private var clock = 1_000L

    /** The [project]-only chat [chat] the tools are called from, among chats inside and outside its project. */
    private class Fixture(val g: TestGraph, val scope: ChatScopeSpec, val chat: String, val inside: String, val other: String, val outside: String) {
        private val tools = chatHistoryTools(g.conversations)
        val search = tools[0]
        val read = tools[1]

        suspend fun search(query: String? = null, limit: Int = 8, from: ChatScopeSpec? = scope) =
            call(search, from) { query?.let { put("query", it) }; put("limit", limit) }

        suspend fun read(id: String, from: ChatScopeSpec? = scope, by: String = chat, depth: Int = 0) =
            call(read, from, by, depth) { put("id", id) }

        private suspend fun call(tool: Tool, from: ChatScopeSpec?, by: String = chat, depth: Int = 0, args: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
            withContext(ToolCallContext(by, "k", depth, reviewer = null) + ChatScope.element(from)) { tool.execute(buildJsonObject(args)).content }

        suspend fun refusal(id: String, by: String = chat, depth: Int = 0) =
            assertFailsWith<ToolException> { read(id, by = by, depth = depth) }.message.orEmpty().replace(id, "ID")
    }

    private suspend fun TestScope.fixture(memory: MemoryScope = MemoryScope.PROJECT_ONLY): Fixture {
        val g = TestGraph(backgroundScope)
        val project = assertNotNull(g.projects.create("Garden", memoryScope = memory))
        val second = assertNotNull(g.projects.create("Boat"))
        val inside = g.talk("kayak rack by the shed", project.id)
        // Outside, newer, and more of them than a search returns.
        val other = g.talk("kayak for the boat project", second.id)
        val outside = (1..6).map { g.talk("kayak trip $it") }.last()
        val chat = g.conversations.create(null, project.id).id
        return Fixture(g, assertNotNull(g.projects.scopeOf(g.conversations.get(chat))), chat, inside, other, outside)
    }

    private suspend fun TestGraph.talk(text: String, project: String? = null): String {
        val id = conversations.create(null, project).id
        conversations.append(Message("m-$id", id, Role.USER, listOf(Part.Text(text)), clock++))
        conversations.rename(id, "About the $text")
        return id
    }

    private fun Fixture.ids(listing: String) = g.database.conversationRows.map { it.id }.filter { "id $it " in listing }.toSet()

    @Test
    fun `a search finds only the project's chats, and still fills its limit`() = runTest {
        val f = fixture()
        // By words, by a title alone, and as the list of the latest chats.
        assertEquals(setOf(f.inside), f.ids(f.search("kayak", limit = 3)))
        assertEquals(setOf(f.inside), f.ids(f.search("about", limit = 3)))
        assertEquals(setOf(f.inside), f.ids(f.search(limit = 3)))
        // What only other chats say is not found, in the words for nothing found.
        assertEquals(f.search("zeppelin").replace("zeppelin", "Q"), f.search("trip").replace("trip", "Q"))
    }

    @Test
    fun `another chat's id reads like one that doesn't exist`() = runTest {
        val f = fixture()
        assertTrue("by the shed" in f.read(f.inside))
        val missing = f.refusal("no-such-chat")
        assertEquals(missing, f.refusal(f.outside))
        assertEquals(missing, f.refusal(f.other))
    }

    @Test
    fun `a chat the user named in this chat can be read, and only there`() = runTest {
        val f = fixture()
        f.g.conversations.appendUserMessage(f.chat, "Continue from our earlier chat “About” (id ${f.outside}): read it with chat_history_read first.")
        assertTrue("kayak trip" in f.read(f.outside))
        f.refusal(f.other)
        // The project's other chats, and helpers of this one, don't get it.
        f.refusal(f.outside, by = f.inside)
        f.refusal(f.outside, depth = 1)
    }

    @Test
    fun `an id at the end of a long message counts, and one in a file's name doesn't`() = runTest {
        val f = fixture()
        f.g.conversations.appendUserMessage(f.chat, "a pasted log ".repeat(600) + "\nread chat ${f.outside}")
        assertTrue("kayak trip" in f.read(f.outside))
        val file = Part.Attachment("${f.other}.md", "text/markdown", "/data/x.md", "attachments/${f.other}.md", 1)
        f.g.conversations.append(Message("file", f.chat, Role.USER, listOf(Part.Text("look at this"), file), clock++))
        f.refusal(f.other)
    }

    @Test
    fun `a chat can read itself after its project was deleted`() = runTest {
        val f = fixture()
        f.g.conversations.appendUserMessage(f.chat, "plant the kayak rack")
        f.g.projects.delete(f.scope.projectId)
        assertTrue("plant the kayak rack" in f.read(f.chat))
    }

    @Test
    fun `continuing a chat in a project-only project reads it, through the runner`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id, autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false))
        val project = assertNotNull(g.projects.create("Garden", memoryScope = MemoryScope.PROJECT_ONLY))
        val named = g.talk("kayak trip")
        val other = g.talk("kayak rack")
        val chat = g.conversations.create(null, project.id).id
        g.script(
            ScriptedProvider.toolCall("k1", "chat_history_read", """{"id":"$named"}"""),
            ScriptedProvider.toolCall("k2", "chat_history_read", """{"id":"$other"}"""),
            ScriptedProvider.toolCall("k3", "chat_history_search", """{"query":"kayak"}"""),
            ScriptedProvider.text("done"),
        )
        g.runner.send(chat, "Continue from our earlier chat “About the kayak trip” (id $named): read it with chat_history_read first.")
        g.conversations.observeMessages(chat).first { m -> m.lastOrNull()?.text == "done" }
        val results = g.conversations.history(chat).flatMap { it.toolResults }.associateBy { it.callId }
        assertTrue("User: kayak trip" in results.getValue("k1").content, results.getValue("k1").content)
        assertTrue(results.getValue("k2").isError && "No chat with id" in results.getValue("k2").content)
        // Only this chat itself, whose first message has the word.
        val found = results.getValue("k3").content.lines().filter { it.startsWith("- id ") }
        assertTrue(found.single().startsWith("- id $chat "), found.toString())
    }

    @Test
    fun `an id from a tool's result, a reply or Locus's own note names nothing`() = runTest {
        val f = fixture()
        val repo = f.g.conversations
        repo.append(Message("u", f.chat, Role.USER, listOf(Part.Text("go on"), Part.Text(ModeNote.result("see ${f.outside}"))), clock++))
        repo.append(Message("a", f.chat, Role.ASSISTANT, listOf(Part.Text("Reading ${f.outside}"), Part.ToolCall("k1", "read_file", "{}")), clock++))
        repo.append(Message("t", f.chat, Role.TOOL, listOf(Part.ToolResult("k1", "read_file", "chat ${f.outside}")), clock++))
        f.refusal(f.outside)
    }

    @Test
    fun `with project and general memory, and outside projects, every chat is there as before`() = runTest {
        val f = fixture(MemoryScope.PROJECT_AND_GLOBAL)
        assertEquals(MemoryScope.PROJECT_AND_GLOBAL, f.scope.memory)
        assertTrue(f.outside in f.search("kayak"))
        assertTrue("kayak trip" in f.read(f.outside))
        val only = fixture()
        assertTrue(only.inside in only.search("kayak", limit = 20, from = null))
        assertTrue("by the shed" in only.read(only.inside, from = null))
        assertFalse(only.outside in only.search("kayak", limit = 20))
    }
}
