package dev.locus.core.data.repository

import dev.locus.core.agent.LeftOut
import dev.locus.core.data.agent.ChatSlot
import dev.locus.core.data.agent.RunState
import dev.locus.core.data.agent.TitleAndSuggestions
import dev.locus.core.data.history.chatHistoryTools
import dev.locus.core.model.AppSettings
import dev.locus.core.model.LeftOutMessages
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.TokenUsage
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import io.ktor.content.TextContent
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What the settings keep about one chat: muted (docs/design/needs-you.md) and what is left out of its context (docs/design/leave-out.md). */
class ChatMarksTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private suspend fun TestGraph.chat(vararg usage: TokenUsage?): String {
        val chat = conversations.create(ScriptedProvider.config.id).id
        listOf("plan a trip", "where to?", "WRONG town", "Lakeside then").forEachIndexed { i, text ->
            conversations.append(Message("$chat-$i", chat, if (i % 2 == 0) Role.USER else Role.ASSISTANT, listOf(Part.Text(text)), i + 1L, usage = usage.getOrNull(i)))
        }
        return chat
    }

    @Test
    fun `muting holds until unmuted, and both marks go with the chat`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val (gone, kept) = g.chat() to g.chat()
        listOf(gone, kept).forEach {
            g.settingsRepository.setChatMuted(it, true)
            g.settingsRepository.setLeftOut(it, "$it-2", out = true, lastAt = 4)
        }
        g.settingsRepository.forgetChats(listOf(gone))
        assertEquals(setOf(kept), g.settingsRepository.current().mutedChats)
        assertEquals(setOf(kept), g.settingsRepository.current().leftOut.keys)
        g.settingsRepository.setChatMuted(kept, false)
        assertEquals(emptySet(), g.settingsRepository.current().mutedChats)
    }

    @Test
    fun `a branch into a new chat leaves out the same message and isn't muted`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.chat()
        g.settingsRepository.setChatMuted(chat, true)
        g.settingsRepository.setLeftOut(chat, "$chat-2", out = true, lastAt = 4)
        val copy = assertNotNull(g.conversations.fork(chat, "$chat-3", inclusive = true)).id
        val now = g.settingsRepository.current()
        val out = assertNotNull(now.leftOut[copy])
        assertEquals("WRONG town", g.conversations.history(copy).single { it.id in out.ids }.text)
        assertEquals(setOf(chat), now.mutedChats)
    }

    @Test
    fun `the next message is sent without it, and a chat that had been full isn't summarised first`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.script(ScriptedProvider.text("Day 1."))
        val chat = g.chat(null, null, null, TokenUsage(input = 95_000, output = 100))
        g.settingsRepository.setLeftOut(chat, "$chat-2", out = true, lastAt = 4)
        val runner = g.runner
        runCurrent()
        runner.send(chat, "and day 1?")
        runner.states.first { it[chat]?.running == false && g.requests.any { r -> r.url.host == "llm.test" } }
        val sent = g.requests.filter { it.url.host == "llm.test" }.map { (it.body as TextContent).text }
        assertTrue("WRONG" !in sent.single() && LeftOut.MESSAGE in sent.single() && "Lakeside then" in sent.single(), sent.toString())
        assertTrue(g.conversations.history(chat).any { it.text == "WRONG town" })
    }

    @Test
    fun `reading the chat back shows it as left out`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.chat()
        val (search, read) = chatHistoryTools(g.conversations, { mapOf(chat to LeftOutMessages().with("$chat-2", true, 4)) })
        val text = read.execute(buildJsonObject { put("id", chat) }).content
        assertFalse("WRONG" in text, text)
        assertTrue(LeftOut.MESSAGE in text && "#3 You: Lakeside then" in text, text)
        // A search doesn't find it either, and still finds what the chat says elsewhere.
        g.conversations.append(Message("$chat-4", chat, Role.USER, listOf(Part.Text("the trip to that town")), 5))
        suspend fun found(words: String) = search.execute(buildJsonObject { put("query", words) }).content
        assertEquals("No chats mention “WRONG”.", found("WRONG"))
        assertTrue("the trip to that town" in found("town") && "WRONG" !in found("town"))
    }

    @Test
    fun `titles, suggestions and workflow drafts are made without it`() = runTest {
        val g = TestGraph(backgroundScope, settings.copy(autoTitle = true, suggestFollowUps = true))
        val chat = g.chat()
        g.settingsRepository.setLeftOut(chat, "$chat-2", out = true, lastAt = 4)
        // Small talk first, so the chat gets its title after this turn.
        val small = g.conversations.create(ScriptedProvider.config.id).id
        listOf("hello", "Hi!", "WRONG town").forEachIndexed { i, text ->
            g.conversations.append(Message("$small-$i", small, if (i % 2 == 0) Role.USER else Role.ASSISTANT, listOf(Part.Text(text)), i + 1L))
        }
        g.settingsRepository.setLeftOut(small, "$small-2", out = true, lastAt = 3)
        g.script(*Array(4) { ScriptedProvider.text("Lake trip") })
        val slot = object : ChatSlot {
            override fun <T> hold(conversationId: String, block: suspend () -> T): Deferred<T?>? = null
            override fun update(conversationId: String, transform: (RunState) -> RunState) = Unit
        }
        val jobs = TitleAndSuggestions(g.settingsRepository, g.conversations, g.helper, slot, isRunning = { false })
        jobs.run(chat, ScriptedProvider.config)
        jobs.run(small, ScriptedProvider.config)
        val sent = g.requests.filter { it.url.host == "llm.test" }.map { (it.body as TextContent).text }
        assertTrue(sent.size >= 2 && sent.none { "WRONG" in it || LeftOut.MESSAGE in it }, sent.toString())
        assertTrue(sent.any { "Lakeside then" in it })
    }
}
