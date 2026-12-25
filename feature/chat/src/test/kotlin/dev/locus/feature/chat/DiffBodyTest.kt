package dev.locus.feature.chat

import dev.locus.core.designsystem.DiffLineKind
import org.junit.Test
import kotlin.test.assertEquals

/** The diff sheet drops a file's `---`/`+++` header but keeps body lines that look like one (#454). */
class DiffBodyTest {
    private fun shown(diff: String?) = diffSheetLines(diff).let { it.lines.zip(it.kinds) }

    @Test
    fun `a removed sql comment stays in the diff sheet, tinted as removed`() {
        val diff = "--- a/q.sql\n+++ b/q.sql\n@@ -1,2 +1,2 @@\n--- count the rows\n SELECT 1;\n+++ x\n"
        assertEquals(
            listOf(
                "@@ -1,2 +1,2 @@" to DiffLineKind.Hunk,
                "--- count the rows" to DiffLineKind.Removed,
                " SELECT 1;" to DiffLineKind.Context,
                "+++ x" to DiffLineKind.Added,
            ),
            shown(diff),
        )
        assertEquals(emptyList(), shown(null))
    }
}
