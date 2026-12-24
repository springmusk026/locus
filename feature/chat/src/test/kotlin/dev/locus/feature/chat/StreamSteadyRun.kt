package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.agent.RunState
import dev.locus.core.designsystem.DockFade
import dev.locus.core.designsystem.LocusTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import org.robolectric.Shadows.shadowOf
import kotlin.math.max
import kotlin.math.min

/**
 * A part of the scripted reply, streamed without a break; after one that [rests], the stream pauses until all is still.
 * [run]: the run's state from the segment's first frame on. One that [restarts] replaces the reply so far (a retry);
 * one that [reasons] streams the run's reasoning instead. [before]: what the reader does just before it, such as scrolling.
 */
internal class Segment(
    val phase: String,
    val text: String,
    val rests: Boolean = false,
    val run: RunState? = null,
    val restarts: Boolean = false,
    val reasons: Boolean = false,
    val before: ComposeTestRule.() -> Unit = {},
)

/** A run's frames while the reply streamed, and from the last of those on, how it ended. */
internal class Recording(val stream: List<Frame>, val end: List<Frame>)

/**
 * The real chat screen with a run in progress, its live reply streamed from a script a few characters a frame, and
 * every frame recorded as the reader sees it while the list follows the end. The test clock moves only here, one
 * 16 ms frame at a time, with animations on.
 *
 * Code is highlighted on Dispatchers.Default, a real thread pool the test clock doesn't drive. To keep the run the
 * same every time, after each frame nothing goes on until that pool is idle (no task queued, no worker holding a
 * CPU) and the results it handed back to the composition's dispatcher have run; only then is the frame recorded and
 * the next one started. So a highlight that starts in one frame always lands before the next, as on a phone where a
 * pass takes less than a frame; what a reader would see for that frame or two is then fixed.
 *
 * [first]: how the reply starts, which marks where its row begins. [run]: the run's state before the reply starts.
 * [screen]: another screen to stream into (a coding agent's chat), given the text streamed so far.
 */
