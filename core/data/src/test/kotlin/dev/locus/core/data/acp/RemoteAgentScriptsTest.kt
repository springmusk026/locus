package dev.locus.core.data.acp

import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** [RemoteAgentScripts] run by this machine's own `sh`, as a machine without `pgrep` would run them. */
class RemoteAgentScriptsTest {
    private val bin = Files.createTempDirectory("no-pgrep").toFile()
    private var agent: Process? = null
    private var children = emptyList<ProcessHandle>()

    @After
    fun tearDown() {
        children.forEach { it.destroyForcibly() }
        agent?.destroyForcibly()
        bin.deleteRecursively()
    }

    /** What [script] prints with only the tools it needs on the PATH, and no `pgrep`. */
    private fun run(script: String): String {
        for (tool in listOf("sh", "base64", "sed", "cut", "tr", "ps", "sleep")) {
            val real = listOf("/bin", "/usr/bin").map { File(it, tool) }.firstOrNull { it.exists() } ?: continue
            File(bin, tool).takeIf { !it.exists() }?.let { Files.createSymbolicLink(it.toPath(), real.toPath()) }
        }
        val p = ProcessBuilder("/bin/sh", "-c", script).apply { environment()["PATH"] = bin.path }.start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(30, TimeUnit.SECONDS))
        return out.trim()
    }

    /** The children this process runs, by their command line (a shell about to become one counts: it keeps its pid). */
    private fun ProcessHandle.sleeps() = descendants().toList().filter { it.info().commandLine().orElse("").contains("sleep 300") }

    private fun started(): RemoteProgram {
        val p = ProcessBuilder("/bin/sh", "-c", "sh -c '${RemoteAgentScripts.ANNOUNCE}'; sleep 300 & sleep 300; true").start().also { agent = it }
        return assertNotNull(RemoteProgram.parse(p.inputStream.bufferedReader().readLine())).also {
            assertTrue(it.valid, "$it")
            // The line comes before the two sleeps start, and the shell that printed it may still be ending.
            val root = ProcessHandle.of(it.pid).get()
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(START_SECONDS)
            while (root.sleeps().size < SLEEPS && System.nanoTime() < end) Thread.sleep(POLL_MS)
            children = root.sleeps()
            assertEquals(SLEEPS, children.size, "the agent's children")
        }
    }

    @Test
    fun `on Linux the children are found in proc and stopped too`() {
        assumeTrue(File("/proc/self/stat").exists())
        val program = started()
        assertEquals(RemoteAgentScripts.STOPPED, run(RemoteAgentScripts.stop(program)))
        assertTrue(agent!!.waitFor(5, TimeUnit.SECONDS))
        assertTrue(children.none { it.isAlive })
    }

    @Test
    fun `with neither pgrep nor proc nothing is touched, and it doesn't claim to have stopped it`() {
        assumeTrue(!File("/proc/self/stat").exists())
        val program = started()
        assertEquals(RemoteAgentScripts.CANT, run(RemoteAgentScripts.stop(program)))
        assertTrue(agent!!.isAlive)
    }

    private companion object {
        /** What the stand-in agent starts: one in the background, one it waits for. */
        const val SLEEPS = 2
        const val START_SECONDS = 10L
        const val POLL_MS = 20L
    }
}
