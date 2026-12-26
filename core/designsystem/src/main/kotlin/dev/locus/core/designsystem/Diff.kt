package dev.locus.core.designsystem

import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Diff colours, from the status tokens so they mean the same thing everywhere: an added line is the
 * live green, a removed one the critical red. Lines get a soft tint and a coloured sign; the text
 * itself stays the normal ink, so long diffs stay readable in both themes.
 */
@Immutable
data class DiffColors(
    val added: Color,
    val addedBackground: Color,
    val removed: Color,
    val removedBackground: Color,
    /** Hunk headers (`@@ -1,3 +1,4 @@`) and file headers: quiet. */
    val meta: Color,
)

/** Shorthand: `Locus.diff.added`. */
val Locus.diff: DiffColors
    @Composable @ReadOnlyComposable get() {
        val status = LocalStatusColors.current
        return DiffColors(
            // Signs and counts are text, often on the line's tint: the on-container shades read there.
            added = status.onLiveContainer,
            addedBackground = status.live.copy(alpha = 0.12f),
            removed = status.onCriticalContainer,
            removedBackground = status.critical.copy(alpha = 0.12f),
            meta = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

/** Kinds of line in a unified diff. */
enum class DiffLineKind { Added, Removed, Context, Hunk, Header }

/**
 * Which kind [line] of a unified diff is, seen on its own. A line inside a hunk that starts with `--- ` or
 * `+++ ` (a removed `-- comment` in SQL or Lua, an added `++ x`) reads as a header here; [diffLineKinds]
 * tells them apart by counting the hunk's lines, so use it for a whole diff.
 */
fun diffLineKind(line: String): DiffLineKind = when {
    line.startsWith("+++ ") || line.startsWith("--- ") -> DiffLineKind.Header
    line.startsWith("@@") -> DiffLineKind.Hunk
    line.startsWith("+") -> DiffLineKind.Added
    line.startsWith("-") -> DiffLineKind.Removed
    else -> DiffLineKind.Context
}

/**
 * The kind of each of [lines], a unified diff in order. A hunk header (`@@ -1,3 +1,4 @@`) says how many old
 * and new lines follow, so a body line is never taken for a `---`/`+++` file header, whatever it starts
 * with; only lines outside every hunk can be headers. A hunk header without counts means one line each, as
 * in `diff -u`; one that can't be read ends the counting at the next `@@`.
 */
fun diffLineKinds(lines: List<String>): List<DiffLineKind> {
    val hunk = HunkCounter()
    return lines.map(hunk::kindOf)
}

/** Walks a diff's lines in order, counting what's left of the current hunk ([diffLineKinds]). */
private class HunkCounter {
    private var old = 0
    private var new = 0

    /** In a hunk whose header couldn't be read: body lines until the next @@. */
    private var open = false

    fun kindOf(line: String): DiffLineKind = when {
        line.startsWith("@@") -> DiffLineKind.Hunk.also { start(line) }
        !open && old == 0 && new == 0 -> if (line.startsWith("+++ ") || line.startsWith("--- ")) DiffLineKind.Header else diffLineKind(line)
        // "\ No newline at end of file" counts as neither side.
        line.startsWith("\\") -> DiffLineKind.Context
        else -> body(line)
    }

    /** A line inside a hunk, counted against the side(s) it belongs to. */
    private fun body(line: String): DiffLineKind {
        val kind = when {
            line.startsWith("+") -> DiffLineKind.Added
            line.startsWith("-") -> DiffLineKind.Removed
            else -> DiffLineKind.Context
        }
        if (kind != DiffLineKind.Added) old = (old - 1).coerceAtLeast(0)
        if (kind != DiffLineKind.Removed) new = (new - 1).coerceAtLeast(0)
        return kind
    }

    private fun start(header: String) {
        val counts = HUNK.find(header)
        open = counts == null
        old = counts?.let { count(it.groupValues[1]) } ?: 0
        new = counts?.let { count(it.groupValues[2]) } ?: 0
    }

    /** `,3` is 3; a count left out is 1. */
    private fun count(group: String): Int = if (group.isEmpty()) 1 else group.drop(1).toIntOrNull() ?: 0
}

/** `@@ -a[,b] +c[,d] @@`: the old and new counts (`,b`, `,d`), empty when left out. */
private val HUNK = Regex("^@@ -\\d+(,\\d+)? \\+\\d+(,\\d+)? @@")

/**
 * A diff's lines without its `---`/`+++` file headers, for a view whose title already names the file. Body
 * lines that only look like headers (a removed `-- comment`) stay ([diffLineKinds]).
 */
fun diffWithoutFileHeaders(lines: List<String>): List<String> =
    lines.zip(diffLineKinds(lines)).filter { it.second != DiffLineKind.Header }.map { it.first }

/**
 * One line of a unified diff, monospace, tinted by [kind]. Pass the kind from [diffLineKinds] when the
 * line comes from a whole diff; on its own it's read from the line ([diffLineKind]). [wrap] false keeps
 * each line on one row (the caller scrolls sideways); true wraps long lines. With [digits] above 0 a
 * gutter shows the line's old and new [numbers] ([diffLineNumbers]), each column [digits] wide, so every
 * line of the diff lines up; [code] is the line's code in syntax colours ([rememberDiffCode]), else it is
 * shown in the normal ink.
 */
@Composable
fun DiffLine(
    line: String,
    modifier: Modifier = Modifier,
    wrap: Boolean = true,
    kind: DiffLineKind = diffLineKind(line),
    numbers: DiffLineNumbers? = null,
    digits: Int = 0,
    code: AnnotatedString? = null,
) {
    val colors = Locus.diff
    val (background, signColor) = colors.tintOf(kind)
    // The numbers and the sign stay at the left of the code in every language.
    LeftToRight {
        Row(modifier.fillMaxWidth().background(background).padding(horizontal = Spacing.sm)) {
            when (kind) {
                DiffLineKind.Hunk, DiffLineKind.Header -> Text(
                    line,
                    style = CodeTextStyle,
                    color = colors.meta,
                    maxLines = if (wrap) Int.MAX_VALUE else 1,
                    overflow = TextOverflow.Clip,
                    modifier = Modifier.padding(vertical = if (kind == DiffLineKind.Hunk) 2.dp else 0.dp),
                )
                else -> {
                    if (digits > 0) DiffGutter(numbers, digits)
                    Text(line.take(1).ifEmpty { " " }, style = CodeTextStyle, color = signColor, modifier = Modifier.width(14.dp))
                    val text = code ?: AnnotatedString(line.drop(1))
                    Text(
                        text,
                        // A wrapped line hangs two characters past its own indent, so its continuation never
                        // reads as the next line of the file.
                        style = if (wrap) CodeTextStyle.copy(textIndent = hangingIndent(text.text)) else CodeTextStyle,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = if (wrap) Int.MAX_VALUE else 1,
                        overflow = TextOverflow.Clip,
                    )
                }
            }
        }
    }
}

/** A line of [kind]'s background tint and the colour of its sign. */
private fun DiffColors.tintOf(kind: DiffLineKind): Pair<Color, Color> = when (kind) {
    DiffLineKind.Added -> addedBackground to added
    DiffLineKind.Removed -> removedBackground to removed
    else -> Color.Transparent to meta
}

/**
 * A diff line's old and new numbers, quiet and end-aligned in columns [digits] wide. Screen readers skip
 * them: the sign and the code say what the line is.
 */
@Composable
private fun DiffGutter(numbers: DiffLineNumbers?, digits: Int) {
    // Measured, not estimated: a font's digits can be a little wider than 0.6em, and a clipped number misleads.
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val width = remember(digits, density, measurer) { with(density) { measurer.measure("0".repeat(digits), GutterStyle).size.width.toDp() } }
    // Full meta colour, not muted: the numbers sit on the tinted added/removed rows and must reach 4.5:1 there.
    val color = Locus.diff.meta
    Row(Modifier.padding(end = Spacing.xs).clearAndSetSemantics {}) {
        listOf(numbers?.old, numbers?.new).forEachIndexed { i, n ->
            Text(
                n?.toString().orEmpty(),
                style = GutterStyle,
                color = color,
                textAlign = TextAlign.End,
                maxLines = 1,
                // The gap goes outside the column's width, or it would eat into the digits.
                modifier = (if (i == 0) Modifier.padding(end = Spacing.xs) else Modifier).width(width),
            )
        }
    }
}

/** The gutter's numbers: a step smaller than the code, on the code's line height so each sits on its line. */
private val GutterStyle = CodeTextStyle.copy(fontSize = MonoCaption.fontSize)

/** The continuation indent for a wrapped diff line: its leading whitespace plus two characters. */
private fun hangingIndent(code: String): TextIndent {
    val leading = code.takeWhile { it == ' ' || it == '\t' }.sumOf { if (it == '\t') 4 else 1 }
    // A monospace character is about 0.6em wide.
    val width = CodeTextStyle.fontSize.value * MonoAdvance * (leading + 2).coerceAtMost(MaxHangChars)
    return TextIndent(firstLine = 0.sp, restLine = width.sp)
}

private const val MonoAdvance = 0.6f

/** Deeply indented code doesn't hang further than this, so its wrapped text keeps some width. */
private const val MaxHangChars = 12
