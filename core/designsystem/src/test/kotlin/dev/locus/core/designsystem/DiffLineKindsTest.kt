package dev.locus.core.designsystem

import dev.locus.core.designsystem.DiffLineKind.Added
import dev.locus.core.designsystem.DiffLineKind.Context
import dev.locus.core.designsystem.DiffLineKind.Header
import dev.locus.core.designsystem.DiffLineKind.Hunk
import dev.locus.core.designsystem.DiffLineKind.Removed
import org.junit.Test
import kotlin.test.assertEquals

/** A diff's body lines that look like file headers stay body lines (#454). */
class DiffLineKindsTest {
    /** A SQL file whose `-- comment` line was removed and a `++ x` line added. */
    private val sql = listOf(
        "--- a/schema.sql",
        "+++ b/schema.sql",
        "@@ -1,3 +1,3 @@",
        "--- old comment",
        "+++ new comment",
        " CREATE TABLE t (id INT);",
        "-DROP TABLE x;",
        "+DROP TABLE y;",
    )

    @Test
    fun `a removed sql comment inside a hunk is a removed line, not a header`() {
        assertEquals(listOf(Header, Header, Hunk, Removed, Added, Context, Removed, Added), diffLineKinds(sql))
    }

    @Test
    fun `only the file headers are dropped`() {
        assertEquals(sql.drop(2), diffWithoutFileHeaders(sql))
    }

    @Test
    fun `counts run per hunk, across files, and a hunk without counts is one line`() {
        val diff = listOf(
            "--- a/a.lua", "+++ b/a.lua",
            "@@ -1 +1 @@", "--- lua comment", "+-- lua comment!",
            "\\ No newline at end of file",
            "--- a/b.lua", "+++ b/b.lua",
            "@@ -2,0 +3,1 @@", "+--- added",
        )
        assertEquals(
            listOf(Header, Header, Hunk, Removed, Added, Context, Header, Header, Hunk, Added),
            diffLineKinds(diff),
        )
    }

    @Test
    fun `a hunk header that can't be read keeps lines in the hunk until the next one`() {
        assertEquals(listOf(Hunk, Removed, Added, Hunk), diffLineKinds(listOf("@@ weird @@", "--- x", "+++ y", "@@ -1 +1 @@")))
    }
}