internal class SteadyStream(
    private val compose: ComposeTestRule,
    private val first: String = FIRST_HEADING,
    run: RunState = RunState(running = true),
    private val screen: (@Composable (reply: () -> String) -> Unit)? = null,
) {
    private val frames = ArrayList<Frame>()
    private val reply = mutableStateOf("")
    private val state = mutableStateOf(Fx.state(EARLIER, run = run))

    /** Streams [segments], [deltas] characters a frame in turn, then ends the run with [ending] ([end]); closes the screen after. */
    fun record(segments: List<Segment>, deltas: IntArray = DELTAS, ending: SteadyStream.() -> Unit): Recording {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        compose.mainClock.autoAdvance = true
        val scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    if (screen != null) {
                        screen { reply.value }
                    } else {
                        ChatScreen(
                            state = state.value, onBack = {}, onOpenBrowser = {}, streamingText = { reply.value }, onSend = {}, onStop = {},
                            onAnswer = { _, _ -> }, onDismissMessages = {}, onResume = {},
                        )
                    }
                }
            }
        }
        try {
            compose.waitForIdle()
            compose.mainClock.autoAdvance = false
            var step = 0
            segments.forEach { segment ->
                segment.before(compose)
                segment.run?.let { run -> state.value = state.value.copy(run = run) }
                // The segments since the last restart, before this one.
                val before = segments.takeWhile { it !== segment }.filterNot { it.reasons }.let { it.drop(it.indexOfLast { s -> s.restarts }.coerceAtLeast(0)) }
                val base = if (segment.restarts) "" else before.joinToString("") { it.text }
                var sent = 0
                while (sent < segment.text.length) {
                    sent = min(segment.text.length, sent + deltas[step++ % deltas.size])
                    val text = segment.text.substring(0, sent)
                    if (segment.reasons) state.value = state.value.let { it.copy(run = it.run.copy(reasoning = text)) } else reply.value = base + text
                    frame(segment.phase, atRest = false)
                }
                if (segment.rests) repeat(REST_FRAMES) { frame(segment.phase, atRest = it == REST_FRAMES - 1) }
            }
            val streamed = frames.size
            ending()
            return Recording(frames.subList(0, streamed).toList(), frames.subList(streamed - 1, frames.size).toList())
        } finally {
            scenario.close()
        }
    }

    /**
     * Ends the run: for [between] frames the run state says it ended (as [ended]) while the list still ends on the user's
     * message, as when the state reaches the screen before the saved transcript does; then the saved reply is in the
     * list and the run is over, in one state, and everything comes to rest. [thought]: saved before the reply.
     */
    fun end(between: Int = 0, ended: RunState = RunState(), actions: Boolean = false, thought: ChatItem.Thought? = null) {
        val saved = ChatItem.Assistant("a3", reply.value)
        reply.value = ""
        if (between > 0) {
            state.value = state.value.copy(run = ended)
            repeat(between) { frame("run ended, no saved reply yet", atRest = false) }
        }
        // The row under a finished reply: copy, regenerate, how long it took.
        val under = if (actions) listOf(ChatItem.TurnEnd("a3:end", TurnBranch(from = "u3", branch = null, last = true))) else emptyList()
        val items = state.value.items + listOfNotNull(thought) + saved + under
        state.value = state.value.copy(items = items, rows = groupSteps(items), run = ended)
        repeat(REST_FRAMES) { frame("saved reply", atRest = it == REST_FRAMES - 1) }
    }

    private fun frame(phase: String, atRest: Boolean) {
        compose.mainClock.advanceTimeByFrame()
        settleBackground()
        frames += capture(frames.size, phase, atRest)
    }

    /** Waits for Dispatchers.Default to finish what it was given, then runs what it handed back, until neither has more. */
    private fun settleBackground() {
        val deadline = System.nanoTime() + BACKGROUND_LIMIT_NS
        do {
            while (!defaultIdle()) {
                check(System.nanoTime() < deadline) { "Dispatchers.Default still busy: $scheduler" }
                Thread.yield()
            }
            // Runs the composition's due tasks without moving the clock.
            compose.mainClock.advanceTimeBy(0, ignoreFrameDuration = true)
        } while (!defaultIdle())
    }

    /** From the pool's own description (kotlinx.coroutines' CoroutineScheduler.toString), which counts both. */
    private fun defaultIdle(): Boolean {
        val described = scheduler
        fun count(label: String) = Regex("$label = (\\d+)").find(described)?.groupValues?.get(1)?.toInt()
        val running = count("CPUs acquired")
        val queued = count("global CPU queue size")
        val local = Regex("running workers queues = \\[(.*?)]").find(described)?.groupValues?.get(1)
        check(running != null && queued != null && local != null) { "Dispatchers.Default describes itself differently now: $described" }
        return running == 0 && queued == 0 && local.isEmpty()
    }

    private val scheduler get() = (Dispatchers.Default as ExecutorCoroutineDispatcher).executor.toString()

    private fun capture(index: Int, phase: String, atRest: Boolean): Frame {
        val nodes = walk(compose.onRoot(useUnmergedTree = true).fetchSemanticsNode()).toList()
        // The transcript is the tallest lazy list; the composer's field is the dock's only editable text.
        val list = nodes.filter { SemanticsActions.ScrollToIndex in it.config }.maxBy { it.boundsInRoot.height }
        val dockTop = dockTop(nodes.first { SemanticsActions.SetText in it.config }, list)
        val texts = walk(list).filter { SemanticsActions.GetTextLayoutResult in it.config }.toList()
        val inList = texts.map { it.id }.toSet()
        val outside = nodes.filter { SemanticsActions.GetTextLayoutResult in it.config && it.id !in inList && it.boundsInRoot.height > 0f }
            .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
        val layouts = texts.map { node -> ArrayList<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(it) }.firstOrNull() }
        // The reply starts with its first words (in part, while they stream): they and all below them are the live row.
        val replyTop = texts.zip(layouts).firstOrNull { (_, layout) ->
            layout?.layoutInput?.text?.text?.let { it.isNotEmpty() && (first.startsWith(it) || it.startsWith(first)) } == true
        }?.first?.positionInRoot?.y
        // Cards are numbered in the reply's order. The reply is one list item, so its cards scrolled out of view stay in
        // the tree (unclipped, with empty bounds) and the numbers don't shift.
        var cards = 0
        var afterLabel = false
        val shots = texts.zip(layouts).mapNotNull { (node, layout) ->
            val text = (layout ?: return@mapNotNull null).layoutInput.text
            // The label heads a code card; the card's code is the next text (its copy button has none).
            val kind = when {
                text.text == CODE_LABEL -> TextKind.LABEL.also { cards++ }
                afterLabel || text.getStringAnnotations(QuoteText.CODE, 0, text.length).isNotEmpty() -> TextKind.CODE
                text.getStringAnnotations(QuoteText.CELL, 0, text.length).isNotEmpty() -> TextKind.CELL
                else -> TextKind.TEXT
            }
            afterLabel = kind == TextKind.LABEL
            shot(node, text, layout, kind, if (kind == TextKind.LABEL || kind == TextKind.CODE) cards else 0, replyTop, dockTop)
        }
        val fences = reply.value.lines().count { it.startsWith("```") }.let { (it + 1) / 2 }
        return Frame(index, phase, atRest, dockTop, shots, outside, dockTop + with(compose.density) { DockFade.toPx() }, list.boundsInRoot.bottom, fences, reply.value, panel(texts, layouts))
    }

    /**
     * The live thought's panel: the outermost layout around its reasoning that doesn't also hold the thought's label, the
     * text before it. By the tree, not by position, and its top from the label's lower edge: while the panel folds, the
     * reasoning's hidden part, and what the panel reports as its place, lie above the label.
     */
    private fun panel(texts: List<SemanticsNode>, layouts: List<TextLayoutResult?>): Panel? {
        val reasoning = state.value.run.reasoning
        val at = if (reasoning.isEmpty()) -1 else layouts.indexOfFirst { it?.layoutInput?.text?.text == reasoning }
        val label = texts.getOrNull(at - 1) ?: return null
        val aroundLabel = generateSequence(label.layoutInfo) { it.parentInfo }.toSet()
        val panel = generateSequence(texts[at].layoutInfo) { it.parentInfo }.takeWhile { it !in aroundLabel }.last()
        return Panel(label.positionInRoot.y + label.size.height, panel.height.toFloat())
    }

    private fun shot(node: SemanticsNode, text: AnnotatedString, layout: TextLayoutResult, kind: TextKind, card: Int, replyTop: Float?, dockTop: Float): TextShot {
        val top = node.positionInRoot.y
        val clip = node.boundsInRoot
        return TextShot(
            id = node.id, text = text.text.take(QUOTED_CHARS), length = text.length, kind = kind, card = card, left = node.positionInRoot.x, top = top,
            height = node.size.height.toFloat(), clipTop = clip.top, clipBottom = clip.bottom, layoutHeight = layout.size.height.toFloat(),
            live = replyTop != null && top >= replyTop - TOLERANCE_PX,
            lines = if (kind == TextKind.CODE) codeLines(text, layout, top, clip.top, min(clip.bottom, dockTop)) else emptyList(),
        )
    }

    /**
     * The dock's top, fade included: the outermost layout holding the composer's text field that doesn't also hold the
     * transcript list's top.
     */
    private fun dockTop(field: SemanticsNode, list: SemanticsNode): Float {
        val dock = generateSequence(field.layoutInfo) { it.parentInfo }
            .takeWhile { it.coordinates.positionInRoot().y > list.boundsInRoot.top + TOLERANCE_PX }.last()
        return dock.coordinates.positionInRoot().y
    }

    /** The finished lines of [text] (a newline follows them) that lie between [from] and [to], with their colours. */
    private fun codeLines(text: AnnotatedString, layout: TextLayoutResult, top: Float, from: Float, to: Float): List<CodeLine> {
        val lines = ArrayList<CodeLine>()
        var start = 0
        var index = 0
        while (true) {
            val end = text.text.indexOf('\n', start).takeIf { it >= 0 } ?: break
            val line = layout.getLineForOffset(start)
            if (top + layout.getLineBottom(line) > from && top + layout.getLineTop(line) < to) {
                val colours = text.spanStyles.filter { it.item.color.isSpecified && it.start < end && it.end > start }
                    .joinToString(" ") { "${max(it.start, start) - start}-${min(it.end, end) - start}:${Integer.toHexString(it.item.color.toArgb())}" }
                lines += CodeLine(index, text.text.substring(start, end), colours)
            }
            start = end + 1
            index++
        }
        return lines
    }

    /** [node] and all below it that are on screen or scrolled out: a row the list keeps for reuse isn't placed, and still has its old position. */
    private fun walk(node: SemanticsNode): Sequence<SemanticsNode> = sequence {
        if (!node.layoutInfo.isPlaced) return@sequence
        yield(node)
        node.children.forEach { yieldAll(walk(it)) }
    }

    private companion object {
        /** Characters added each frame, in turn: about 240 a second, a fast model's pace, with a frame or two skipped. */
        val DELTAS = intArrayOf(4, 7, 3, 0, 6, 9, 2, 0, 5, 3)

        /** A pause: longer than the renderer's size animation (~300 ms), the 400 ms a long block waits, and a stream tick. */
        const val REST_FRAMES = 60
        const val QUOTED_CHARS = 60
        const val BACKGROUND_LIMIT_NS = 20_000_000_000L
    }
}
