package dev.locus.core.data.acp

import dev.locus.core.agent.ToolException
import dev.locus.core.data.acp.FakeAcpAgent.Companion.params
import dev.locus.core.data.acp.FakeAcpAgent.Companion.text
import dev.locus.core.data.ssh.SshRefusedException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A message sent at the very moment its chat changes: the start is being refused, the reconnect gives up, the turn ends,
 * Stop or Reconnect was just pressed. It goes, or the chat says it didn't; it never waits for something that is over.
 *
 * The moments are made, not waited for: an observer on an unconfined dispatcher runs inside the state update it sees,
 * and the session's clock is read between its check and its change.
 */
class ExternalSendRaceTest {
    private object Store : ExternalChatStore {
        override suspend fun saveTranscript(chatId: String, transcript: ExternalTranscript) = Unit
        override suspend fun saveSession(chatId: String, sessionId: String?) = Unit
    }

    /** One launch each, in order; the last one repeats. */
    private enum class Launch { REFUSED, AWAY, HANGS, OPENS }

    private companion object {
        /** The reconnect's tries before it gives up, five minutes after the drop. */
        const val TRIES = 14
        const val GIVEN_UP_MS = 301_000L
    }

    private class Chat(val session: ExternalAgentSession, val launches: () -> Int, val agents: List<FakeAcpAgent>) {
        val state get() = session.state.value
        val prompts get() = agents.flatMap { it.sent("session/prompt") }.map(::promptText)

        private fun promptText(o: JsonObject) = (o.params()["prompt"] as JsonArray).joinToString("|") { it.jsonObject["text"]?.jsonPrimitive?.content.orEmpty() }
    }

    private fun TestScope.chat(
        vararg plan: Launch,
        where: ExternalWhere = ExternalWhere.Ssh("h1", "build", "/home/me/app"),
        clock: () -> Long = { 0L },
        parent: CoroutineScope = backgroundScope,
        configure: (FakeAcpAgent) -> Unit = {},
    ): Chat {
        val agents = mutableListOf<FakeAcpAgent>()
        var launches = 0
        val session = ExternalAgentSession(
            chatId = "c1",
            spec = AgentCatalog.legacy.first { it.id == "gemini" },
            where = where,
            initial = ExternalTranscript(),
            sessionId = null,
            launcher = ExternalLauncher { _, _, scope: CoroutineScope ->
                when (plan[launches++.coerceAtMost(plan.lastIndex)]) {
                    Launch.REFUSED -> throw SshRefusedException("build's host key hasn't been confirmed yet.")
                    Launch.AWAY -> throw ToolException("Can't reach 192.0.2.10:22 (connect timed out).")
                    Launch.HANGS -> awaitCancellation()
                    Launch.OPENS -> FakeAcpAgent(scope).also { configure(it); agents += it }
                }
            },
            store = Store,
            files = null,
            parent = parent,
            clock = clock,
            persistDelayMs = 10,
            linkTimings = ExternalLinkTimings(now = { testScheduler.currentTime }),
        )
        return Chat(session, { launches }, agents)
    }

