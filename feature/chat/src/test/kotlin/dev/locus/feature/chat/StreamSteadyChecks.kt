package dev.locus.feature.chat

import kotlin.math.min

/*
 * What a streaming reply must not do, frame by frame, as pure functions over what each frame showed
 * (StreamSteadyRun.kt records the frames, StreamSteadyTest asserts on them). Each check returns one line per
 * frame that broke it, so a failure says where, what and by how much.
 */

internal enum class TextKind { TEXT, CELL, LABEL, CODE }

/** A finished line of code (a newline follows it) in view, with its colours: "start-end:argb" runs, empty when plain. */
internal data class CodeLine(val index: Int, val text: String, val colours: String)

/** One text in the transcript in one frame. Positions are in root px; [top] is unclipped. */
internal data class TextShot(
    val id: Int,
    /** The start of the text, for messages. */
    val text: String,
    val length: Int,
    val kind: TextKind,
    /** For a code block's label and code: the block's number in the reply, from 1. */
    val card: Int = 0,
    val left: Float = 0f,
    val top: Float,
    /** Its node's height: its own layout's, also when a parent animating its size shows less of it. */
    val height: Float,
    /** Its bounds in root, clipped (by the viewport, and by a parent that shows less of it); empty when out of view. */
    val clipTop: Float,
    val clipBottom: Float,
    /** Its own text layout's height. */
    val layoutHeight: Float,
    /** Part of the reply being written. */
    val live: Boolean,
    /** For code: its finished lines in view. */
    val lines: List<CodeLine> = emptyList(),
) {
    val visible get() = clipBottom > clipTop

    /** Where the text shows its end: a clip can cut it short, and a node taller than its text shows nothing below it. */
    val shownEnd get() = min(top + min(height, layoutHeight), clipBottom)

    /**
     * What a gap at rest is kept by: a paragraph, a list item (indented) and code end a reply with padding of their own;
     * a table's is the same under every column.
     */
    val restKey get() = if (kind == TextKind.CELL) "$kind" else "$kind@${left.toInt()}"

    /** Whether [later] is this text in a later frame: the same node, still holding this text or more of it, in the same card. */
    fun continuesIn(later: TextShot) = later.id == id && card == later.card && (later.text.startsWith(text) || text.startsWith(later.text))
}

/**
 * [dockTop]: where the dock under the transcript (its fade included) starts; [opaqueTop], where its fade ends. [atRest]:
 * the stream had paused until nothing moved. [texts] are the transcript's, [outside] the words of the texts in view
 * outside it (header, dock). [viewportBottom]: the transcript list's lower edge.
 */
internal data class Frame(
    val index: Int,
    val phase: String,
    val atRest: Boolean,
    val dockTop: Float,
    val texts: List<TextShot>,
    val outside: List<String> = emptyList(),
    val opaqueTop: Float = dockTop,
    val viewportBottom: Float = Float.MAX_VALUE,
    /** Code fences the streamed text has opened: more than the cards shown while a card that just opened isn't drawn yet. */
    val fences: Int = 0,
    /** The reply's text streamed so far. */
    val streamed: String = "",
    /** The live thought's reasoning, while it's open or folding. */
    val panel: Panel? = null,
) {
    val live get() = texts.filter { it.live }

    /** The live text whose shown end is lowest above the dock: the end of what the reader sees (a list item, not its bullet). */
    val end get() = live.filter { it.visible && it.top < dockTop }.maxWithOrNull(compareBy({ it.shownEnd }, { it.left }))
}

internal const val TOLERANCE_PX = 1f

private val TextShot.quoted get() = "'${text.take(QUOTE_CHARS).replace('\n', ' ')}'"

private val Frame.at get() = "frame $index ($phase)"

private val Float.px get() = "%.1f px".format(this)

/**
 * 1. Content never moves back down: a text in two frames in a row never has a larger top in the later one. The same
 * text is the same node holding the same text or more of it ([TextShot.continuesIn]; Compose reuses a node's id for
 * other text), or, where a row was swapped for another (the saved reply for the live one), the one text with the same
 * words in both frames, in the same code card. Above a thought that folds, the texts come down by what the thought
 * lost ([foldedAbove]), and no further.
 */
