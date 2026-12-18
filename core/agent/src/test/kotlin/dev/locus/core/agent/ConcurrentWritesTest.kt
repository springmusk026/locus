package dev.locus.core.agent

import dev.locus.core.agent.tools.FileReads
import dev.locus.core.agent.tools.SyntaxCheck
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.agent.tools.workspaceTools
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The parent chat and its helpers run tools at the same time, so the read check and the write of
 * write_file, edit_file and multi_edit must be one step per file: of two runs that read the same
 * version, only the first to write may replace it, and the other is told to read it again.
 */
class ConcurrentWritesTest {
    private val base: File = Files.createTempDirectory("locus").toFile()
    private val ws = Workspace(File(base, "workspace"), File(base, "trash"))
    private val tools = ToolRegistry(workspaceTools(ws, SyntaxCheck { _, _ -> null }))

    @AfterTest
    fun cleanup() {
        base.deleteRecursively()
    }

    /** Runs a tool as the loop does, precheck then execute, as [chat]. */
    private suspend fun run(name: String, chat: String, vararg args: Pair<String, String>): ToolResult {
        val obj = JsonObject(args.associate { (k, v) -> k to JsonPrimitive(v) })
        return withContext(ToolCallContext(chat, "call", depth = if (chat == PARENT) 0 else 1, reviewer = null)) {
            tools[name]!!.precheck(obj)?.let { return@withContext ToolResult.error("precheck: $it") }
            try {
                tools[name]!!.execute(obj)
            } catch (e: ToolException) {
                ToolResult.error(e.message.orEmpty())
            }
        }
    }

    /** Runs [a] and [b] on two threads released together, and returns both results. */
    private fun together(a: suspend () -> ToolResult, b: suspend () -> ToolResult): Pair<ToolResult, ToolResult> {
        val start = CyclicBarrier(2)
        val results = arrayOfNulls<ToolResult>(2)
        val threads = listOf(a, b).mapIndexed { i, call ->
            thread {
                start.await(10, TimeUnit.SECONDS)
                results[i] = runBlocking { call() }
            }
        }
        threads.forEach { it.join(30_000) }
        return (results[0] ?: fail("first call didn't finish")) to (results[1] ?: fail("second call didn't finish"))
    }

    @Test
    fun `of two runs replacing a file they both read, exactly one wins`() {
        val file = ws.resolve("a.txt")
        repeat(ROUNDS) { round ->
            file.writeText("v$round")
            runBlocking {
                assertFalse(run("read_file", PARENT, "path" to "a.txt").isError)
                assertFalse(run("read_file", HELPER, "path" to "a.txt").isError)
            }
            val parentText = "parent wrote round $round"
            val helperText = "the helper wrote round $round"
            val (p, h) = together(
                { run("write_file", PARENT, "path" to "a.txt", "content" to parentText) },
                { run("write_file", HELPER, "path" to "a.txt", "content" to helperText) },
            )
            assertTrue(p.isError != h.isError, "round $round: parent: ${p.content} / helper: ${h.content}")
            val loser = if (p.isError) p else h
            assertTrue("has changed on disk since this chat read it" in loser.content && "Read it again" in loser.content, loser.content)
            assertEquals(if (p.isError) helperText else parentText, file.readText(), "round $round")
        }
    }

    @Test
    fun `of two runs creating the same new file, exactly one creates it`() {
        repeat(ROUNDS) { round ->
            val path = "new/f$round.txt"
            val (p, h) = together(
                { run("write_file", PARENT, "path" to path, "content" to "from the parent") },
                { run("write_file", HELPER, "path" to path, "content" to "from the helper, longer") },
            )
            assertTrue(p.isError != h.isError, "round $round: parent: ${p.content} / helper: ${h.content}")
            val (winner, loser) = if (p.isError) h to p else p to h
            assertTrue(winner.content.startsWith("Created"), winner.content)
            assertTrue("hasn't read" in loser.content, loser.content)
            assertEquals(if (p.isError) "from the helper, longer" else "from the parent", ws.resolve(path).readText())
        }
    }

