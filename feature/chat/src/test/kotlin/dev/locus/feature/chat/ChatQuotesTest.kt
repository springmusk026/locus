package dev.locus.feature.chat

import dev.locus.core.agent.QuotedReplies
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.data.repository.QuoteDrafts
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ModelRef
import dev.locus.core.model.QuoteOrigin
import dev.locus.core.model.Role
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A Locus chat's quotes (docs/design/quote-reply.md): waiting in the composer, sent with a message, moved, rewound. */
class ChatQuotesTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        try {
            body()
        } finally {
            host.clear()
        }
    }

    private val other = ScriptedProvider.config.copy(id = "other", name = "Other", model = "other-model")
    private val quiet = AppSettings(
        providers = listOf(ScriptedProvider.config, other), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private class Fixture(val graph: TestGraph, val quotes: QuoteDrafts, val drafts: ChatDrafts, val vm: (String) -> ChatViewModel)

    private fun TestScope.fixture(quotes: QuoteDrafts = QuoteDrafts(null), settings: AppSettings = quiet): Fixture {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val drafts = ChatDrafts(null)
        return Fixture(g, quotes, drafts) { id ->
            host.add(
                ChatViewModel(
                    id, g.conversations, g.settingsRepository, g.directory, g.runner, g.browser, g.workspaceRepository, g.library, g.workspace,
                    g.onDevice, g.sentRequests, g.sideQuestions, g.changes, g.compute, g.receipts, drafts = drafts, quoteDrafts = quotes,
                ),
            ).also { vm -> backgroundScope.launch { vm.uiState.collect {} } }
        }
    }

    private suspend fun ChatViewModel.state(until: (ChatUiState) -> Boolean) = uiState.first { !it.loading && until(it) }

    private suspend fun ChatViewModel.replies(n: Int) = state { !it.run.running && it.items.count { i -> i is ChatItem.Assistant } == n }

    @Test
    fun `a message goes with its quotes, comments numbered in its words, and the composer lets them go`() = runTest {
        val f = fixture()
        val chat = f.graph.conversations.create(quiet.defaultProviderId).id
        val vm = f.vm(chat)
        runCurrent()
        assertEquals(QuoteAdd.ADDED, vm.quoteActions().add("first passage"))
        assertEquals(QuoteAdd.ADDED, vm.quoteActions().addWhole("second **reply**"))
        runCurrent()
        val waiting = f.quotes.get(chat)
        assertEquals(listOf("first passage", "second **reply**"), waiting.map { it.text })
        // A clean chat: what it had read when quoted is nothing.
        assertEquals(listOf(QuoteOrigin.NONE, QuoteOrigin.NONE), waiting.map { it.origin })
        vm.quoteActions().setComment(waiting[1].id, "  why bold?  ")

        f.graph.script(ScriptedProvider.text("Because."))
        vm.send("fix both")
        val s = vm.replies(1)
        val user = s.items.filterIsInstance<ChatItem.User>().single()
        assertEquals("[2] why bold?\n\nfix both", user.text)
        assertEquals(listOf("first passage", "second **reply**"), user.quotes.map { it.text })
        assertTrue(f.quotes.get(chat).isEmpty())
        assertTrue(vm.quotes.first { it.isEmpty() }.isEmpty())
    }

    @Test
    fun `Send right after Quote takes the quote, and nothing comes back after`() = runTest {
        val f = fixture()
        val chat = f.graph.conversations.create(quiet.defaultProviderId).id
        val vm = f.vm(chat)
        runCurrent()
        f.graph.script(ScriptedProvider.text("Ok."))
        vm.quoteActions().add("just quoted")
        // No time for the origin lookup: the send goes now.
        vm.send("")
        runCurrent()
        val user = vm.replies(1).items.filterIsInstance<ChatItem.User>().single()
        assertEquals(listOf("just quoted"), user.quotes.map { it.text })
        runCurrent()
        assertTrue(f.quotes.get(chat).isEmpty())
    }

    @Test
    fun `at ten the composer is full`() = runTest {
        val f = fixture()
        val chat = f.graph.conversations.create(quiet.defaultProviderId).id
        val vm = f.vm(chat)
        repeat(QuotedReplies.MAX_QUOTES) { assertEquals(QuoteAdd.ADDED, vm.quoteActions().add("passage $it")) }
        assertEquals(QuoteAdd.FULL, vm.quoteActions().add("one more"))
        assertEquals(QuoteAdd.SHORTENED, fixture().let { g -> g.vm(g.graph.conversations.create(quiet.defaultProviderId).id) }.quoteActions().add("x".repeat(5000)))
        assertEquals(QuotedReplies.MAX_QUOTES, f.quotes.get(chat).size)
    }

    @Test
    fun `a comparison held for its estimate and dismissed leaves the quotes waiting`() = runTest {
        val f = fixture()
        val chat = f.graph.conversations.create(quiet.defaultProviderId).id
        val vm = f.vm(chat)
        vm.state { it.provider != null }
        vm.setCompare(ModelRef(other.id, other.model))
        vm.quoteActions().add("held passage")
        runCurrent()
        vm.send("compare this")
        assertNotNull(vm.compareConfirm.first { it != null })
        vm.dismissCompareConfirm()
        runCurrent()
        assertEquals(listOf("held passage"), f.quotes.get(chat).map { it.text })
        assertTrue(f.graph.conversations.history(chat).none { it.role == Role.USER })
    }

    @Test
    fun `an answer to the agent's question leaves the quotes waiting`() = runTest {
        val f = fixture()
        val chat = f.graph.conversations.create(quiet.defaultProviderId).id
        val vm = f.vm(chat)
        f.graph.script(ScriptedProvider.toolCall("q1", "ask_user", """{"question":"Which one?"}"""), ScriptedProvider.text("Got it."))
        vm.send("help")
        vm.state { it.pendingQuestion != null }
        vm.quoteActions().add("for later")
        runCurrent()
        vm.send("the second")
        vm.replies(1)
        assertEquals(listOf("for later"), f.quotes.get(chat).map { it.text })
    }

    @Test
    fun `spoken in voice mode, a message leaves the quotes waiting`() = runTest {
        val f = fixture()
        val chat = f.graph.conversations.create(quiet.defaultProviderId).id
        val vm = f.vm(chat)
        f.graph.script(ScriptedProvider.text("Heard."))
        vm.quoteActions().add("not spoken")
        runCurrent()
        vm.sendSpoken("what's the weather")
        val user = vm.replies(1).items.filterIsInstance<ChatItem.User>().single()
        assertEquals("what's the weather", user.text)
        assertTrue(user.quotes.isEmpty())
        assertEquals(listOf("not spoken"), f.quotes.get(chat).map { it.text })
    }

    /** #865: held for a question first, a spoken message still goes without the quotes the voice screen doesn't show. */
    @Test
    fun `a spoken message held for a comparison's estimate leaves the quotes waiting once confirmed`() = runTest {
        val f = fixture()
        val chat = f.graph.conversations.create(quiet.defaultProviderId).id
        val vm = f.vm(chat)
        vm.state { it.provider != null }
        f.graph.script(ScriptedProvider.text("One."), ScriptedProvider.text("Two."))
        vm.setCompare(ModelRef(other.id, other.model))
        vm.quoteActions().add("not spoken")
        runCurrent()
        vm.sendSpoken("compare this")
        assertNotNull(vm.compareConfirm.first { it != null })
        vm.confirmCompare()
        assertSentAlone(f, chat, vm, "compare this")
    }

    @Test
    fun `a spoken message held by the model warning leaves the quotes waiting once sent anyway`() = runTest {
        val f = fixture(settings = quiet.copy(providers = listOf(ScriptedProvider.config.copy(contextWindow = 1_000), other)))
        val chat = f.graph.conversations.create(quiet.defaultProviderId).id
        val vm = f.vm(chat)
        vm.state { it.provider != null && it.picker.needs != null }
        f.graph.script(ScriptedProvider.text("Ok."))
        vm.quoteActions().add("not spoken")
        runCurrent()
        val long = "too long for it ".repeat(1_000).trim()
        vm.sendSpoken(long)
        assertNotNull(vm.sendWarning.first { it != null })
        vm.sendAnyway()
        assertSentAlone(f, chat, vm, long)
    }

    /** The message in [chat] is [text], without quotes, and the one quoted still waits. */
    private suspend fun assertSentAlone(f: Fixture, chat: String, vm: ChatViewModel, text: String) {
        val user = vm.state { it.items.any { i -> i is ChatItem.User } }.items.filterIsInstance<ChatItem.User>().single()
        assertEquals(text, user.text)
        assertTrue(user.quotes.isEmpty())
        assertEquals(listOf("not spoken"), f.quotes.get(chat).map { it.text })
    }

    @Test
    fun `quotes outlive the screen and the process, and a normal chat left at once keeps them`() = runTest {
        val dir = Files.createTempDirectory("quotes").toFile()
        val f = fixture(QuoteDrafts(dir))
        val chat = f.graph.conversations.create(quiet.defaultProviderId).id
        f.vm(chat).quoteActions().add("keep me")
        // Left before the chat was looked up: a normal chat's quotes stay.
        host.clear()
        runCurrent()
        assertEquals(listOf("keep me"), f.quotes.get(chat).map { it.text })
        f.vm(chat)
        runCurrent()
        assertEquals(listOf("keep me"), QuoteDrafts(dir).get(chat).map { it.text })
        dir.deleteRecursively()
    }

    @Test
    fun `a temporary chat's quotes stay in memory and go when it's left`() = runTest {
        val dir = Files.createTempDirectory("quotes").toFile()
        val f = fixture(QuoteDrafts(dir))
        val chat = f.graph.conversations.create(quiet.defaultProviderId, temporary = true).id
        val vm = f.vm(chat)
        runCurrent()
        vm.quoteActions().add("temporary")
        runCurrent()
        assertEquals(1, f.quotes.get(chat).size)
        assertTrue(QuoteDrafts(dir).get(chat).isEmpty())
        host.clear()
        assertTrue(f.quotes.get(chat).isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `a draft of quotes alone moves, and Undo takes exactly those back with the comment written there`() = runTest {
        val f = fixture()
        val here = f.graph.conversations.create(quiet.defaultProviderId).id
        val there = f.graph.conversations.create(quiet.defaultProviderId).id
        val source = f.vm(here)
        val target = f.vm(there)
        runCurrent()
        target.quoteActions().add("theirs")
        source.quoteActions().add("moving")
        runCurrent()
        source.moveDraft("", there)
        assertEquals(DraftEvent.MovedAway(there, ""), source.draftEvent.first { it != null })
        source.draftEventDone(source.draftEvent.value!!)
        assertTrue(f.quotes.get(here).isEmpty())
        // After the target's own.
        assertEquals(listOf("theirs", "moving"), f.quotes.get(there).map { it.text })
        val moved = f.quotes.get(there).last()
        target.quoteActions().setComment(moved.id, "edited there")

        val offer = target.draftUndo.first { it != null }!!
        target.draftUndoShown(offer)
        target.undoDraftMove("")
        runCurrent()
        assertEquals(listOf("theirs"), f.quotes.get(there).map { it.text })
        assertEquals(listOf("moving" to "edited there"), f.quotes.get(here).map { it.text to it.comment })
    }

    @Test
    fun `Rewind to a message puts its quotes back above the box`() = runTest {
        val f = fixture()
        val chat = f.graph.conversations.create(quiet.defaultProviderId).id
        val vm = f.vm(chat)
        f.graph.script(ScriptedProvider.text("One."), ScriptedProvider.text("Two."))
        vm.send("first")
        vm.replies(1)
        vm.quoteActions().add("quoted then")
        runCurrent()
        vm.send("[1] about it")
        val s = vm.replies(2)
        val second = s.items.filterIsInstance<ChatItem.User>()[1]
        assertTrue(f.quotes.get(chat).isEmpty())
        vm.prepareRewind(second.key)
        vm.rewindPreview.first { it != null }
        var draft: String? = null
        vm.confirmRewind { draft = it }
        vm.state { it.items.count { i -> i is ChatItem.User } == 1 }
        runCurrent()
        assertEquals("[1] about it", draft)
        assertEquals(listOf("quoted then"), f.quotes.get(chat).map { it.text })
    }

    /** #865: "[1]" in the message's words must still mean its own first quote. */
    @Test
    fun `Rewind puts the message's quotes before the ones waiting, and says when those no longer fit`() = runTest {
        val f = fixture()
        val chat = f.graph.conversations.create(quiet.defaultProviderId).id
        val vm = f.vm(chat)
        f.graph.script(ScriptedProvider.text("Zero."))
        vm.send("first")
        vm.replies(1)
        suspend fun sendAndRewind(waiting: List<String>): Int {
            f.graph.script(ScriptedProvider.text("One."))
            listOf("P1", "P2").forEach { vm.quoteActions().add(it) }
            runCurrent()
            vm.send("[1] too long [2] typo")
            val user = vm.replies(2).items.filterIsInstance<ChatItem.User>().last()
            waiting.forEach { vm.quoteActions().add(it) }
            runCurrent()
            vm.prepareRewind(user.key)
            vm.rewindPreview.first { it != null }
            var told = 0
            vm.confirmRewind({ told++ }) {}
            vm.state { it.items.count { i -> i is ChatItem.User } == 1 }
            runCurrent()
            return told
        }
        assertEquals(0, sendAndRewind(listOf("P3")))
        assertEquals(listOf("P1", "P2", "P3"), f.quotes.get(chat).map { it.text })
        f.quotes.get(chat).forEach { vm.quoteActions().remove(it.id) }
        val nine = (3..11).map { "P$it" }
        assertEquals(1, sendAndRewind(nine))
        assertEquals((listOf("P1", "P2") + nine).take(QuotedReplies.MAX_QUOTES), f.quotes.get(chat).map { it.text })
    }

    @Test
    fun `an edit keeps the message's quotes and numbers the composer's after them`() = runTest {
        val f = fixture()
        val chat = f.graph.conversations.create(quiet.defaultProviderId).id
        val vm = f.vm(chat)
        f.graph.script(ScriptedProvider.text("One."), ScriptedProvider.text("Two."))
        vm.quoteActions().add("sent with it")
        runCurrent()
        vm.send("look")
        val sent = vm.replies(1).items.filterIsInstance<ChatItem.User>().single()
        vm.quoteActions().add("added in the edit")
        runCurrent()
        vm.quoteActions().setComment(f.quotes.get(chat).single().id, "and this")
        assertTrue(vm.edit(sent.key, "look again"))
        val edited = vm.state { s -> !s.run.running && s.items.filterIsInstance<ChatItem.User>().singleOrNull()?.text?.startsWith("[2]") == true }
            .items.filterIsInstance<ChatItem.User>().single()
        assertEquals("[2] and this\n\nlook again", edited.text)
        assertEquals(listOf("sent with it", "added in the edit"), edited.quotes.map { it.text })
        assertTrue(f.quotes.get(chat).isEmpty())
    }

    @Test
    fun `Fork from a message puts its quotes in the new chat's composer`() = runTest {
        val f = fixture()
        val chat = f.graph.conversations.create(quiet.defaultProviderId).id
        val vm = f.vm(chat)
        f.graph.script(ScriptedProvider.text("One."))
        vm.quoteActions().add("forked quote")
        runCurrent()
        vm.send("words")
        val user = vm.replies(1).items.filterIsInstance<ChatItem.User>().single()
        var made: Pair<String, String?>? = null
        vm.fork(user.key, userMessage = true) { id, draft -> made = id to draft }.join()
        val (id, draft) = assertNotNull(made)
        assertEquals("words", draft)
        assertEquals(listOf("forked quote"), f.quotes.get(id).map { it.text })
        assertNull(f.quotes.get(chat).firstOrNull())
    }

    @Test
    fun `Fork in a temporary chat keeps its quotes off the disk`() = runTest {
        val dir = java.nio.file.Files.createTempDirectory("quotes").toFile()
        val f = fixture(QuoteDrafts(dir))
        val chat = f.graph.conversations.create(quiet.defaultProviderId, temporary = true).id
        val vm = f.vm(chat)
        f.graph.script(ScriptedProvider.text("One."))
        vm.quoteActions().add("private quote")
        runCurrent()
        vm.send("words")
        val user = vm.replies(1).items.filterIsInstance<ChatItem.User>().single()
        var made: String? = null
        vm.fork(user.key, userMessage = true) { id, _ -> made = id }.join()
        assertEquals(listOf("private quote"), f.quotes.get(assertNotNull(made)).map { it.text })
        assertTrue(dir.listFiles().orEmpty().isEmpty())
        dir.deleteRecursively()
    }
}