internal fun movedDown(frames: List<Frame>): List<String> = frames.zipWithNext().mapNotNull { (before, after) ->
    val folded = foldedAbove(before, after, tallestPanel(frames))
    fun unique(frame: Frame) = frame.texts.filter { it.visible }.groupBy { Triple(it.text, it.length, it.card) }.filterValues { it.size == 1 }
        .mapValues { it.value.single() }
    val ids = before.texts.filter { it.visible }.associateBy { it.id }
    val words = unique(before)
    val again = unique(after)
    val moves = after.texts.filter { it.visible }.mapNotNull { now ->
        val key = Triple(now.text, now.length, now.card)
        val was = ids[now.id]?.takeIf { it.continuesIn(now) } ?: words[key]?.takeIf { again[key] === now } ?: return@mapNotNull null
        (now.top - was.top).takeIf { it - folded(was) > TOLERANCE_PX }?.let { now to was }
    }
    val (most, was) = moves.maxByOrNull { (now, was) -> now.top - was.top } ?: return@mapNotNull null
    "${after.at}: ${moves.size} texts moved down, most ${(most.top - was.top).px}, ${most.quoted} (top ${was.top.px} -> ${most.top.px})"
}

/**
 * The gap between the end of the reply and the dock at rest, by the kind of text that ends it and how far it's
 * indented ([TextShot.restKey]: a code card, a table or a list ends with padding of its own): measured at the frames
 * where the stream had paused until all was still. Several pauses ending with one kind give its largest.
 */
internal fun restGaps(frames: List<Frame>): Map<String, Float> = frames.filter { it.atRest }
    .mapNotNull { frame -> frame.end?.let { it.restKey to frame.dockTop - it.shownEnd } }
    .groupBy({ it.first }, { it.second }).mapValues { (_, gaps) -> gaps.max() }

/**
 * 2. No gap opens between the end of the text and the dock beyond the gap at rest ([restGaps]). Where more of the reply
 * lies behind the dock, the content reaches the dock: no gap. Nor while a code fence has opened and its card isn't
 * drawn yet ([Frame.fences]): the renderer gives the empty block a few px of spacing for that tick.
 */
internal fun gapsAboveDock(frames: List<Frame>): List<String> {
    val rest = restGaps(frames)
    return frames.mapNotNull { frame ->
        val end = frame.end ?: return@mapNotNull null
        if (frame.live.any { it.top >= frame.dockTop - TOLERANCE_PX && it.top < frame.viewportBottom }) return@mapNotNull null
        // A fence just opened: the list follows the end of a block that doesn't show yet, its card comes a tick later.
        if (frame.texts.count { it.kind == TextKind.LABEL } < frame.fences) return@mapNotNull null
        val allowed = rest[end.restKey] ?: return@mapNotNull "${frame.at}: no rest measured for ${end.restKey}, ${end.quoted}"
        val gap = frame.dockTop - end.shownEnd
        if (gap <= allowed + TOLERANCE_PX) return@mapNotNull null
        "${frame.at}: ${gap.px} between ${end.quoted} and the dock, ${(gap - allowed).px} more than at rest"
    }
}

/**
 * 3. No line is clipped while it's written: a text's own layout doesn't reach below the height it's shown in (its
 * clipped bounds), unless the cut is the viewport's edge or lies behind the dock's opaque part. A cut in the dock's
 * fade shows: a line there would fade, not end in a hard edge.
 */