    @Test
    fun `an edit and a rewrite at the same time never lose a change`() {
        val file = ws.resolve("a.py")
        repeat(ROUNDS) { round ->
            file.writeText("x = 1\n# round $round\n")
            runBlocking {
                assertFalse(run("read_file", PARENT, "path" to "a.py").isError)
                assertFalse(run("read_file", HELPER, "path" to "a.py").isError)
            }
            val rewrite = "x = 1\nhelper = True\n# round $round\n"
            val (edit, write) = together(
                { run("edit_file", PARENT, "path" to "a.py", "old_text" to "x = 1", "new_text" to "x = 2") },
                { run("write_file", HELPER, "path" to "a.py", "content" to rewrite) },
            )
            val now = file.readText()
            when {
                edit.isError && write.isError -> fail("round $round: both refused: ${edit.content} / ${write.content}")
                // The rewrite went first; the edit then applied to it by exact match.
                !edit.isError && !write.isError -> assertEquals("x = 2\nhelper = True\n# round $round\n", now, "round $round")
                write.isError -> {
                    assertTrue("has changed on disk" in write.content, write.content)
                    assertEquals("x = 2\n# round $round\n", now, "round $round")
                }
                else -> assertEquals(rewrite, now, "round $round")
            }
        }
    }

    @Test
    fun `a read that overlaps another run's edit never counts as reading the edited version`() {
        val file = ws.resolve("big.txt")
        // Long enough that streaming it takes a while, so the edit lands during some of the reads.
        val rest = (1..20_000).joinToString("") { "line $it of filler text to make the file long\n" }
        repeat(ROUNDS) { round ->
            file.writeText("marker = 1\n$rest")
            runBlocking { assertFalse(run("read_file", PARENT, "path" to "big.txt", "max_lines" to "1").isError) }
            val (read, edit) = together(
                { run("read_file", HELPER, "path" to "big.txt", "max_lines" to "1") },
                { run("edit_file", PARENT, "path" to "big.txt", "old_text" to "marker = 1", "new_text" to "marker = 2") },
            )
            assertFalse(read.isError || edit.isError, "round $round: ${read.content} / ${edit.content}")
            val write = runBlocking { run("write_file", HELPER, "path" to "big.txt", "content" to "the helper's version") }
            if ("marker = 1" in read.content) {
                // The helper saw the version before the edit: replacing the file would lose the edit.
                assertTrue(write.isError && "has changed on disk" in write.content, "round $round: ${write.content}")
                assertTrue(file.readText().startsWith("marker = 2\n"), "round $round")
            } else {
                assertFalse(write.isError, "round $round: ${write.content}")
            }
        }
    }

    @Test
    fun `a same-size change in the same clock tick as the read counts as a change`() {
        val reads = FileReads()
        val file = ws.resolve("a.txt").apply { writeText("x = 1") }
        reads.record("c", file)
        val seen = file.lastModified()
        // Another run's write that kept the size, before the file time moved on.
        file.writeText("x = 2")
        file.setLastModified(seen)
        assertEquals(FileReads.State.CHANGED, reads.state("c", file))
        // Unchanged contents still count as read.
        file.writeText("x = 1")
        file.setLastModified(seen)
        assertEquals(FileReads.State.READ, reads.state("c", file))
    }

    @Test
    fun `a helper's write sends the parent back to read the file, and parent and helper reads stay apart`() = runBlocking {
        ws.resolve("a.txt").writeText("one")
        assertFalse(run("read_file", PARENT, "path" to "a.txt").isError)
        assertTrue("hasn't read" in run("write_file", HELPER, "path" to "a.txt", "content" to "two").content)
        assertFalse(run("read_file", HELPER, "path" to "a.txt").isError)
        assertFalse(run("write_file", HELPER, "path" to "a.txt", "content" to "two, from the helper").isError)

        val refused = run("write_file", PARENT, "path" to "a.txt", "content" to "three")
        assertTrue(refused.isError && "has changed on disk" in refused.content, refused.content)
        assertEquals("two, from the helper", ws.resolve("a.txt").readText())

        assertFalse(run("read_file", PARENT, "path" to "a.txt").isError)
        assertFalse(run("write_file", PARENT, "path" to "a.txt", "content" to "three").isError)
        assertEquals("three", ws.resolve("a.txt").readText())
    }

    private companion object {
        const val PARENT = "c"
        const val HELPER = "helper-1"
        const val ROUNDS = 200
    }
}
