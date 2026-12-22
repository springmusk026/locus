package dev.locus.core.data.acp

import dev.locus.core.data.remote.TestSshServer
import dev.locus.core.data.ssh.SshRefusedException
import dev.locus.core.model.SshAuth
import dev.locus.core.model.SshHost
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An agent on an SSH machine whose connection drops (docs/design/external-agents.md, "When the SSH connection drops"),
 * with the real [AgentLauncher] and SshService against [TestSshServer]: which program ran, what a drop looks like, that
 * the program left behind is stopped and nothing else, and that the host key is checked again on every connection.
 * Real time: the server and the programs are real.
 */
class AgentLauncherSshTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val graph = TestGraph(scope)
    private val dir = Files.createTempDirectory("agent-ssh").toFile()
    private val home = File(dir, "home/${TestSshServer.USER}").apply { mkdirs() }
    private val servers = mutableListOf<TestSshServer>()
    private val launcher = AgentLauncher(graph.linux, graph.ssh)
    private val where = ExternalWhere.Ssh("h1", "build", home.path)

    /** Echoes each line, with a child of its own, as an agent has its tools. */
    private val agent = "sh -c 'sleep 300 & while IFS= read -r l; do echo \"got \$l\"; done'"

    @After
    fun tearDown() {
        started.forEach { runCatching { ProcessHandle.of(it).ifPresent { p -> p.descendants().forEach { c -> c.destroyForcibly() }; p.destroyForcibly() } } }
        servers.forEach { runCatching { it.close() } }
        scope.cancel()
        dev.locus.core.model.FileTrees.delete(dir)
    }

    private val started = mutableListOf<Long>()

    private fun server(keys: String = "keys", port: Int = 0) =
        TestSshServer(home, File(dir, keys).apply { mkdirs() }, port = port, halfOpen = true).also { servers += it }

    private suspend fun trust(server: TestSshServer) = graph.settingsRepository.saveSshHost(
        SshHost("h1", "build", "127.0.0.1", server.port, TestSshServer.USER, SshAuth.PASSWORD.id, graph.ssh.probeFingerprint("127.0.0.1", server.port)),
        password = TestSshServer.PASSWORD, privateKey = null, passphrase = null,
    )

    /** The agent started on [server]'s machine, once it answered a line. */
    private suspend fun launched(): AcpTransport {
        val t = launcher.launch(agent, where, scope)
        t.writeLine("hello")
        assertEquals("got hello", withTimeout(LIMIT) { t.readLine() }, "the announcement isn't a line of the agent's")
        started += assertNotNull(t.program).pid
        return t
    }

    private fun alive(pid: Long) = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

    private suspend fun until(what: String, check: () -> Boolean) = withTimeout(LIMIT) { while (!check()) delay(50) }.also { assertTrue(check(), what) }

    @Test
    fun `a dropped agent is left running, then stopped with everything it started, and only it`() = runBlocking {
        val first = server()
        trust(first)
        val t = launched()
        val program = assertNotNull(t.program)
        assertTrue(program.valid, "pid and start are known: $program")
        assertTrue(alive(program.pid))
        val children = ProcessHandle.of(program.pid).get().descendants().toList()
        assertTrue(children.isNotEmpty())

        first.close()
        assertNull(withTimeout(LIMIT) { t.readLine() })
        until("the end is a drop") { t.ended() is AcpEnd.Disconnected }
        assertTrue(alive(program.pid), "nobody told it that Locus is gone")

        server(port = first.port)
        // The same pid with another start is another program: left alone.
        launcher.stopLeft(program.copy(start = "1"), where)
        assertTrue(alive(program.pid))
        launcher.stopLeft(program, where)
        until("the agent and its children stopped") { !alive(program.pid) && children.none { it.isAlive } }
        // Already gone: nothing to do, no failure.
        launcher.stopLeft(program, where)
    }

    @Test
    fun `a machine with another host key is refused when Locus reconnects`() = runBlocking {
        val first = server()
        trust(first)
        val program = assertNotNull(launched().program)
        first.close()
        server(keys = "other-keys", port = first.port)
        assertTrue(assertFailsWith<SshRefusedException> { launcher.stopLeft(program, where) }.message!!.startsWith("SECURITY"))
        assertTrue(assertFailsWith<SshRefusedException> { launcher.launch(agent, where, scope) }.message!!.startsWith("SECURITY"))
        assertTrue(alive(program.pid))
    }

    @Test
    fun `a check is answered, and a link cut after none was ends at once as dropped`() = runBlocking {
        trust(server())
        val t = launched()
        assertTrue(withTimeout(LIMIT) { t.alive() })
        t.drop("the machine stopped answering")
        assertNull(withTimeout(LIMIT) { t.readLine() })
        assertEquals("the machine stopped answering", assertIs<AcpEnd.Disconnected>(t.ended()).reason)
    }

    private companion object {
        const val LIMIT = 20_000L
    }
}
