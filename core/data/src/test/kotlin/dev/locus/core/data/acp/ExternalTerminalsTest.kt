package dev.locus.core.data.acp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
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
    fun `arguments are quoted for the shell, a bare command is a shell line`() {
        assertEquals("ls -la", AcpTerminalRequest("ls -la").commandLine())
        assertEquals("grep -r 'it'\\''s' src", AcpTerminalRequest("grep", listOf("-r", "it's", "src")).commandLine())
        assertEquals("sh -c 'echo \$HOME'", AcpTerminalRequest("sh", listOf("-c", "echo \$HOME")).commandLine())
    }
}