    /** Sends [text] inside the first state update after which [now] is true. */
    private fun TestScope.sendWhen(c: Chat, text: String, now: (ExternalChatState) -> Boolean) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            c.session.state.first(now)
            c.session.send(text)
        }
    }

    /** Runs everything as [real] does, but keeps back the coroutines launched while [holding] until [release]. */
    private class Holding(private val real: CoroutineDispatcher) : CoroutineDispatcher() {
        var holding = false
        private val held = mutableListOf<Pair<CoroutineContext, Runnable>>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (holding) held += context to block else real.dispatch(context, block)
        }

        fun release() = held.toList().also { held.clear() }.forEach { (context, block) -> real.dispatch(context, block) }
    }

    /** A message's one file, which calls [read] once it's read: the session reads it inside the update that takes the message. */
    private class ReadFile(var read: (() -> Unit)? = null) : AbstractList<AcpPromptBlock>() {
        override val size = 1
        override fun get(index: Int): AcpPromptBlock = AcpPromptBlock.Text("file")
        override fun iterator(): Iterator<AcpPromptBlock> {
            read?.also { read = null }?.invoke()
            return super.iterator()
        }
    }

    private fun TestScope.settle() {
        testScheduler.advanceTimeBy(100)
        testScheduler.runCurrent()
    }

    private val refused: (ExternalChatState) -> Boolean = { (it.phase as? ExternalPhase.Offline)?.problem != null }

    @Test
    fun `a first message sent as the start on opening is refused starts the agent again and goes`() = runTest {
        val c = chat(Launch.REFUSED, Launch.OPENS)
        sendWhen(c, "Read this", refused)
        c.session.connectOnOpen()
        settle()
        assertEquals(listOf("Read this"), c.prompts)
        assertNull(c.state.queued)
        assertEquals(2, c.launches())
    }

    @Test
    fun `a first message sent as the start is refused, and refused again, says it wasn't sent`() = runTest {
        val c = chat(Launch.REFUSED)
        sendWhen(c, "Read this", refused)
        c.session.connectOnOpen()
        settle()
        assertEquals("Read this", c.state.unsent?.text)
        assertNull(c.state.queued)
        assertIs<ExternalPhase.Offline>(c.state.phase)
        assertEquals(2, c.launches(), "no more starts than the message asked for")
    }

    @Test
    fun `a later message sent as the start is refused again goes with the one before it`() = runTest {
        val c = chat(Launch.REFUSED, Launch.OPENS)
        sendWhen(c, "And this") { it.unsent != null }
        c.session.send("Read this")
        settle()
        assertEquals(listOf("Read this\n\nAnd this"), c.prompts)
        assertNull(c.state.queued)
    }

    @Test
    fun `a message sent as the reconnect gives up goes`() = runTest {
        val c = chat(Launch.OPENS, *Array(TRIES) { Launch.AWAY }, Launch.OPENS)
        c.session.connect()
        settle()
        assertEquals(ExternalPhase.Ready, c.state.phase)
        sendWhen(c, "Still there?") { (it.phase as? ExternalPhase.Offline)?.problem == ExternalProblem.SshDropped }
        c.agents.single().disconnect()
        testScheduler.advanceTimeBy(GIVEN_UP_MS)
        settle()
        assertEquals(listOf("Still there?"), c.prompts)
        assertNull(c.state.queued)
    }

    @Test
    fun `a message sent as the turn ends goes as the next prompt, not into the queue of an idle agent`() = runTest {
        val end = CompletableDeferred<Unit>()
        var atClock: (() -> Unit)? = null
        val c = chat(Launch.OPENS, clock = { atClock?.also { atClock = null }?.invoke(); 0L }) { a ->
            a.on["session/prompt"] = {
                end.await()
                update(text("ok"))
                buildJsonObject { put("stopReason", "end_turn") }
            }
        }
        c.session.send("First")
        settle()
        assertTrue(c.state.working)
        // The clock is read once the session has decided to queue: the turn ends right there.
        atClock = {
            end.complete(Unit)
            testScheduler.runCurrent()
        }
        c.session.send("Second")
        settle()
        assertEquals(listOf("First", "Second"), c.prompts)
        assertEquals(emptyList(), c.state.queue)
        assertEquals(ExternalPhase.Ready, c.state.phase)
    }

    @Test
    fun `a message sent right after Stop ended a start goes, with the one Stop held back`() = runTest {
        val c = chat(Launch.HANGS, Launch.OPENS)
        c.session.send("Read this")
        settle()
        c.session.stop()
        c.session.send("No, that")
        settle()
        assertEquals(listOf("Read this\n\nNo, that"), c.prompts)
        assertNull(c.state.queued)
        assertEquals(1, c.agents.size)
    }

    @Test
    fun `a message sent right after Reconnect goes once, to one agent`() = runTest {
        val c = chat(Launch.HANGS, Launch.OPENS)
        c.session.connect()
        settle()
        c.session.reconnect()
        c.session.send("Read this")
        settle()
        assertEquals(listOf("Read this"), c.prompts)
        assertEquals(1, c.agents.size)
        assertEquals(2, c.launches())
    }

    @Test
    fun `a message two starts could take goes once`() = runTest {
        val holding = Holding(StandardTestDispatcher(testScheduler))
        val c = chat(Launch.REFUSED, Launch.OPENS, parent = CoroutineScope(backgroundScope.coroutineContext + holding))
        val file = ReadFile()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            c.session.state.first(refused)
            // What follows the refused start for the message is kept back until the next start takes it.
            holding.holding = true
            c.session.send("Read this", file, emptyList())
            holding.holding = false
            c.session.state.first { it.phase == ExternalPhase.Ready }
            file.read = {
                holding.release()
                testScheduler.runCurrent()
            }
        }
        c.session.connectOnOpen()
        settle()
        assertEquals("Read this", c.state.queued)
        c.session.reconnect()
        settle()
        assertNull(file.read, "the other one came in between")
        assertEquals(listOf("Read this|file"), c.prompts)
        assertNull(c.state.queued)
        assertEquals(1, c.state.transcript.items.count { it is ExternalItem.User })
    }

    @Test
    fun `Stop while the agent's program is starting leaves the chat stopped, not starting`() = runTest {
        val c = chat(Launch.HANGS, Launch.OPENS)
        c.session.connect()
        settle()
        assertIs<ExternalPhase.Connecting>(c.state.phase)
        c.session.stop()
        settle()
        assertEquals<ExternalPhase>(ExternalPhase.Offline(), c.state.phase)
    }

    @Test
    fun `Stop while the agent's program is starting for a message says the message wasn't sent`() = runTest {
        val c = chat(Launch.HANGS, Launch.OPENS)
        c.session.send("Read this")
        settle()
        c.session.stop()
        settle()
        assertEquals<ExternalPhase>(ExternalPhase.Offline(), c.state.phase)
        assertEquals("Read this", c.state.unsent?.text)
        c.session.resend()
        settle()
        assertEquals(listOf("Read this"), c.prompts)
    }
}
