package dev.locus.core.data.acp

import dev.locus.core.data.acp.FakeAcpAgent.Companion.idValue
import dev.locus.core.data.acp.FakeAcpAgent.Companion.params
import dev.locus.core.data.agent.UndoNote
import dev.locus.core.data.agent.UndoNotes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/**
 * A message typed before the agent was ready that never reached it (the start failed, or Stop while starting)
 * is kept as not sent, with Send again and Discard, as the normal chat keeps its unsent messages.
 */
class ExternalUnsentTest {
    private val spec = AgentCatalog.legacy.first { it.id == "gemini" }

    /** The transcript as last saved: what a new session after process death starts from. */
    private var saved: ExternalTranscript? = null

    /** What the user undid, not told yet. */
    private val notes = UndoNotes()

    private fun TestScope.session(
        agents: MutableList<FakeAcpAgent>,
        initial: ExternalTranscript = ExternalTranscript(),
        onSave: suspend () -> Unit = {},
        configure: (Int, FakeAcpAgent) -> Unit = { _, _ -> },
    ): ExternalAgentSession = ExternalAgentSession(
        chatId = "c1",
        spec = spec,
        where = ExternalWhere.Phone("projects/app"),
        initial = initial,
        sessionId = null,
        launcher = ExternalLauncher { _, _, scope: CoroutineScope -> FakeAcpAgent(scope).also { configure(agents.size, it); agents += it } },
        store = object : ExternalChatStore {
            override suspend fun saveTranscript(chatId: String, transcript: ExternalTranscript) {
                saved = transcript
                onSave()
            }
            override suspend fun saveSession(chatId: String, sessionId: String?) = Unit
        },
        files = null,
        parent = backgroundScope,
        persistDelayMs = 10,
        signedIn = { true },
        undoNotes = notes,
    )

    private fun FakeAcpAgent.hangOnNewSession() {
        on["session/new"] = { _ ->
            CompletableDeferred<Unit>().await()
            null
        }
    }

    private fun FakeAcpAgent.promptText(): String =
        ((sent("session/prompt").single().params()["prompt"] as JsonArray)[0] as JsonObject)["text"].let { (it as JsonPrimitive).content }

