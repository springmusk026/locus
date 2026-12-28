package dev.locus.core.designsystem

import java.io.File
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A sheet that comes and goes is shown by a host ([SheetFor], [SheetWhen] or [SheetPages]; docs/design/design-system.md,
 * "How a sheet comes and goes"). Under a bare `if` or `?.let` it is dropped in one frame when its own button closes it.
 */
class SheetGuardTest {

    @Test
    fun `sheets are shown by a host, not under a bare if or let`() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }
        val sources = DesignGuard.sources(root)
        assertTrue(sources.isNotEmpty(), "found no sources under $root")
        val bare = sources.flatMap { file -> bareSheets(file.readText()).map { "${file.relativeTo(root).invariantSeparatorsPath}: $it" } }
        assertEquals(
            emptyList(), bare,
            "Show it with SheetFor(value) { … } or SheetWhen(open) { … }: under `if` or `?.let` the sheet vanishes in one frame when its own button closes it.",
        )
    }

    @Test
    fun `an if or let that drops its sheet is found`() {
        val code = """
            if (confirming) {
                ConfirmSheet(title)
            }
            if (open) LocusSheet(title)
            pending?.let { DeleteSheet(it) }
            pending?.let { chat ->
                dev.locus.core.ui.RenameSheet(chat)
            }
        """.trimIndent()
        assertEquals(listOf("ConfirmSheet", "LocusSheet", "DeleteSheet", "RenameSheet"), bareSheets(code))
    }

    @Test
    fun `a host, and an if that only picks which sheet to show, are fine`() {
        val code = """
            SheetWhen(confirming) { ConfirmSheet(title) }
            SheetFor(pending) { DeleteSheet(it) }
            if (matrix) {
                MatrixSheet()
                return
            }
            if (onMachine) {
                MachineSheet()
            } else {
                PhoneSheet()
            }
            when (open) {
                Page.Backups -> backups?.let { BackupSheet(it) }
            }
            // if (open) LocusSheet(title)
            if (loading) Spinner()
            LocusSheet(title)
        """.trimIndent()
        assertEquals(emptyList(), bareSheets(code))
    }

    private companion object {
        val CONDITIONAL_SHEET = Regex("""(?:\bif \([^\n]*\) (?:\{\s*)?|\?\.let \{ ?(?:[\w, ()]+ ->)?\s*)(?:[a-z]\w*\.)*([A-Z]\w*Sheet)\(""")

        /** The names of the sheets in [text] that go away in one frame with the `if` or `?.let` around them. */
        fun bareSheets(text: String): List<String> {
            val code = DesignGuard.codeLines(text).joinToString("\n")
            return CONDITIONAL_SHEET.findAll(code).filterNot { picksOne(code, it) }.map { it.groupValues[1] }.toList()
        }

        /** Whether another sheet shows when this one doesn't: an `else`, an early return, or a branch of a `when`. */
        private fun picksOne(code: String, match: MatchResult): Boolean {
            val before = code.substring(code.lastIndexOf('\n', match.range.first) + 1, match.range.first)
            val block = match.value.indexOf('{')
            val open = if (block >= 0) match.range.first + block else match.range.last
            val end = closing(code, open)
            return "->" in before || "else " in before || code.substring(end + 1).trimStart().startsWith("else") || "return" in code.substring(open, end)
        }

        private fun closing(code: String, open: Int): Int {
            var depth = 0
            for (i in open until code.length) {
                if (code[i] in "({") depth++
                if (code[i] in ")}" && --depth == 0) return i
            }
            return code.lastIndex
        }
    }
}
