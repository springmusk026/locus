package dev.locus.core.data.acp

import dev.locus.core.data.remote.TestSshServer
import dev.locus.core.model.SshAuth
import dev.locus.core.model.SshHost
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A coding agent's turn that goes on while the SSH connection is down (docs/design/external-agents.md, "Keeping the turn
 * alive"), whole: [ExternalAgentSession], [AgentLauncher], SshService and the real scripts against [TestSshServer], with a
 * small ACP agent in shell. Real time.
 */
class KeptSessionTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val graph = TestGraph(scope)
    private val dir = Files.createTempDirectory("kept-ssh").toFile()
    private val home = File(dir, "home/${TestSshServer.USER}").apply { mkdirs() }
    private val servers = mutableListOf<TestSshServer>()
    private val keptDir = File(dir, "kept")
    private val where = ExternalWhere.Ssh("h1", "build", home.path)
    private var limit: Duration? = 1.hours

    /** Asks permission in each prompt, answers it once permission came (or cancel did), and logs every line it gets. Ends with its folder. */
    private val script = """
        n=0; p=
        say() { printf '%s\n' "${'$'}1"; }
        text() { say '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"'"${'$'}1"'"}}}}'; }
        sleep 300 &
        while IFS= read -r l; do
          printf '%s\n' "${'$'}l" >>"${'$'}HOME/agent.log"
          id=${'$'}(printf '%s' "${'$'}l" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
          case ${'$'}l in
            *'"initialize"'*) say '{"jsonrpc":"2.0","id":'${'$'}id',"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true},"agentInfo":{"name":"sh","version":"1"},"authMethods":[]}}' ;;
            *'"session/new"'*) say '{"jsonrpc":"2.0","id":'${'$'}id',"result":{"sessionId":"s1"}}' ;;
            *'"session/load"'*) say '{"jsonrpc":"2.0","id":'${'$'}id',"result":{}}' ;;
            *'"session/prompt"'*) p=${'$'}id; text 'one '
              (while [ ! -f "${'$'}HOME/go" ]; do [ -d "${'$'}HOME" ] || exit; sleep 0.1; done; text 'two '
               say '{"jsonrpc":"2.0","id":900,"method":"session/request_permission","params":{"sessionId":"s1","toolCall":{"toolCallId":"t1","title":"Run tests","kind":"execute"},"options":[{"optionId":"yes","name":"Allow","kind":"allow_once"}]}}') & ;;
            *'"session/cancel"'*) say '{"jsonrpc":"2.0","id":'${'$'}p',"result":{"stopReason":"cancelled"}}' ;;
            *'"id":900'*) text 'three'; say '{"jsonrpc":"2.0","id":'${'$'}p',"result":{"stopReason":"end_turn"}}' ;;
          esac
        done
    """.trimIndent()
    private val spec = AgentCatalog.legacy.first { it.id == "gemini" }.copy(command = "sh \"\$HOME/agent.sh\"")

    private class Store(private val runs: KeptStore) : ExternalChatStore {
        @Volatile var transcript = ExternalTranscript()
        override suspend fun saveTranscript(chatId: String, transcript: ExternalTranscript) { this.transcript = transcript }
        override suspend fun saveSession(chatId: String, sessionId: String?) = Unit
        override suspend fun saveKept(chatId: String, number: Long, run: KeptRun?) = runs.save(chatId, number, run)
    }

    private val runs = KeptStore(keptDir)
    private val store = Store(runs)

    @After
    fun tearDown() {
        // Only this test's agents, by the pids their own folders name.
        File(home, ".locus-jobs/agents").walk().filter { it.name == "pid" || it.name == "prog" || it.name == "att" }.forEach { f ->
            f.readText().substringBefore(' ').trim().toLongOrNull()?.let { pid -> ProcessHandle.of(pid).ifPresent { p -> p.descendants().forEach { it.destroyForcibly() }; p.destroyForcibly() } }
        }
        servers.forEach { runCatching { it.close() } }
        scope.cancel()
        dev.locus.core.model.FileTrees.delete(dir)
    }

    private fun server(port: Int = 0) = TestSshServer(home, File(dir, "keys").apply { mkdirs() }, port = port, halfOpen = true).also { servers += it }

    private suspend fun trust(server: TestSshServer) {
        File(home, "agent.sh").writeText(script)
        graph.settingsRepository.saveSshHost(
            SshHost("h1", "build", "127.0.0.1", server.port, TestSshServer.USER, SshAuth.PASSWORD.id, graph.ssh.probeFingerprint("127.0.0.1", server.port)),
            password = TestSshServer.PASSWORD, privateKey = null, passphrase = null,
        )
    }

    private fun session(
        initial: ExternalTranscript = ExternalTranscript(),
        run: KeptRun? = null,
        id: String? = null,
        on: CoroutineScope = scope,
        stopGrace: Duration = 10.seconds,
    ): ExternalAgentSession {
        val keeper = KeptOverSsh(
            graph.ssh, runs, MutableStateFlow(0L), scope, { limit },
            KeptTimings(pauses = listOf(200.milliseconds), beat = 200.milliseconds), { KeptLimits(it, tick = 1.seconds) },
        )
        return ExternalAgentSession(
            chatId = "c1", spec = spec, where = where, initial = initial, sessionId = id, launcher = AgentLauncher(graph.linux, graph.ssh, keeper), store = store,
            files = null, parent = on, persistDelayMs = 10, savedRun = run, stopGrace = stopGrace,
        )
    }

    private suspend fun ExternalAgentSession.until(what: String, check: (ExternalChatState) -> Boolean): ExternalChatState =
        withTimeoutOrNull(LIMIT) { state.first(check) } ?: throw AssertionError("never: $what. ${state.value.phase} away=${state.value.away} ${state.value.transcript.items}")

    private val ExternalChatState.reply get() = transcript.items.filterIsInstance<ExternalItem.Agent>().joinToString("") { it.text }
    private fun ExternalChatState.has(kind: ExternalItem.Notice.Kind) = transcript.items.any { it is ExternalItem.Notice && it.kind == kind }
    private fun log(what: String) = File(home, "agent.log").readLines().count { what in it }
    private fun folders() = File(home, ".locus-jobs/agents/c1").list().orEmpty().toList()
    private fun agentPid() = File(home, ".locus-jobs/agents/c1/${folders().single()}/prog").readText().substringBefore(' ').toLong()
    private fun alive(pid: Long) = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

    private suspend fun started(server: TestSshServer, stopGrace: Duration = 10.seconds): ExternalAgentSession {
        trust(server)
        val s = session(stopGrace = stopGrace)
        s.send("Fix the build")
        s.until("the reply starts") { "one" in it.reply }
        return s
    }

    @Test
    fun `a turn goes on while the connection is down, and everything it did shows once`() = runBlocking {
        val first = server()
        val s = started(first)
        assertTrue(s.state.value.has(ExternalItem.Notice.Kind.KEPT), "said once that it goes on")
        val pid = agentPid()
        first.close()
        val away = s.until("away") { it.away }
        assertIs<ExternalPhase.Working>(away.phase)
        // The agent works on meanwhile, and its question waits.
        File(home, "go").writeText("")
        delay(1_000)
        server(first.port)
        val asked = s.until("its question") { it.permissions.isNotEmpty() }
        assertFalse(asked.away)
        // Streamed text shows a moment after it's read ([ExternalChunks]).
        s.until("all it wrote meanwhile") { it.reply == "one two " }
        assertTrue(s.answer(asked.permissions.single().id, "yes"))
        val done = s.until("the turn ends") { it.phase == ExternalPhase.Ready }
        assertEquals("one two three", done.reply)
        assertFalse(done.has(ExternalItem.Notice.Kind.DROPPED))
        assertEquals(pid, agentPid(), "the same agent")
        assertEquals(listOf(1, 1, 1), listOf(log("session/prompt"), log("\"id\":900"), log("\"initialize\"")))
        s.dispose()
        assertFalse(alive(pid))
        assertEquals(emptyList(), folders())
    }

    @Test
    fun `a chat opened after Android ended Locus attaches again, with its question open and answered once`() = runBlocking {
        val first = server()
        trust(first)
        val process = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val old = session(on = process)
        File(home, "go").writeText("")
        old.send("Fix the build")
        old.until("its question") { it.permissions.isNotEmpty() }
        // Any save after the question has it.
        old.noteTitle("The build", fromAgent = false)
        withTimeoutOrNull(LIMIT) { while (store.transcript.kept <= 0 || runs.load("c1", store.transcript.kept)?.asks.isNullOrEmpty()) delay(50) }
        val pid = agentPid()
        // What is on the disk when Android ends the process: nothing Locus does while ending counts.
        val transcript = store.transcript
        val run = assertNotNull(runs.load("c1", transcript.kept))
        assertEquals(1, run.asks.size)
        first.close()
        process.cancel()
        delay(500)
        server(first.port)

        val s = session(transcript, run, "s1")
        s.connectOnOpen()
        val asked = s.until("the question again") { it.permissions.isNotEmpty() }
        assertIs<ExternalPhase.Working>(asked.phase)
        // Streamed text shows a moment after it's read ([ExternalChunks]).
        s.until("all it wrote meanwhile") { it.reply == "one two " }
        assertTrue(s.answer(asked.permissions.single().id, "yes"))
        s.until("the end of the turn") { "three" in it.reply }
        val done = s.until("ready") { it.phase == ExternalPhase.Ready && log("session/load") == 1 }
        assertEquals("one two three", done.reply)
        assertEquals(listOf(1, 1), listOf(log("session/prompt"), log("\"id\":900")))
        assertFalse(alive(pid), "the session is opened again by a new copy, the old one stopped first")
        s.dispose()
    }

    @Test
    fun `Stop while the connection is down stops the turn once it is back`() = runBlocking {
        val first = server()
        val s = started(first)
        first.close()
        s.until("away") { it.away }
        s.stop()
        assertTrue((s.until("stopping") { (it.phase as? ExternalPhase.Working)?.stopping == true }).away)
        server(first.port)
        val done = s.until("stopped") { it.phase == ExternalPhase.Ready }
        assertTrue(done.has(ExternalItem.Notice.Kind.STOPPED))
        assertEquals(1, log("session/cancel"))
        val pid = agentPid()
        s.dispose()
        assertFalse(alive(pid))
    }

    @Test
    fun `a chat deleted while its machine can't be reached stops the agent at the next contact`() = runBlocking {
        val first = server()
        val s = started(first)
        val pid = agentPid()
        first.close()
        s.until("away") { it.away }
        s.dispose()
        assertTrue(alive(pid))
        assertEquals(1, runs.orphans("h1").size)
        server(first.port)
        val other = session()
        other.connect()
        other.until("ready") { it.phase == ExternalPhase.Ready }
        assertFalse(alive(pid))
        assertEquals(0, runs.orphans("h1").size)
        other.dispose()
    }

    @Test
    fun `a chat that goes on elsewhere stops its running turn, and the machine says nothing is left`() = runBlocking {
        val first = server()
        val s = started(first)
        val pid = agentPid()
        assertTrue(s.move.stop())
        assertFalse(alive(pid))
        assertEquals(emptyList(), folders())
        assertEquals(0, runs.orphans("h1").size)
        assertFalse(s.state.value.working)
        // Until the move is over nothing here starts it again; when it failed, the chat works as before.
        s.connect()
        assertIs<ExternalPhase.Offline>(s.state.value.phase)
        s.move.ended()
        s.connect()
        s.until("ready") { it.phase == ExternalPhase.Ready }
        s.dispose()
    }

    @Test
    fun `a chat whose machine can't be reached says it can't tell, and the agent is stopped at the next contact`() = runBlocking {
        val first = server()
        // The turn can't end with the connection down, so the whole wait for it passes.
        val s = started(first, stopGrace = 500.milliseconds)
        val pid = agentPid()
        first.close()
        s.until("away") { it.away }
        assertTrue(runCatching { s.move.stop() }.exceptionOrNull() is Exception)
        assertTrue(alive(pid))
        assertEquals(1, runs.orphans("h1").size)
        server(first.port)
        val other = session()
        other.connect()
        other.until("ready") { it.phase == ExternalPhase.Ready }
        assertFalse(alive(pid))
        other.dispose()
        s.dispose()
    }

    @Test
    fun `Off, and a machine without mkfifo, run the agent as before`() = runBlocking {
        val first = server()
        trust(first)
        limit = null
        val off = session()
        off.connect()
        off.until("ready") { it.phase == ExternalPhase.Ready }
        assertEquals(emptyList(), folders())
        off.dispose()
        limit = 1.hours
        // A home where nothing can be made.
        val jobs = File(home, ".locus-jobs").apply { mkdirs(); setWritable(false) }
        val plain = session()
        plain.send("Hi")
        val s = plain.until("the reply starts") { "one" in it.reply }
        assertFalse(s.has(ExternalItem.Notice.Kind.KEPT))
        plain.dispose()
        // The connection outlives the refused start every time.
        repeat(5) { n ->
            val next = session()
            next.connect()
            next.until("ready, time $n") { it.phase == ExternalPhase.Ready }
            next.dispose()
        }
        jobs.setWritable(true)
        Unit
    }

    private companion object {
        const val LIMIT = 40_000L
    }
}
