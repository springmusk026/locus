package dev.locus.core.data.acp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** The agent's terminals (the terminal methods): where commands may run, what's kept of their output, Stop, the time limit, and the project's rules. */
class ExternalTerminalsTest {
    /** A command the test drives: it prints what's sent to [out] and exits with [exit]'s code. */
    private class FakeProcess : TerminalProcess {
        val out = Channel<String>(Channel.UNLIMITED)
        val exit = CompletableDeferred<Int>()
        var killed = false
        override suspend fun pump(onText: (String) -> Unit) {
            for (text in out) onText(text)
        }
        override suspend fun awaitExit(): Int = exit.await()
        override suspend fun kill() {
            killed = true
            out.close()
            exit.complete(137)
        }
    }

    private class Starter : TerminalStarter {
        val started = mutableListOf<Triple<String, String, Map<String, String>>>()
        val processes = mutableListOf<FakeProcess>()
        override suspend fun start(commandLine: String, cwd: String, env: Map<String, String>): TerminalProcess {
            started += Triple(commandLine, cwd, env)
            return FakeProcess().also { processes += it }
        }
    }

    private val root = "/workspace/projects/app"

    @Test
    fun `a command runs in the session's folder, its output is read, and its exit is reported`() = runTest {
        val starter = Starter()
        val views = mutableListOf<ExternalTerminalView>()
        val t = ExternalTerminals(backgroundScope, starter, root, onChange = { views += it })
        val id = t.create(AcpTerminalRequest("npm test", env = mapOf("CI" to "1")))
        assertEquals(Triple("npm test", root, mapOf("CI" to "1")), starter.started.single())
        val p = starter.processes.single()
        p.out.send("1 passed\n")
        p.out.close()
        p.exit.complete(0)
        assertEquals(AcpTerminalExit(0, null), t.waitForExit(id))
        assertEquals(AcpTerminalOutput("1 passed\n", truncated = false, exit = AcpTerminalExit(0, null)), t.output(id))
        assertFalse(views.last().running)
        assertEquals("1 passed\n", views.last().output)
    }

    @Test
    fun `a folder inside the session folder is allowed and one outside it is refused`() = runTest {
        val starter = Starter()
        val t = ExternalTerminals(backgroundScope, starter, root)
        t.create(AcpTerminalRequest("ls", cwd = "$root/src/"))
        assertEquals("$root/src", starter.started.single().second)
        for (outside in listOf("/workspace/projects/other", "/", "$root/../other", "relative/path", "/workspace/projects/app2")) {
            val e = assertFailsWith<AcpException> { t.create(AcpTerminalRequest("ls", cwd = outside)) }
            assertEquals(AcpException.INVALID_PARAMS, e.code)
        }
        assertEquals(1, starter.started.size)
    }

    @Test
    fun `a project rule that blocks the command refuses it with the rule's words, and nothing runs`() = runTest {
        val starter = Starter()
        val t = ExternalTerminals(backgroundScope, starter, root, blockReason = { line -> if ("git push" in line) "Not allowed: the project rule blocks this" else null })
        val e = assertFailsWith<AcpException> { t.create(AcpTerminalRequest("git", listOf("push", "origin", "main"))) }
        assertTrue(e.message!!.startsWith("Not allowed"))
        assertTrue(starter.started.isEmpty())
    }

    @Test
    fun `output past the limit is cut from the start at a whole character`() = runTest {
        val starter = Starter()
        val t = ExternalTerminals(backgroundScope, starter, root)
        val id = t.create(AcpTerminalRequest("cat", outputByteLimit = 10))
        val p = starter.processes.single()
        // "é" is 2 bytes and "😀" 4: 3 + 2 + 4 + 4 = 13 bytes, so the first 3 (the "abc") must go, nothing split.
        p.out.send("abcé😀😀")
        p.out.close()
        p.exit.complete(0)
        t.waitForExit(id)
        val out = t.output(id)
        assertEquals("é😀😀", out.output)
        assertTrue(out.truncated)
        assertTrue(ExternalTerminals.utf8Bytes(out.output) <= 10)
    }