    @Test
    fun `a message whose agent failed to start is kept as not sent, and Send again sends it`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        // The first start never opens a session; the second works.
        val s = session(agents) { n: Int, a: FakeAcpAgent -> if (n == 0) a.hangOnNewSession() }
        s.send("Fix the build")
        val failed = s.state.first { (it.phase as? ExternalPhase.Offline)?.problem != null }
        val unsent = assertNotNull(failed.unsent, "the message is kept")
        assertEquals("Fix the build", unsent.text)
        assertEquals(listOf(failed.transcript.items.filterIsInstance<ExternalItem.User>().single().key), unsent.keys)
        s.resend()
        s.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.any { i -> i is ExternalItem.Agent } }
        assertEquals("Fix the build", agents.last().promptText())
        assertNull(s.state.value.unsent)
        // Still one bubble: sending again doesn't add the message twice.
        assertEquals(1, s.state.value.transcript.items.count { it is ExternalItem.User })
    }

    @Test
    fun `Stop while the agent starts keeps the message as not sent`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val hold = CompletableDeferred<Unit>()
        val s = session(agents) { _: Int, a: FakeAcpAgent -> a.on["initialize"] = { hold.await(); null } }
        s.send("Hello")
        s.state.first { it.connecting }
        s.stop()
        val stopped = s.state.first { it.phase is ExternalPhase.Offline && it.unsent != null }
        assertNull(stopped.queued)
        assertEquals("Hello", stopped.unsent?.text)
    }

    @Test
    fun `Discard drops the message that wasn't sent, bubble and all, and gives its text back`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents) { _: Int, a: FakeAcpAgent -> a.hangOnNewSession() }
        s.send("Never mind")
        s.state.first { it.unsent != null }
        assertEquals("Never mind", s.discardUnsent())
        assertNull(s.state.value.unsent)
        assertTrue(s.state.value.transcript.items.none { it is ExternalItem.User })
    }

    @Test
    fun `a new message after one that wasn't sent sends both, in order`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents) { n: Int, a: FakeAcpAgent -> if (n == 0) a.hangOnNewSession() }
        s.send("First")
        s.state.first { it.unsent != null }
        s.send("Second")
        s.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.any { i -> i is ExternalItem.Agent } }
        assertEquals("First\n\nSecond", agents.last().promptText())
        assertNull(s.state.value.unsent)
    }

    @Test
    fun `a second failure keeps both messages marked not sent, and the note before them goes once`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        // Neither of the first two starts opens a session; the third works.
        val s = session(agents) { n: Int, a: FakeAcpAgent -> if (n < 2) a.hangOnNewSession() }
        notes.add("c1", UndoNote(listOf("a.md")))
        s.send("First")
        s.state.first { it.unsent != null }
        s.send("Second")
        val twice = s.state.first { it.unsent?.keys?.size == 2 }
        val bubbles = twice.transcript.items.filterIsInstance<ExternalItem.User>()
        assertEquals(bubbles.map { it.key }, twice.unsent?.keys, "both bubbles stay marked not sent")
        assertEquals("First\n\nSecond", twice.unsent?.text, "the user's words, without Locus's note")
        s.resend()
        s.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.any { i -> i is ExternalItem.Agent } }
        assertEquals("$UNDID\n\nFirst\n\nSecond", agents.last().promptText())
        assertNull(notes.take("c1"))
    }

    @Test
    fun `a message not sent stays not sent after Locus is closed`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val s = session(agents) { _: Int, a: FakeAcpAgent -> a.hangOnNewSession() }
        s.send("Kept for later")
        val kept = s.state.first { it.unsent != null }
        // Past the save's short delay: the transcript on disk has the bubble marked.
        testScheduler.advanceTimeBy(1_000)
        assertTrue(assertNotNull(saved).items.any { i -> i is ExternalItem.User && i.notSent })
        // Locus is closed: a new session starts from the saved transcript.
        val again = session(mutableListOf(), initial = assertNotNull(saved))
        assertEquals(kept.unsent?.keys, again.state.value.unsent?.keys)
        assertEquals("Kept for later", again.state.value.unsent?.text)
    }

    @Test
    fun `the note of what was undone goes with the next message, and again when the agent refused it`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        var refuse = true
        val s = session(agents) { _: Int, a: FakeAcpAgent ->
            val answer = a.on.getValue("session/prompt")
            a.on["session/prompt"] = { p ->
                if (refuse) null.also { error(received.last { "prompt" in it.toString() }.idValue, -32000, "overloaded") } else answer(p)
            }
        }
        notes.add("c1", UndoNote(listOf("a.md")))
        s.send("First")
        s.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.size > 1 }
        refuse = false
        s.send("Second")
        s.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.any { i -> i is ExternalItem.Agent } }
        s.send("Third")
        s.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.count { i -> i is ExternalItem.Agent } == 2 }
        val texts = agents.flatMap { it.sent("session/prompt") }.map { p -> ((p.params()["prompt"] as JsonArray)[0] as JsonObject)["text"].let { (it as JsonPrimitive).content } }
        assertEquals(listOf("$UNDID\n\nFirst", "$UNDID\n\nSecond", "Third"), texts)
    }

    @Test
    fun `the note isn't told again when the turn failed after the agent started on it`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        var fail = true
        val s = session(agents) { _: Int, a: FakeAcpAgent ->
            val answer = a.on.getValue("session/prompt")
            a.on["session/prompt"] = { p ->
                if (fail) {
                    update(FakeAcpAgent.text("Looking"))
                    null.also { error(received.last { "prompt" in it.toString() }.idValue, -32000, "overloaded") }
                } else {
                    answer(p)
                }
            }
        }
        notes.add("c1", UndoNote(listOf("a.md")))
        s.send("First")
        s.state.first { it.failed != null }
        fail = false
        s.send("Second")
        s.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.count { i -> i is ExternalItem.Agent } == 2 }
        assertEquals(listOf("$UNDID\n\nFirst", "Second"), agents.flatMap { it.sent("session/prompt") }.map { it.words() })
    }

    @Test
    fun `the session's own news isn't the agent starting on a message`() = runTest {
        val s = session(mutableListOf()) { _: Int, a: FakeAcpAgent ->
            a.on["session/prompt"] = {
                update(Json.parseToJsonElement("""{"sessionUpdate":"available_commands_update","availableCommands":[]}""") as JsonObject)
                null.also { error(received.last { "prompt" in it.toString() }.idValue, -32000, "overloaded") }
            }
        }
        notes.add("c1", UndoNote(listOf("a.md")))
        s.send("First")
        s.state.first { it.failed != null }
        assertEquals(listOf("a.md"), notes.take("c1")?.undone)
    }

    @Test
    fun `an agent that works on without the connection has the note, and one that's gone hasn't`() = runTest {
        for (parked in listOf(true, false)) {
            val agents = mutableListOf<FakeAcpAgent>()
            val asked = CompletableDeferred<Unit>()
            val s = session(agents) { _: Int, a: FakeAcpAgent -> a.on["session/prompt"] = { asked.complete(Unit); null } }
            notes.add("c1", UndoNote(listOf("a.md")))
            s.send("First")
            asked.await()
            agents.single().kept = if (parked) Parked else null
            agents.single().exit(1)
            s.state.first { it.phase is ExternalPhase.Offline }
            testScheduler.runCurrent()
            assertEquals(if (parked) null else listOf("a.md"), notes.take("c1")?.undone, "parked: $parked")
        }
    }

    @Test
    fun `a chat being deleted drops the message whose files are still going, and starts no agent for it`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val upload = CompletableDeferred<Unit>()
        var deleting = false
        // The last file arrives while the chat is being closed.
        val s = session(agents, onSave = { if (deleting) upload.complete(Unit).also { delay(1_000) } })
        s.send("Hi")
        s.state.first { it.phase == ExternalPhase.Ready && it.transcript.items.any { i -> i is ExternalItem.Agent } }
        s.sends.offer(files = true) { upload.await(); s.send("Read this") }
        testScheduler.runCurrent()
        deleting = true
        s.dispose()
        assertTrue(upload.isCompleted)
        assertEquals(1, agents.size)
        assertEquals(1, s.state.value.transcript.items.count { it is ExternalItem.User })
    }

    /** A run the machine goes on with, which Locus stopped trying to reach. */
    private object Parked : KeptLink {
        override val away = MutableStateFlow(false)
        override val parked = ExternalProblem.SshDropped
        override val stopped: KeptStop? = null
        override val limit = 1.hours
        override var save: suspend () -> Unit = {}
        override fun tryNow() = Unit
        override suspend fun <T> still(take: () -> T): KeptMoment<T> = KeptMoment(take(), null, running = true)
        override fun greeted(info: String) = Unit
    }

    private fun JsonObject.words(): String = ((params()["prompt"] as JsonArray)[0] as JsonObject)["text"].let { (it as JsonPrimitive).content }

    private companion object {
        const val UNDID = "[Locus: the user undid your changes to a.md. Read those files again before you change them.]"
    }
}
