package dev.locus.core.agent.tools

import dev.locus.core.agent.FileDiff
import dev.locus.core.model.HiddenText

/**
 * The diff an approval card shows for write_file, edit_file and multi_edit ([FileDiff]): the file as it is
 * now against what the call would leave, compared with [LineDiff] as the changes card does. Nothing is
 * written; the tools work out the new text the way they apply it ([TextEdits]) and pass both sides here.
 */
internal object EditPreview {
    /**
     * [before] → [after] for the file at [path]; [before] is null for a file that doesn't exist yet. [loose]
     * says an edit matched only through a lenient tier.
     */
    fun of(path: String, before: String?, after: String, loose: Boolean = false): FileDiff = when {
        (before?.length ?: 0) > FileDiff.MAX_COMPARE_CHARS || after.length > FileDiff.MAX_COMPARE_CHARS -> FileDiff(path, FileDiff.State.TOO_LARGE)
        (before != null && LineDiff.isBinary(before)) || LineDiff.isBinary(after) -> FileDiff(path, FileDiff.State.BINARY)
        else -> lineDiff(path, before, after, loose)
    }

    private fun lineDiff(path: String, before: String?, after: String, loose: Boolean): FileDiff {
        val script = LineDiff.diff(LineDiff.lines(before.orEmpty()), LineDiff.lines(after))
        val added = script.count { it.op == LineDiff.Op.INSERT }
        val removed = script.count { it.op == LineDiff.Op.DELETE }
        val state = if (before == null) FileDiff.State.NEW_FILE else FileDiff.State.CHANGE
        // An empty new file is still a new file; an existing one keeps every line.
        if (added == 0 && removed == 0) return FileDiff(path, if (before == null) state else FileDiff.State.NO_CHANGE, loose = loose)
        val text = LineDiff.unified(path, script, newFile = before == null, maxLines = FileDiff.MAX_LINES).orEmpty()
        val body = text.lines().dropLastWhile { it.isEmpty() }.filterNot { it.startsWith("--- ") || it.startsWith("+++ ") }
        val (shown, hidden) = shown(body)
        val shownChanged = body.count { it.startsWith("+") || it.startsWith("-") }
        return FileDiff(
            path, state, shown, added, removed,
            moreChanged = (added + removed - shownChanged).coerceAtLeast(0),
            loose = loose,
            hiddenChars = hidden,
        )
    }

    /**
     * [body]'s lines as the card shows them, and how many hidden characters were left out: what a person can't
     * see is removed (bidi controls could make the card read differently from the file), and long lines are cut.
     */
    private fun shown(body: List<String>): Pair<List<String>, Int> {
        var hidden = 0
        val lines = body.map { line ->
            val cleaned = HiddenText.clean(line)
            hidden += cleaned.removed
            cleaned.text.let { if (it.length > FileDiff.MAX_LINE_CHARS) it.take(FileDiff.MAX_LINE_CHARS) + "…" else it }
        }
        return lines to hidden
    }
}