internal fun clippedLines(frames: List<Frame>): List<String> = frames.mapNotNull { frame ->
    val cut = frame.texts.filter {
        it.visible && it.top + it.layoutHeight > it.clipBottom + TOLERANCE_PX && it.clipBottom < frame.viewportBottom - TOLERANCE_PX &&
            it.clipBottom < frame.opaqueTop - TOLERANCE_PX
    }
    val worst = cut.maxByOrNull { it.top + it.layoutHeight - it.clipBottom } ?: return@mapNotNull null
    "${frame.at}: ${cut.size} texts cut short, worst ${worst.quoted} laid out ${worst.layoutHeight.px} tall, shown ${(worst.clipBottom - worst.top).px}, " +
        "cut at ${worst.clipBottom.px} (dock at ${frame.dockTop.px}, opaque from ${frame.opaqueTop.px})"
}

/**
 * 4. A finished line of code, once shown, keeps its colours: not plain and then coloured, nor back and forth. A block
 * over [SETTLED_COLOUR_CHARS] is coloured only once appends pause (CodeColours.kt), so its new lines show plain until
 * then: there each line may change once, from plain to coloured, and no more.
 */
internal fun recolouredLines(frames: List<Frame>): List<String> {
    val shown = HashMap<String, String>()
    val settled = HashSet<String>()
    return frames.mapNotNull { frame ->
        val changed = frame.texts.filter { it.kind == TextKind.CODE && it.visible }.flatMap { code ->
            code.lines.mapNotNull { line ->
                val key = "${code.card}:${line.index}:${line.text}"
                val before = shown.put(key, line.colours)
                val waited = code.length > SETTLED_COLOUR_CHARS && before == "" && line.colours.isNotEmpty() && settled.add(key)
                if (before == null || before == line.colours || waited) null else Triple(code.card, line, before)
            }
        }
        val (card, line, before) = changed.firstOrNull() ?: return@mapNotNull null
        val how = when {
            before.isEmpty() -> "plain, then coloured"
            line.colours.isEmpty() -> "coloured, then plain"
            else -> "colours changed"
        }
        "${frame.at}: ${changed.size} lines changed colour, e.g. block $card line ${line.index + 1} '${line.text.trim().take(QUOTE_CHARS)}' $how"
    }
}

/** 5. A code card never shows less code than in the frame before: not emptied, not shortened. */
internal fun shrunkCode(frames: List<Frame>): List<String> = frames.zipWithNext().flatMap { (before, after) ->
    val lengths = before.texts.filter { it.kind == TextKind.CODE }.associate { it.card to it.length }
    val inView = after.texts.filter { it.card > 0 && it.visible }.map { it.card }.toSet()
    after.texts.filter { it.kind == TextKind.CODE && it.card in inView && it.length < (lengths[it.card] ?: 0) }
        .map { "${after.at}: block ${it.card} shows ${it.length} chars of code, ${lengths[it.card]} the frame before" }
}

/**
 * 6. The reply never gets shorter while its text only grows: from the top of its first text to the lowest bottom
 * of its texts' nodes.
 */
internal fun shrunkReply(frames: List<Frame>): List<String> {
    fun height(frame: Frame) = frame.live.takeIf { it.isNotEmpty() }?.let { live -> live.maxOf { it.top + it.height } - live.minOf { it.top } }
    return frames.zipWithNext().mapNotNull { (before, after) ->
        val was = height(before) ?: return@mapNotNull null
        val now = height(after) ?: return@mapNotNull null
        if (now >= was - TOLERANCE_PX) null else "${after.at}: the reply got ${(was - now).px} shorter (${was.px} -> ${now.px})"
    }
}

/**
 * 7. The live row doesn't glide while the list follows the end: its top never moves down two frames in a row, and
 * the end of its text doesn't lie behind the dock (its laid-out end lower than the dock's top) for more than
 * [LAG_FRAMES] frame in a row.
 */
internal fun glides(frames: List<Frame>): List<String> {
    val found = ArrayList<String>()
    var down = 0
    var behind = 0
    frames.zipWithNext().forEach { (before, after) ->
        val was = before.live.minOfOrNull { it.top }
        val now = after.live.minOfOrNull { it.top }
        val fell = if (was != null && now != null) now - was else 0f
        down = if (fell > TOLERANCE_PX) down + 1 else 0
        if (down >= 2) found += "${after.at}: the reply moved down for $down frames in a row, ${fell.px} in this one"
        val end = after.end ?: return@forEach
        // Its whole layout, cut or not: a line still hidden behind the dock is one the list hasn't caught up with.
        val past = end.top + end.layoutHeight - after.dockTop
        behind = if (past > TOLERANCE_PX) behind + 1 else 0
        if (behind > LAG_FRAMES) found += "${after.at}: the end of ${end.quoted} ${past.px} behind the dock for $behind frames in a row"
    }
    return found
}

