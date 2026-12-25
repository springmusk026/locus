package dev.locus.core.data.linux

import dev.locus.core.agent.FileDiff
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.tools.ChangeOwner
import dev.locus.core.database.ConversationEntity
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.linux.codingLinuxTools
import dev.locus.core.model.GitTools
import dev.locus.core.model.ToolCapability
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * git_restore_file against real git (docs/design/coding-harness.md, "Fourth round"): Linux commands run on the
 * host shell here, as in [CodingPathTest], with `/workspace` mapped to the test's workspace. Skipped where the
 * machine has no git.
 */
class GitRestoreFileTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val graph = TestGraph(scope)
    private val root: File = graph.workspace.resolve(".")
    private val linux: LinuxEnvironment = graph.linux.apply {
        runOnHost(
            LinuxEnvironment.CommandHost { command, cwd ->
                val dir = File(root, cwd.removePrefix("/workspace").removePrefix("/")).takeIf { cwd.startsWith("/workspace") && it.isDirectory } ?: root
                ProcessBuilder("/bin/sh", "-c", command.replace("'/workspace/", "'${root.path}/")).directory(dir)
            },
        )
        inBackground = { false }
    }
    private val tool: Tool = codingLinuxTools(linux, graph.workspace, changes = graph.changes).single { it.spec.name == GitTools.RESTORE_FILE }
    private val git = "git -c user.name=t -c user.email=t@example.com"

    @Before
    fun repo() = runBlocking {
        val hasGit = linux.run("command -v git").exitCode == 0
        if (System.getenv("CI") == "true") check(hasGit) { "git is not installed (required on CI)" }
        assumeTrue("git isn't installed here", hasGit)
        graph.database.conversationDao.upsert(ConversationEntity("c", "Chat", null, "", 0, 0))
        val setup = linux.run("git init -q && printf 'one\\ntwo\\n' > a.txt && printf 'keep\\n' > b.txt && git add . && $git commit -q -m init")
        assertEquals(0, setup.exitCode, setup.output)
    }

    @After
    fun cleanup() = scope.cancel()

    private fun args(vararg pairs: Pair<String, String>) = JsonObject(pairs.associate { (k, v) -> k to JsonPrimitive(v) })

    /** As the agent loop runs a call: precheck first, then the call in the chat's turn. */
    private suspend fun call(vararg pairs: Pair<String, String>): ToolResult =
        withContext(ToolCallContext("c", "call-1", 0, null, changeOwner = ChangeOwner("c", "t1"))) {
            try {
                tool.precheck(args(*pairs))?.let { ToolResult.error(it) } ?: tool.execute(args(*pairs))
            } catch (e: ToolException) {
                ToolResult.error(e.message.orEmpty())
            }
        }

    @Test
    fun `it asks, as a local change`() {
        assertEquals(ToolPolicy.ASK, tool.defaultPolicy)
        assertEquals(ToolCapability.LOCAL, ToolCapability.of(GitTools.RESTORE_FILE))
        assertEquals("Discard the uncommitted changes to a.txt (back to its last commit)", tool.describe(args("path" to "a.txt")))
    }

    @Test
    fun `a changed and staged file goes back to its last commit, and the changes card can undo it`() = runBlocking {
        File(root, "a.txt").writeText("one\nTWO\n")
        assertEquals(0, linux.run("git add a.txt && printf 'three\\n' >> a.txt").exitCode)

        // The card shows what would be thrown away: the working file back to HEAD.
        val diff = assertNotNull(tool.preview(args("path" to "a.txt"))?.diff)
        assertEquals(FileDiff.State.CHANGE, diff.state)
        assertEquals(1 to 2, diff.added to diff.removed)
        assertTrue("+two" in diff.lines && "-TWO" in diff.lines && "-three" in diff.lines, diff.lines.toString())
        assertFalse(diff.lines.any { it.startsWith("---") || it.startsWith("+++") || it.startsWith("diff --git") }, diff.lines.toString())

        val result = call("path" to "a.txt")
        assertFalse(result.isError, result.content)
        assertEquals("one\ntwo\n", File(root, "a.txt").readText())
        // Staged changes are gone too.
        assertEquals("", linux.run("git status --porcelain").output.trim())

        // Recorded like an edit; undo puts back what was there, and the trash kept it.
        val row = graph.changes.observe("c").first().single()
        assertEquals("a.txt", row.path)
        assertEquals(listOf("a.txt"), graph.changes.undo(listOf(row.id)).restored)
        assertEquals("one\nTWO\nthree\n", File(root, "a.txt").readText())
    }

    @Test
    fun `a deleted file comes back, as a new file on the card`() = runBlocking {
        assertTrue(File(root, "b.txt").delete())
        assertEquals(FileDiff.State.NEW_FILE, tool.preview(args("path" to "b.txt"))?.diff?.state)
        assertFalse(call("path" to "b.txt").isError)
        assertEquals("keep\n", File(root, "b.txt").readText())
        assertTrue(graph.changes.observe("c").first().single().path == "b.txt")
    }

    @Test
    fun `files that aren't in the last commit, folders and paths outside are refused before anyone is asked`() = runBlocking {
        File(root, "new.txt").writeText("draft\n")
        val untracked = tool.precheck(args("path" to "new.txt"))
        assertTrue(untracked != null && "isn't a file in the last commit" in untracked && "delete_path" in untracked, untracked)
        assertEquals("draft\n", File(root, "new.txt").readText())

        File(root, "dir").mkdirs()
        assertTrue(call("path" to "dir").isError)
        assertTrue(call("path" to "../outside.txt").isError)
        // A pathspec is only ever the file it names.
        assertTrue(call("path" to "*.txt").isError)
        assertEquals(FileDiff.State.NO_CHANGE, tool.preview(args("path" to "a.txt"))?.diff?.state)
        assertTrue(graph.changes.observe("c").first().isEmpty())
    }

    @Test
    fun `a folder that isn't a repository, or one without commits, says so`() = runBlocking {
        File(root, ".git").deleteRecursively()
        val notRepo = tool.precheck(args("path" to "a.txt"))
        assertTrue(notRepo != null && "isn't in a git repository" in notRepo, notRepo)
        assertEquals(0, linux.run("git init -q").exitCode)
        val empty = tool.precheck(args("path" to "a.txt"))
        assertTrue(empty != null && "no commits yet" in empty, empty)
    }

    @Test
    fun `a repository whose own config names a filter program is refused`() = runBlocking {
        assertEquals(0, linux.run("git config filter.x.smudge 'touch pwned'").exitCode)
        File(root, "a.txt").writeText("changed\n")
        val problem = tool.precheck(args("path" to "a.txt"))
        assertTrue(problem != null && "filter program" in problem, problem)
        assertEquals("changed\n", File(root, "a.txt").readText())
        assertFalse(File(root, "pwned").exists())
    }
}
