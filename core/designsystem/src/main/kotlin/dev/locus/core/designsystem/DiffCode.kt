package dev.locus.core.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.text.AnnotatedString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// A diff's line numbers and syntax colours, for [DiffLine] (docs/design/change-tracking.md, "Diff and history").

/** Where a diff line sits in the file: its number before the change ([old]) and after ([new]); null on a side it isn't on. */
@Immutable
data class DiffLineNumbers(val old: Int?, val new: Int?)

/**
 * The line numbers of [lines], a unified diff in order with [kinds] ([diffLineKinds]), counted from each
 * hunk's `@@ -a,b +c,d @@` header: a context line has both, a removed line the old one, an added line the
 * new one. Headers, "\ No newline at end of file" and lines outside a readable hunk have none (null).
 */
fun diffLineNumbers(lines: List<String>, kinds: List<DiffLineKind> = diffLineKinds(lines)): List<DiffLineNumbers?> {
    var old = 0
    var new = 0
    var counting = false
    return lines.mapIndexed { i, line ->
        val kind = kinds[i]
        if (kind == DiffLineKind.Hunk) {
            val start = HUNK_START.find(line)
            counting = start != null
            old = start?.groupValues?.get(1)?.toIntOrNull() ?: 0
            new = start?.groupValues?.get(2)?.toIntOrNull() ?: 0
        }
        when {
            kind == DiffLineKind.Hunk || kind == DiffLineKind.Header || !counting || line.startsWith("\\") -> null
            kind == DiffLineKind.Added -> DiffLineNumbers(null, new++)
            kind == DiffLineKind.Removed -> DiffLineNumbers(old++, null)
            else -> DiffLineNumbers(old++, new++)
        }
    }
}

/** `@@ -a[,b] +c[,d] @@`: where the old and new sides start. */
private val HUNK_START = Regex("^@@ -(\\d+)(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@")

/** How many digits the widest of [numbers] has, so a diff's gutter keeps one width; 0 when none has a number. */
fun diffGutterDigits(numbers: List<DiffLineNumbers?>): Int =
    numbers.maxOfOrNull { n -> maxOf(n?.old ?: 0, n?.new ?: 0) }?.takeIf { it > 0 }?.toString()?.length ?: 0

/**
 * The code of each of [lines] (a unified diff with [kinds]) in syntax colours: each side of the change is
 * coloured as one text ([highlight]), the old side from its context and removed lines, the new side from its
 * context and added lines, so a comment or string that spans lines keeps its colour. Null for a line with
 * no code (headers, hunk headers, "\ No newline"), and for every line when [highlight] has nothing for
 * the language or the diff is longer than [MAX_HIGHLIGHT_CHARS].
 */
fun highlightDiff(lines: List<String>, kinds: List<DiffLineKind>, highlight: (String) -> AnnotatedString?): List<AnnotatedString?> {
    val shown = arrayOfNulls<AnnotatedString>(lines.size)
    fun isCode(i: Int) = !lines[i].startsWith("\\")
    fun colour(side: List<Int>, keep: (DiffLineKind) -> Boolean): Boolean {
        val code = side.joinToString("\n") { lines[it].drop(1) }
        val styled = highlight(code)?.takeIf { it.length == code.length } ?: return false
        var at = 0
        side.forEach { i ->
            val end = at + (lines[i].length - 1).coerceAtLeast(0)
            if (keep(kinds[i])) shown[i] = styled.subSequence(at, end)
            at = end + 1
        }
        return true
    }
    if (lines.sumOf { it.length } <= MAX_HIGHLIGHT_CHARS) {
        val newSide = lines.indices.filter { isCode(it) && (kinds[it] == DiffLineKind.Added || kinds[it] == DiffLineKind.Context) }
        // The old side only when the language is known (the new side was coloured).
        if (colour(newSide) { it != DiffLineKind.Removed }) {
            val oldSide = lines.indices.filter { isCode(it) && (kinds[it] == DiffLineKind.Removed || kinds[it] == DiffLineKind.Context) }
            colour(oldSide) { it == DiffLineKind.Removed }
        }
    }
    return shown.toList()
}

/** Diffs longer than this stay plain: colouring them would hold up the sheet for little gain. */
const val MAX_HIGHLIGHT_CHARS = 200_000

/**
 * Colours code for a diff of the file at a path: [highlight] answers the code in syntax colours for [dark]
 * or light, or null when it doesn't know the file's language. A screen that can colour code passes one
 * down (the chat colours with the same highlighter as its code blocks); without one a diff stays plain.
 */
fun interface DiffHighlighter {
    fun highlight(path: String, code: String, dark: Boolean): AnnotatedString?
}

/** A diff ready to show: its lines with their [kinds], [numbers] and the gutter's [digits] ([diffLines]). */
@Immutable
class DiffLines(val lines: List<String>, val kinds: List<DiffLineKind>, val numbers: List<DiffLineNumbers?>, val digits: Int) {
    val size: Int get() = lines.size
}

/** [lines] (a unified diff, in order) with each line's kind and numbers. */
fun diffLines(lines: List<String>): DiffLines {
    val kinds = diffLineKinds(lines)
    val numbers = diffLineNumbers(lines, kinds)
    return DiffLines(lines, kinds, numbers, diffGutterDigits(numbers))
}

/**
 * [diff]'s code in syntax colours for the file at [path], worked out off the main thread with [highlighter];
 * plain (all null) until then, or when the language isn't known.
 */
@Composable
fun rememberDiffCode(diff: DiffLines, path: String, highlighter: DiffHighlighter?): List<AnnotatedString?> {
    val dark = Locus.isDark
    val plain = remember(diff) { List<AnnotatedString?>(diff.size) { null } }
    // Previews and screenshot renders colour at once, so they show the colours rather than the plain first frame.
    val now = LocalInspectionMode.current
    val coloured = produceState(plain, diff, path, dark, highlighter) {
        if (highlighter != null && !now) {
            value = withContext(Dispatchers.Default) {
                runCatching { highlightDiff(diff.lines, diff.kinds) { highlighter.highlight(path, it, dark) } }.getOrDefault(plain)
            }
        }
    }.value
    return when {
        highlighter == null -> plain
        now -> remember(diff, path, dark, highlighter) { highlightDiff(diff.lines, diff.kinds) { highlighter.highlight(path, it, dark) } }
        else -> coloured
    }
}
