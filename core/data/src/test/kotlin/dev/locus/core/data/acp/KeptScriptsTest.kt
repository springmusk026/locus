package dev.locus.core.data.acp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * An agent that outlives its connection (docs/design/external-agents.md, "Keeping the turn alive"): [KeptTransport] and
 * the real [KeptScripts], run by this machine's own `sh`. Real time: the scripts and the agents are real, but a second of
 * theirs is a fifth of one here ([dev.locus.core.data.remote.BriskSleep]), and the phone's beat with it.
 */
class KeptScriptsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val home = Files.createTempDirectory("kept home").toFile()
    private val machine = LocalKeptMachine(home, scope)
    private val log = File(home, "agent.log")
    private var orphans = 0
    private val pids = mutableListOf<Long>()

    /** Notes each line it gets in agent.log, then answers it. A child of its own, as an agent has its tools. */
    private val echo = "sh -c 'sleep 300 & while IFS= read -r l; do printf \"%s\\n\" \"\$l\" >>\"\$HOME/agent.log\"; printf \"got %s\\n\" \"\$l\"; done'"

    @After
    fun tearDown() {
        // Only what these tests started: the agents' own pids, noted by [started].
        pids.forEach { pid -> ProcessHandle.of(pid).ifPresent { p -> p.descendants().forEach { it.destroyForcibly() }; p.destroyForcibly() } }
        machine.close()
        scope.cancel()
        dev.locus.core.model.FileTrees.delete(home)
    }

    private fun limits(away: Int = 3600, idle: Int = 300, output: Int = 300, bytes: Long = 1L shl 30) =
        KeptLimits(away.seconds, idle.seconds, output.seconds, 1.seconds, bytes)

    private fun transport(saved: KeptRun = KeptRun(machine.run)) = KeptTransport(
        machine, saved, KeptTimings(pauses = listOf(20.milliseconds), steady = 1.hours, beat = 200.milliseconds, settle = 500.milliseconds, limit = 1.hours), MutableStateFlow(0L), orphaned = { orphans++ },
    )

    private suspend fun started(command: String = echo, limits: KeptLimits = limits()): KeptTransport {
        assertEquals(KeptScripts.STARTED, machine.start("cd \"\$HOME\" && exec $command", limits))
        pids += File(machine.folder, "pid").readText().substringBefore(' ').toLong()
        return transport()
    }

    private fun KeptTransport.go() = also { it.turn(1) }.also { t -> scope.launch { t.keepUp() } }

    private suspend fun KeptTransport.next() = withTimeout(LIMIT) { readLine() }

    private fun word(name: String, n: Int = 0) = File(machine.folder, name).readText().trim().split(' ')[n]

    private fun alive(pid: Long) = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

    private suspend fun until(what: String, check: () -> Boolean) {
        val end = System.nanoTime() + LIMIT * 1_000_000
        while (!check() && System.nanoTime() < end) delay(50)
        assertTrue(check(), what)
    }

    private suspend fun agent(): Long {
        until("the agent runs") { File(machine.folder, "prog").isFile }
        return word("prog").toLong()
    }

    @Test
    fun `the output cut after every byte of a line comes once and whole`() = runBlocking {
        val line = """{"a":"é \\ "b" 100% ${'$'}HOME"}"""
        val answer = "got " + asciiJson(line)
        for (n in 0..answer.length) machine.cuts += LocalKeptMachine.Cut(out = n, halfOpen = n % 2 == 0)
        val t = started().go()
        t.writeLine(line)
        assertEquals(answer, t.next())
        assertTrue(machine.connections > answer.length, "each cut was a connection: ${machine.connections}")
        t.writeLine("two")
        assertEquals("got two", t.next())
        assertEquals(listOf(asciiJson(line), "two"), log.readLines(), "each line reached the agent once")
        t.close()
    }

    @Test
    fun `the input cut after every byte reaches the agent once and whole`() = runBlocking {
        val lines = listOf("first line", "second")
        for (n in 0..60) machine.cuts += LocalKeptMachine.Cut(input = n, halfOpen = n % 2 == 1)
        val t = started()
        lines.forEach { t.writeLine(it) }
        t.go()
        assertEquals(lines.map { "got $it" }, lines.map { t.next() })
        until("every cut happened, or nothing was left to send") { machine.cuts.size < 60 }
        t.writeLine("third")
        assertEquals("got third", t.next())
        assertEquals(lines + "third", log.readLines())
        t.close()
    }

    @Test
    fun `large lines and a lot of output come whole through several drops`() = runBlocking {
        val big = "x".repeat(300_000)
        listOf(1, 70_000, 400_000, 900_000).forEach { machine.cuts += LocalKeptMachine.Cut(out = it) }
        val t = started("sh -c 'IFS= read -r l; echo \"\${#l}\"; echo \"\$l\"; i=0; while [ \$i -lt 20000 ]; do echo \"line \$i of the output\"; i=\$((i+1)); done; cat'").go()
        t.writeLine(big)
        assertEquals("300000", t.next())
        assertEquals(big, t.next())
        repeat(20_000) { assertEquals("line $it of the output", t.next()) }
        t.close()
    }

    @Test
    fun `everything is private, and close stops the agent with what it started and leaves nothing`() = runBlocking {
        val t = started().go()
        t.writeLine("a")
        t.next()
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(machine.folder.toPath())))
        machine.folder.listFiles()!!.forEach {
            // A file being written has a short-lived name of its own (`got.tmp`), which may be gone by now.
            val mode = try { Files.getPosixFilePermissions(it.toPath()) } catch (_: NoSuchFileException) { return@forEach }
            assertEquals("rw-------", PosixFilePermissions.toString(mode), it.name)
        }
        val pid = agent()
        val children = ProcessHandle.of(pid).get().descendants().toList()
        assertTrue(children.isNotEmpty())
        t.close()
        // A process that ended counts until whoever has it now noticed.
        until("the agent and its children are gone") { !alive(pid) && children.none { it.isAlive } }
        assertFalse(machine.folder.exists())
        assertEquals(0, orphans)
        assertEquals(AcpEnd.Stopped, t.ended())
    }

    @Test
    fun `stopping during a drop stops the agent, and one that can't be reached is noted for later`() = runBlocking {
        val t = started().go()
        t.writeLine("a")
        t.next()
        val pid = agent()
        machine.reachable = false
        machine.dropAll()
        withTimeout(LIMIT) { t.away.first { it } }
        assertNull(t.ended(), "the turn goes on")
        t.close()
        assertEquals(1, orphans)
        assertTrue(alive(pid))
        machine.reachable = true
        assertTrue(machine.stopRun())
        assertFalse(alive(pid))
    }

    @Test
    fun `an agent whose turn is given up during a drop is still noted to be stopped`() = runBlocking {
        val t = started().go()
        t.writeLine("a")
        t.next()
        val pid = agent()
        machine.reachable = false
        machine.dropAll()
        withTimeout(LIMIT) { t.away.first { it } }
        // Deleting the chat cancels its prompt first; the transport may see that and end before it's closed.
        t.turn(null)
        until("it ended by itself") { t.ended() is AcpEnd.Disconnected }
        t.close()
        assertEquals(1, orphans)
        assertTrue(alive(pid))
        machine.reachable = true
        assertTrue(machine.stopRun())
        assertFalse(alive(pid))
    }

    @Test
    fun `a saved run is attached to again after Locus was ended, its open question asked again and answered once`() = runBlocking {
        val first = started().go()
        first.writeLine("one")
        val ask = """{"id":7,"method":"ask"}"""
        first.next()
        first.asked("n:7", ask)
        first.writeLine("two")
        val saved = scope.async { first.readLine() }.let { it.await(); first.still { }.run }
        // The line read last is still being applied: a save then has no run to go with. (Nothing else reads here.)
        assertNull(saved)
        scope.launch { first.readLine() }
        until("the line is applied") { runBlocking { first.still { }.run?.taken == "got one\ngot two\n".length.toLong() } }
        val run = assertNotNull(first.still { }.run)
        assertEquals(listOf(ask), run.asks)

        val second = transport(run).also { t -> scope.launch { t.keepUp() } }
        assertEquals(ask, second.next())
        assertEquals(listOf(ask), second.still { }.let { run.asks }, "still open until it's answered")
        second.asked("n:7", ask)
        second.answer("n:7", "yes")
        assertEquals("got yes", second.next())
        assertEquals(listOf("one", "two", "yes"), log.readLines())
        second.close()
    }

    @Test
    fun `two attaches at once leave one, and the agent gets each line once`() = runBlocking {
        val t = started().go()
        t.writeLine("a")
        t.next()
        val got = listOf(1, 2, 3).map { n ->
            scope.async {
                var text = ""
                runCatching { withTimeout(8_000) { machine.attach(0) { c -> for (b in c.stdout) text += String(b) } } }
                n to text
            }
        }
        got.awaitAll().forEach { (n, text) -> assertTrue(KeptScripts.ATTACHED in text || text.isEmpty(), "$n: $text") }
        t.writeLine("b")
        assertEquals("got b", t.next())
        assertEquals(listOf("a", "b"), log.readLines())
        t.close()
    }

    @Test
    fun `an agent that ends says its code, all its output first, also when it ended during a drop`() = runBlocking {
        val t = started("sh -c 'read -r l; echo \"\$l\"; while [ ! -f \"\$HOME/go\" ]; do sleep 0.05; done; echo last; echo why >&2; exit 7'").go()
        t.writeLine("a")
        assertEquals("a", t.next())
        machine.reachable = false
        machine.dropAll()
        File(home, "go").writeText("")
        until("it ended meanwhile") { File(machine.folder, "end").isFile }
        machine.reachable = true
        assertEquals("last", t.next())
        assertNull(t.next())
        assertEquals(7, assertIs<AcpEnd.Exited>(t.ended()).code)
        assertTrue("why" in t.stderrTail(), t.stderrTail())
        until("its folder went") { !machine.folder.exists() }
    }

    @Test
    fun `an agent's last words on stderr come before its end, also on a slow machine and with no line break`() = runBlocking {
        // A `tail` that takes its time to start, as on a machine with a lot to do.
        val tail = listOf("/usr/bin/tail", "/bin/tail").first { File(it).canExecute() }
        File(home, "bin").mkdirs()
        File(home, "bin/tail").apply { writeText("#!/bin/sh\nsleep 3\nexec $tail \"\$@\"\n"); setExecutable(true) }
        val t = started("sh -c 'echo early >&2; read -r l; echo \"\$l\"; printf why >&2; exit 7'")
        machine.path = File(home, "bin").path + ":"
        t.go()
        t.writeLine("a")
        assertEquals("a", t.next())
        assertNull(t.next())
        assertEquals(7, assertIs<AcpEnd.Exited>(t.ended()).code)
        assertEquals(listOf("early", "why"), t.stderrTail().lines().filter { it.isNotBlank() }, "each once")
    }

    /** Runs a turn and leaves it with no phone; why the machine stopped the agent. */
    private suspend fun leftAlone(limits: KeptLimits, command: String = echo, turn: Boolean = true): Pair<Long, KeptTransport> {
        val t = started(command, limits)
        if (turn) t.turn(1)
        val job = scope.launch { machine.attach(0) { t.serve(it) } }
        t.writeLine("a")
        t.next()
        until("the machine knows the turn") { !turn || word("turn") == "1" }
        val pid = agent()
        machine.dropAll()
        job.join()
        return pid to t
    }

    @Test
    fun `a turn with no phone goes on until the limit, then the agent is stopped and the chat learns why`() = runBlocking {
        val (pid, t) = leftAlone(limits(away = 12, idle = 2))
        // Three times the idle time, and half the limit.
        delay(1_200)
        assertTrue(alive(pid), "past the idle time, a turn goes on")
        until("stopped at the limit") { !alive(pid) }
        scope.launch { t.keepUp() }
        assertNull(t.next())
        assertIs<AcpEnd.Disconnected>(t.ended())
        assertEquals(KeptStop.LIMIT, t.stopped)
    }

    @Test
    fun `an idle agent, and one whose turn was answered, stop soon after the phone went`() = runBlocking {
        val (idle, _) = leftAlone(limits(idle = 2), turn = false)
        until("the idle one stopped") { !alive(idle) }
        machine.run = "run-2"
        val (answered, _) = leftAlone(limits(idle = 2), "sh -c 'read -r l; echo hi; sleep 2; echo \"{\\\"jsonrpc\\\":\\\"2.0\\\",\\\"id\\\":1,\\\"result\\\":{}}\"; cat'")
        until("the answered one stopped") { !alive(answered) }
        until("why is noted") { File(machine.folder, "end").isFile }
        assertEquals("idle", word("end", 1))
    }

    @Test
    fun `an agent that fills the disk is stopped`() = runBlocking {
        val t = started("sh -c 'read -r l; while :; do echo \"\$l\"; done'", limits(bytes = 200_000)).go()
        t.writeLine("y".repeat(500))
        withTimeout(LIMIT) { while (t.readLine() != null) Unit }
        assertEquals(KeptStop.DISK, t.stopped)
    }

    @Test
    fun `after a reboot a pid used again is left alone, and the turn is over`() = runBlocking {
        val t = started().go()
        t.writeLine("a")
        t.next()
        val pid = agent()
        machine.reachable = false
        machine.dropAll()
        // The files as a reboot leaves them: the pids there are now those of other processes, started at another time.
        val keeper = word("pid").toLong()
        val other = ProcessBuilder("/bin/sh", "-c", "echo \$\$; exec sleep 300").start()
        val otherPid = other.inputStream.bufferedReader().readLine()
        File(machine.folder, "pid").writeText("$otherPid long_ago\n")
        File(machine.folder, "prog").writeText("$otherPid long_ago\n")
        machine.reachable = true
        assertNull(t.next())
        assertIs<AcpEnd.Disconnected>(t.ended())
        until("its folder went") { !machine.folder.exists() }
        assertTrue(other.isAlive)
        other.destroy()
        pids += pid
        pids += keeper
    }

    @Test
    fun `a new run stops the chat's earlier one first`() = runBlocking {
        started()
        val pid = agent()
        machine.run = "run-2"
        started()
        assertFalse(alive(pid))
        assertTrue(alive(agent()))
        assertFalse(File(machine.folder.parentFile, "run-1").exists())
        assertTrue(machine.stopRun())
    }

    @Test
    fun `a machine that can't says so and nothing runs there`() = runBlocking {
        val said = machine.sh("PATH=/nowhere; " + KeptScripts.start("c", "r", "echo hi", limits()))
        assertFalse(KeptScripts.STARTED in said, said)
        val jobs = File(home, ".locus-jobs").apply { mkdirs(); setWritable(false) }
        try {
            assertEquals("${KeptScripts.SAYS}no home", machine.start(echo, limits()))
        } finally {
            jobs.setWritable(true)
        }
    }

    private companion object {
        const val LIMIT = 60_000L
    }
}
