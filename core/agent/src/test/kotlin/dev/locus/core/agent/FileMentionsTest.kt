package dev.locus.core.agent

import dev.locus.core.agent.prompt.FileMentionSearch
import dev.locus.core.agent.prompt.MentionQuery
import dev.locus.core.agent.tools.FileMentions
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.model.ChatScopeSpec
import dev.locus.core.model.MemoryScope
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The composer's `@` list (docs/design/saved-prompts.md, "@ mentions"): the query, the ranking and the capped walk. */
class FileMentionsTest {
    private val base: File = Files.createTempDirectory("locus").toFile()
    private val ws = Workspace(File(base, "workspace"), File(base, "trash"))

    @AfterTest
    fun cleanUp() {
        base.deleteRecursively()
    }

    private fun file(path: String, modified: Long = 1_000_000L) = File(ws.base, path).apply {
        parentFile.mkdirs()
        writeText("x")
        setLastModified(modified)
    }

    // ---- The query ----------------------------------------------------------------------------

    @Test
    fun `an at sign at the start or after a space opens a search up to the cursor`() {
        assertEquals(MentionQuery(0, 1, ""), MentionQuery.of("@", 1))
        assertEquals(MentionQuery(0, 4, "app"), MentionQuery.of("@app", 4))
        assertEquals(MentionQuery(4, 10, "src/a"), MentionQuery.of("fix @src/a", 10))
        assertEquals(MentionQuery(4, 8, "s"), MentionQuery.of("see\n@src please", 6))
        // The cursor in the middle of the word: the query is what's before it, the word is replaced whole.
        assertEquals(MentionQuery(4, 8, "sr"), MentionQuery.of("fix @src now", 7))
    }

    @Test
    fun `an email, a finished word or a long run is not a search`() {
        assertNull(MentionQuery.of("me@example.com", 14))
        assertNull(MentionQuery.of("@app ", 5))
        assertNull(MentionQuery.of("hello", 5))
        assertNull(MentionQuery.of("@a@b", 4))
        assertNull(MentionQuery.of("`@x", 3))
        assertNull(MentionQuery.of("@" + "a".repeat(MentionQuery.MAX_QUERY + 1), MentionQuery.MAX_QUERY + 2))
        assertNull(MentionQuery.of("@app", 9))
        // The cursor just before the `@` isn't in the search.
        assertNull(MentionQuery.of("@app", 0))
        assertNull(MentionQuery.of("fix @app", 4))
    }

    @Test
    fun `picking a file puts its path in backticks with the cursor after it`() {
        val text = "fix @chk please"
        val mention = MentionQuery.of(text, 8)!!
        val (after, cursor) = MentionQuery.insert(text, mention, "src/checkout/retry.ts")
        assertEquals("fix `src/checkout/retry.ts` please", after)
        assertEquals("fix `src/checkout/retry.ts` ".length, cursor)
        // At the end of the box a space follows, so typing goes on.
        val (end, endCursor) = MentionQuery.insert("@ap", MentionQuery.of("@ap", 3)!!, "app.py")
        assertEquals("`app.py` ", end)
        assertEquals(end.length, endCursor)
        assertNull(MentionQuery.of(end, endCursor))
        assertEquals("`` a`b ``", MentionQuery.quoted("a`b"))
    }

    // ---- Ranking -------------------------------------------------------------------------------

    private val paths = listOf(
        "docs/retry-notes.md",
        "src/checkout/retry.ts",
        "src/checkout/retry.test.ts",
        "src/app.py",
        "tests/test_app.py",
        "README.md",
    )

    @Test
    fun `a name that starts with the query ranks first, then one containing it, then the path`() {
        assertEquals(listOf("src/app.py", "tests/test_app.py"), FileMentionSearch.rank(paths, "app", 10))
        assertEquals(listOf("src/checkout/retry.ts", "src/checkout/retry.test.ts"), FileMentionSearch.rank(paths, "retry.t", 10))
        // Equally good names: the shallower path first.
        assertEquals("docs/retry-notes.md", FileMentionSearch.rank(paths, "retry", 10)[0])
        assertEquals(listOf("src/checkout/retry.ts", "src/checkout/retry.test.ts"), FileMentionSearch.rank(paths, "checkout", 10))
    }

    @Test
    fun `letters in order match fuzzily, closest together first`() {
        assertEquals(listOf("src/checkout/retry.ts", "src/checkout/retry.test.ts"), FileMentionSearch.rank(paths, "chkrtr", 10))
        assertEquals(emptyList(), FileMentionSearch.rank(paths, "zzz", 10))
    }

    @Test
    fun `case and accents are ignored, a slash matches the path, and the limit holds`() {
        assertEquals("README.md", FileMentionSearch.rank(paths, "réad", 10)[0])
        assertEquals(listOf("tests/test_app.py"), FileMentionSearch.rank(paths, "tests/", 10))
        assertEquals(2, FileMentionSearch.rank(paths, "", 2).size)
        assertEquals(paths.take(3), FileMentionSearch.rank(paths, " ", 3))
    }

    // ---- The walk ------------------------------------------------------------------------------

    @Test
    fun `lists files newest first, skipping build and ignored folders`() {
        file("src/old.kt", modified = 1_000_000L)
        file("src/new.kt", modified = 2_000_000L)
        file("node_modules/lib/index.js")
        file("build/out.class")
        file("secret/key.txt")
        File(ws.base, ".gitignore").writeText("secret/\n")
        val listing = FileMentions.list(ws)
        assertEquals(listOf("src/new.kt", "src/old.kt"), listing.paths.filter { it.startsWith("src/") })
        assertFalse(listing.paths.any { it.startsWith("node_modules/") || it.startsWith("build/") || it.startsWith("secret/") })
        assertFalse(listing.capped)
    }

    @Test
    fun `the walk stops at its caps and says so`() {
        repeat(30) { file("many/f$it.txt") }
        val byFiles = FileMentions.list(ws, maxFiles = 10)
        assertEquals(10, byFiles.paths.size)
        assertTrue(byFiles.capped)
        val byEntries = FileMentions.list(ws, maxEntries = 5)
        assertTrue(byEntries.paths.size < 5)
        assertTrue(byEntries.capped)
        assertFalse(FileMentions.list(ws).capped)
    }

    @Test
    fun `in a project chat only the project's folder is listed, relative to it`() {
        file("projects/app/src/main.py")
        file("other.txt")
        val scope = ChatScopeSpec("p", "projects/app", MemoryScope.PROJECT_AND_GLOBAL)
        assertEquals(listOf("src/main.py"), ChatScope.with(scope) { FileMentions.list(ws) }.paths)
        assertTrue("projects/app/src/main.py" in FileMentions.list(ws).paths)
    }

    @Test
    fun `an empty folder lists nothing`() {
        assertEquals(FileMentions.Listing(emptyList(), capped = false), FileMentions.list(ws))
    }
}
