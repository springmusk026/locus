package dev.locus.feature.chat

/*
 * How a reply starts, frame by frame (StreamStartTest, AgentStreamStartTest): until the reply has text to show, a
 * status line says the run is at work; then the reply's text takes the line's place, in the same frame.
 */

/** In every frame the status line (a text [isStatus] accepts) or the reply's own text shows, and never both. */
internal fun statusOrReply(frames: List<Frame>, isStatus: (String) -> Boolean): List<String> = frames.mapNotNull { frame ->
    val shown = frame.texts.filter { it.visible && it.length > 0 }
    val status = shown.any { isStatus(it.text) }
    val reply = shown.any { it.live && !isStatus(it.text) }
    val streamed = "'${frame.streamed.take(STREAMED_CHARS).replace("\n", "\\n")}' streamed"
    when {
        status && reply -> "frame ${frame.index} (${frame.phase}): the status line and the reply's text both show, $streamed"
        !status && !reply -> "frame ${frame.index} (${frame.phase}): neither the status line nor the reply's text shows, $streamed"
        else -> null
    }
}

/**
 * A reply's start: nothing moves back down, the earlier messages move as one, [statusOrReply], and while the text
 * streamed is no more than [opening] (a fence's first line, a list marker: nothing to draw yet), the line shows.
 */
internal fun steadyStart(frames: List<Frame>, opening: String, isStatus: (String) -> Boolean): List<String> {
    val lineless = frames.filter { frame -> frame.onlyOpening(opening) && frame.texts.none { it.visible && isStatus(it.text) } }
        .map { "frame ${it.index} (${it.phase}): only '${it.streamed.replace("\n", "\\n")}' streamed, and no status line" }
    return movedDown(frames) + movedApart(frames) + statusOrReply(frames, isStatus) + lineless
}

/** What a start's run must have shown for [steadyStart] to mean something. */
internal fun startVacuity(frames: List<Frame>, opening: String, isStatus: (String) -> Boolean): List<String> {
    val found = ArrayList<String>()
    val earlier = frames.minOf { frame -> frame.texts.count { it.visible && !it.live && !isStatus(it.text) } }
    if (earlier < 2) found += "only $earlier earlier texts in view"
    if (frames.first().texts.none { it.visible && isStatus(it.text) }) found += "no status line before the reply"
    if (frames.last().live.none { it.visible }) found += "no reply text at the end"
    if (opening.isNotEmpty() && frames.none { it.onlyOpening(opening) }) found += "no frame with no more than '$opening' streamed"
    return found
}

/** The layout that shows the live thought's reasoning: [height] as it's shown, so less each frame while it folds; [top], the lower edge of its label. */
internal data class Panel(val top: Float, val height: Float)

internal fun tallestPanel(frames: List<Frame>): Float = frames.maxOfOrNull { it.panel?.height ?: 0f } ?: 0f

/**
 * How far each text of [before] may come down in [after] because the live thought folds: the list keeps the reply's end
 * at the dock, so what's above the thought's panel comes down by the height the panel lost in that frame, and the rest
 * doesn't. Nothing may when the panel loses over [FOLD_STEP] of its [tallest] height at once: a jump, not a fold.
 */
internal fun foldedAbove(before: Frame, after: Frame, tallest: Float): (TextShot) -> Float {
    val panel = before.panel ?: return { 0f }
    val lost = (panel.height - (after.panel?.height ?: 0f)).coerceAtLeast(0f)
    val allowed = if (lost <= tallest * FOLD_STEP) lost else 0f
    return { text -> if (text.top + text.height <= panel.top + TOLERANCE_PX) allowed else 0f }
}

private fun Frame.onlyOpening(opening: String) = streamed.isNotEmpty() && opening.startsWith(streamed)

private const val STREAMED_CHARS = 40
private const val FOLD_STEP = 0.25f
