package dev.locus.widget

import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.WidgetSizes

/**
 * What fits in a widget of a given size (docs/design/android-bridge.md, "Sizes"). RemoteViews can't
 * measure text, so each part has a height from [WidgetSizes] (times the font scale for text) and parts
 * are added, most useful first, while they fit. Pure, so each size's content is unit-tested.
 */
internal object WidgetLayout {
    /** At most this many lines of a run's answer, however tall the widget. */
    const val MAX_RUN_LINES = 8

    /** At most this many lines of the running task's budget. */
    private const val MAX_TASK_LINES = 2

    /** At most this many lines of the tightest limit. */
    private const val MAX_LIMIT_LINES = 2

    /** At most this many lines of a widget's title. */
    private const val MAX_TITLE_LINES = 2

    /**
     * The status widget: whether the next run's line ([next]) and the latest run's label ([runLabel],
     * "Morning digest · 7:02") show, how many lines of the run's answer ([runLines], 0 for none), how many the status
     * itself gets ([titleLines], in the [smallTitle] size where it wouldn't fit otherwise) and how tall Ask Locus is ([button]).
     */
    data class Status(val next: Boolean, val runLabel: Boolean, val runLines: Int, val titleLines: Int = 1, val smallTitle: Boolean = false, val button: Float = WidgetSizes.button.value)

    /**
     * The status widget at [heightDp]: the status and Ask Locus always; then the status's second line when it's
     * [titleLines] long, the answer's first line, the next run, the run's label, then more of the answer while it fits.
     * Ask Locus is a full touch target wherever that leaves the words their room.
     */
    fun status(heightDp: Float, fontScale: Float, hasRun: Boolean, hasNext: Boolean, titleLines: Int = 1): Status {
        val room = Room(heightDp - 2 * WidgetSizes.padding.value - title(1, fontScale) - WidgetSizes.buttonMin.value - Spacing.sm.value)
        val line = WidgetSizes.line.value * fontScale
        val (title, small) = titleIn(room, titleLines, fontScale)
        var lines = if (hasRun && room.take(line + Spacing.xs.value)) 1 else 0
        val next = hasNext && room.take(line + Spacing.xxs.value)
        val label = lines > 0 && room.take(line)
        while (lines in 1 until MAX_RUN_LINES && room.take(line)) lines++
        val button = (WidgetSizes.buttonMin.value + room.left.coerceAtLeast(0f)).coerceAtMost(WidgetSizes.button.value)
        return Status(next, label, lines, title, small, button)
    }

    /** The height of a title of [lines]: its text, or the mark beside it. */
    private fun title(lines: Int, fontScale: Float) = maxOf(WidgetSizes.mark.value, lines * WidgetSizes.titleLine.value * fontScale)

    /**
     * The title's lines, and whether it's in the smaller size: its [wanted] lines, up to two, while there's [room] beside
     * the one already counted; where they don't fit, up to two smaller ones rather than an end in "…".
     */
    private fun titleIn(room: Room, wanted: Int, fontScale: Float): Pair<Int, Boolean> {
        val one = title(1, fontScale)
        val lines = if (wanted > 1 && room.take(title(MAX_TITLE_LINES, fontScale) - one)) MAX_TITLE_LINES else 1
        val two = MAX_TITLE_LINES * WidgetSizes.line.value * fontScale
        return when {
            lines >= wanted -> lines to false
            lines == MAX_TITLE_LINES || room.take((two - one).coerceAtLeast(0f)) -> MAX_TITLE_LINES to true
            else -> 1 to true
        }
    }

    /**
     * The usage widget: whether its [note] ("Today"), the [tokens] under a spend, the seven-day [strip]
     * with its total, and today's [requests] show, how many lines the running task's budget gets, and whether the
     * tightest plan or provider [limit] shows (docs/design/usage-limits.md).
     */
    data class Usage(
        val note: Boolean,
        val tokens: Boolean,
        val strip: Boolean,
        val requests: Boolean,
        val taskLines: Int,
        val stripHeight: Float = 0f,
        /** How many lines the limit gets; 0 when it doesn't show. */
        val limitLines: Int = 0,
        val figureLines: Int = 1,
    ) {
        val limit: Boolean get() = limitLines > 0
    }

    /**
     * The usage widget at [heightDp]: the figure always; then its note, the figure's second line when it's [figureLines]
     * long, the tokens, the tightest limit ([limitLines] long, 0 for none), the task's
     * first line, the week, today's requests and the task's second line while they fit. The week's bars then take the
     * height that's left, up to [WidgetSizes.stripMaxHeight], so a tall tile has no empty band.
     */
    fun usage(heightDp: Float, fontScale: Float, hasTokens: Boolean, hasWeek: Boolean, hasTask: Boolean, limitLines: Int = 0, figureLines: Int = 1): Usage {
        val room = Room(heightDp - 2 * WidgetSizes.padding.value - WidgetSizes.headlineLine.value * fontScale)
        val line = WidgetSizes.line.value * fontScale
        val note = room.take(line + Spacing.xxs.value)
        val figure = if (figureLines > 1 && room.take(WidgetSizes.headlineSmallLine.value * fontScale)) 2 else 1
        val tokens = hasTokens && room.take(line + Spacing.xxs.value)
        var limit = if (limitLines > 0 && room.take(line + Spacing.xxs.value)) 1 else 0
        if (limit in 1 until limitLines.coerceAtMost(MAX_LIMIT_LINES) && room.take(line)) limit++
        var task = if (hasTask && room.take(line + Spacing.sm.value)) 1 else 0
        val strip = hasWeek && room.take(WidgetSizes.stripHeight.value + Spacing.sm.value + line + Spacing.xxs.value)
        val requests = room.take(line + Spacing.xxs.value)
        if (task in 1 until MAX_TASK_LINES && room.take(line)) task++
        val stripHeight = if (strip) (WidgetSizes.stripHeight.value + room.left).coerceAtMost(WidgetSizes.stripMaxHeight.value) else 0f
        return Usage(note, tokens, strip, requests, task, stripHeight, limit, figure)
    }

    /** The Needs you widget: the title's lines and size, and how many lines of the [note] or how many [rows] fit under it. */
    data class NeedsYou(val titleLines: Int, val smallTitle: Boolean, val note: Int, val rows: Int)

    /**
     * The Needs you widget at [heightDp]: the title always, [titleLines] long; then up to two lines of its note when it
     * [hasNote], and as many of its [items] rows (a title and a state) as fit, up to the model's three.
     */
    fun needsYou(heightDp: Float, fontScale: Float, items: Int, titleLines: Int = 1, hasNote: Boolean = false): NeedsYou {
        val room = Room(heightDp - 2 * WidgetSizes.padding.value - title(1, fontScale))
        val (title, small) = titleIn(room, titleLines, fontScale)
        val line = WidgetSizes.line.value * fontScale
        var note = if (hasNote && room.take(line + Spacing.xs.value)) 1 else 0
        if (note > 0 && room.take(line)) note++
        var rows = 0
        while (rows < items && room.take(Spacing.sm.value + 2 * line)) rows++
        return NeedsYou(title, small, note, rows)
    }

    /** The height left, in dp; [take] spends [cost] of it when it's there. */
    private class Room(left: Float) {
        var left: Float = left
            private set

        fun take(cost: Float): Boolean = (left >= cost).also { if (it) left -= cost }
    }
}