    @Test
    fun `the agent's limit can't go past Locus's own`() = runTest {
        val starter = Starter()
        val t = ExternalTerminals(backgroundScope, starter, root, maxBytes = 4)
        val id = t.create(AcpTerminalRequest("cat", outputByteLimit = 1_000_000))
        val p = starter.processes.single()
        p.out.send("123456")
        p.out.close()
        p.exit.complete(0)
        t.waitForExit(id)
        assertEquals("3456", t.output(id).output)
    }

    @Test
    fun `kill stops the command and reports a signal, and release forgets the terminal`() = runTest {
        val starter = Starter()
        val t = ExternalTerminals(backgroundScope, starter, root)
        val id = t.create(AcpTerminalRequest("npm run dev"))
        assertNull(t.output(id).exit)
        t.kill(id)
        assertTrue(starter.processes.single().killed)
        assertEquals(AcpTerminalExit(null, ExternalTerminals.KILLED), t.waitForExit(id))
        val released = t.release(id)
        assertEquals(ExternalTerminals.KILLED, released?.exit?.signal)
        assertTrue(released!!.stoppedByLocus)
        assertEquals(AcpException.RESOURCE_NOT_FOUND, assertFailsWith<AcpException> { t.output(id) }.code)
    }

    @Test
    fun `a command still running after the time limit is stopped and says why`() = runTest {
        val starter = Starter()
        val t = ExternalTerminals(backgroundScope, starter, root, maxRuntime = 10.minutes)
        val id = t.create(AcpTerminalRequest("sleep 100000"))
        advanceTimeBy(10.minutes.inWholeMilliseconds + 1)
        advanceUntilIdle()
        assertTrue(starter.processes.single().killed)
        val out = t.output(id)
        assertEquals(ExternalTerminals.KILLED, out.exit?.signal)
        assertTrue("ran longer than 10 minutes" in out.output)
    }

    @Test
    fun `closing the session stops every command`() = runTest {
        val starter = Starter()
        val t = ExternalTerminals(backgroundScope, starter, root)
        t.create(AcpTerminalRequest("a"))
        t.create(AcpTerminalRequest("b"))
        assertEquals(2, t.closeAll().size)
        assertTrue(starter.processes.all { it.killed })
    }

    @Test
    fun `a full terminal keeps the right tail and builds the chat's view at most every 100 ms`() = runTest {
        val starter = Starter()
        val views = mutableListOf<ExternalTerminalView>()
        val limit = 64 * 1024
        val t = ExternalTerminals(backgroundScope, starter, root, onChange = { views += it }, maxBytes = limit)
        val id = t.create(AcpTerminalRequest("./gradlew build"))
        val p = starter.processes.single()
        // A build's output: 1,000 reads at once (the terminal fills and stays full), then 50 more over a second.
        val read = (0 until 40).joinToString("") { "line é😀 $it\n" }
        val sent = StringBuilder()
        repeat(1_000) { sent.append(read); p.out.send(read) }
        runCurrent()
        repeat(50) {
            sent.append(read)
            p.out.send(read)
            advanceTimeBy(20)
            runCurrent()
        }
        // Within the interval, the chat shows what was printed last.
        advanceTimeBy(ExternalTerminals.VIEW_INTERVAL_MS + 1)
        runCurrent()
        assertEquals(tail(sent.toString(), limit), views.last().output)
        assertTrue(views.last().running)
        p.out.close()
        p.exit.complete(0)
        t.waitForExit(id)
        advanceUntilIdle()
        val out = t.output(id)
        assertEquals(tail(sent.toString(), limit), out.output)
        assertTrue(out.truncated)
        assertEquals(out.output, views.last().output)
        assertFalse(views.last().running)
        // One view per read before (1,051 views, ~67 million characters copied); now one per interval.
        val chars = views.sumOf { it.output.length.toLong() }
        println("terminal: ${views.size} views, $chars characters copied")
        assertTrue(views.size <= 20, "views: ${views.size}")
        assertTrue(chars <= 20L * limit, "characters copied: $chars")
    }