/**
 * What a run must have shown for the checks to mean something: enough frames; a reply that scrolled several screens;
 * a table; three code blocks, under 1,500 characters, 1,500 to 4,000 and over 4,000, the last one coloured in the end;
 * a rest for each kind of text a reply can end with; and pauses that really came to rest.
 */
internal fun vacuity(frames: List<Frame>): List<String> {
    val found = ArrayList<String>()
    if (frames.size < MIN_FRAMES) found += "only ${frames.size} frames"
    val tops = frames.mapNotNull { frame -> frame.live.minOfOrNull { it.top } }
    val last = frames.lastOrNull() ?: return found + "no frames"
    val scrolled = (tops.firstOrNull() ?: 0f) - (tops.lastOrNull() ?: 0f)
    if (scrolled < SCREENS * last.dockTop) found += "the reply scrolled ${scrolled.px}, less than $SCREENS screens"
    if (frames.none { frame -> frame.texts.count { it.kind == TextKind.CELL && it.visible } >= MIN_CELLS }) found += "no table in view"
    val blocks = last.texts.filter { it.kind == TextKind.CODE }.map { it.length }
    if (blocks.size != BLOCK_SIZES.size || blocks.zip(BLOCK_SIZES).any { (length, range) -> length !in range }) {
        found += "code blocks of $blocks characters, not one in each of $BLOCK_SIZES"
    }
    val coloured = last.texts.filter { it.kind == TextKind.CODE && it.visible }.sumOf { code -> code.lines.count { it.colours.isNotEmpty() } }
    if (coloured < MIN_COLOURED) found += "only $coloured coloured lines of code in view at the end"
    val kinds = restGaps(frames).keys.map { it.substringBefore('@') }.toSet()
    if (!kinds.containsAll(listOf("TEXT", "CELL", "CODE"))) found += "rests measured only for $kinds"
    frames.zipWithNext().filter { (_, rest) -> rest.atRest }.forEach { (before, rest) ->
        val moving = rest.texts.filter { t -> before.texts.none { it.id == t.id && it.top == t.top && it.height == t.height } }
        if (moving.isNotEmpty()) found += "${rest.at} isn't at rest: ${moving.first().quoted} still changes"
    }
    return found
}

/** 8a. [words] never show outside the transcript (the dock's cards). */
internal fun shownOutside(frames: List<Frame>, words: String): List<String> =
    frames.filter { frame -> frame.outside.any { words in it } }.map { "${it.at}: '$words' shows, dock at ${it.dockTop.px}" }

/** All of a check's [found] lines, the first [REPORT_LINES] spelled out. */
internal fun report(check: String, found: List<String>): String =
    "$check: ${found.size} frames\n" + found.take(REPORT_LINES).joinToString("\n") +
        if (found.size > REPORT_LINES) "\n... and ${found.size - REPORT_LINES} more, last: ${found.last()}" else ""

/** The list may follow one frame behind a new line: the end lies behind the dock for that frame. */
internal const val LAG_FRAMES = 1

/** STREAMING_HIGHLIGHT_CHARS in CodeColours.kt: a block being written that is longer is coloured once appends pause. */
internal const val SETTLED_COLOUR_CHARS = 4_000
private const val QUOTE_CHARS = 32
private const val REPORT_LINES = 30
private const val MIN_FRAMES = 2_000
private const val SCREENS = 3
private const val MIN_CELLS = 10
private const val MIN_COLOURED = 10
private val BLOCK_SIZES = listOf(1 until 1_500, 1_500..4_000, 4_001..Int.MAX_VALUE)