    @Test
    fun `a late live view never comes after the terminal's end`() = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            val starter = Starter()
            val views = java.util.Collections.synchronizedList(mutableListOf<ExternalTerminalView>())
            val inTimer = CompletableDeferred<Thread>()
            val timerDone = CompletableDeferred<Unit>()
            val endSeen = CompletableDeferred<Unit>()
            val threads = java.lang.management.ManagementFactory.getThreadMXBean()
            val t = ExternalTerminals(scope, starter, root, viewIntervalMs = 0, onChange = { v ->
                if (v.running && v.output.isNotEmpty() && !inTimer.isCompleted) {
                    // The throttled live view, between its check that the command runs and its hand-over: the command
                    // ends now. Wait until its end is either handed over or held back behind this view.
                    val me = Thread.currentThread()
                    inTimer.complete(me)
                    val until = System.nanoTime() + 10_000_000_000
                    while (!endSeen.isCompleted && System.nanoTime() < until) {
                        val blockedOnMe = threads.dumpAllThreads(true, false).any { it.threadState == Thread.State.BLOCKED && it.lockOwnerId == me.id }
                        if (blockedOnMe) break
                        Thread.onSpinWait()
                    }
                    views += v
                    timerDone.complete(Unit)
                } else {
                    views += v
                    if (!v.running) endSeen.complete(Unit)
                }
            })
            val id = t.create(AcpTerminalRequest("make"))
            val p = starter.processes.single()
            p.out.send("building\n")
            kotlinx.coroutines.withTimeout(10_000) {
                inTimer.await()
                p.out.close()
                p.exit.complete(0)
                t.waitForExit(id)
                endSeen.await()
                timerDone.await()
            }
            // The chat keeps the last view it gets: the ended one, with its exit code, not a running one with Stop.
            assertFalse(views.last().running, views.map { it.running }.toString())
            assertEquals(0, views.last().exit?.exitCode)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `output trimmed across many reads matches trimming it all at once`() = runTest {
        val starter = Starter()
        val t = ExternalTerminals(backgroundScope, starter, root, maxBytes = 37)
        val id = t.create(AcpTerminalRequest("cat"))
        val p = starter.processes.single()
        val pieces = listOf("abc", "é😀", "x", "😀😀😀", "ñandú ", "\n", "末尾の行", "z", "", "1234567890", "😀")
        val sent = StringBuilder()
        repeat(20) { i -> pieces.forEach { piece -> sent.append(piece); p.out.send(piece) }; if (i % 3 == 0) runCurrent() }
        runCurrent()
        assertEquals(tail(sent.toString(), 37), t.output(id).output)
        p.out.close()
        p.exit.complete(0)
        t.waitForExit(id)
        assertEquals(tail(sent.toString(), 37), t.output(id).output)
        // Bytes are counted as the encoder writes them, a surrogate without its pair included.
        for (text in listOf("", "abc", "é", "末", "😀", "\uD83D", "\uDE00", "a\uD83Db", "\uDE00\uD83D", "x😀é末\uD83D")) {
            assertEquals(text.encodeToByteArray().size, ExternalTerminals.utf8Bytes(text), text)
        }
    }

    /** The end of [s] that fits in [limit] UTF-8 bytes, whole characters only: what the spec asks a terminal to keep. */
    private fun tail(s: String, limit: Int): String {
        var start = 0
        var bytes = ExternalTerminals.utf8Bytes(s)
        while (bytes > limit) {
            val step = if (Character.isHighSurrogate(s[start])) 2 else 1
            bytes -= ExternalTerminals.utf8Bytes(s.substring(start, start + step))
            start += step
        }
        return s.substring(start)
    }

    @Test
    fun `arguments are quoted for the shell, a bare command is a shell line`() {
        assertEquals("ls -la", AcpTerminalRequest("ls -la").commandLine())
        assertEquals("grep -r 'it'\\''s' src", AcpTerminalRequest("grep", listOf("-r", "it's", "src")).commandLine())
        assertEquals("sh -c 'echo \$HOME'", AcpTerminalRequest("sh", listOf("-c", "echo \$HOME")).commandLine())
    }
}
