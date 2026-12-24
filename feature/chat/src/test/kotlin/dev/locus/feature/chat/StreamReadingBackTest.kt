package dev.locus.feature.chat

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performTouchInput
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The reader drags back up while a reply streams: what they read stays exactly where it is, frame by frame, while
 * paragraphs, a list, a table and code arrive below it, and when the saved reply takes the live one's place (#872).
 * In the reply being written, at its start and at its table and code, and in the messages before it. [StreamSteadyTest] is the same while the list
 * follows the end.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StreamReadingBackTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun `the start of the reply doesn't move while the reader is at it`() =
        staysPut(after = "list", drags = 1, comes = listOf("|---", "```")) { it.live }

    @Test
    fun `the reply's table and code don't move while the reader is at them`() =
        staysPut(after = "short code end", drags = 1, comes = listOf("```")) { it.live.filter { text -> text.kind == TextKind.CELL || text.kind == TextKind.CODE } }

    @Test
    fun `earlier messages don't move while the reader is at them`() =
        staysPut(after = "list", drags = 3, comes = listOf("|---", "```")) { it.texts.filter { text -> !text.live } }

    @Test
    fun `text that moves either way or goes from view is caught`() {
        fun frame(index: Int, vararg tops: Pair<Int, Float>) = Frame(
            index, "made up", false, 1_000f,
            tops.map { (id, top) -> TextShot(id, "text $id", 10, TextKind.TEXT, top = top, height = 40f, clipTop = top, clipBottom = top + 40f, layoutHeight = 40f, live = false) },
        )
        val still = frame(0, 1 to 300f, 2 to 400f)
        assertEquals(emptyList(), movedWhileRead(listOf(still, frame(1, 1 to 300f, 2 to 400f, 3 to 500f))))
        assertTrue("-20.0 px" in movedWhileRead(listOf(still, frame(1, 1 to 300f, 2 to 380f))).single())
        assertTrue("20.0 px" in movedWhileRead(listOf(still, frame(1, 1 to 320f, 2 to 420f))).single())
        assertTrue("gone" in movedWhileRead(listOf(still, frame(1, 1 to 300f))).single())
    }

    /** Streams [SCRIPT] with [drags] back up once the part called [after] has come. [read]: what the reader is at then; [comes]: what must still come. */
    private fun staysPut(after: String, drags: Int, comes: List<String>, read: (Frame) -> List<TextShot>) {
        val at = SCRIPT.indexOfFirst { it.phase == after } + 1
        val next = SCRIPT[at]
        val script = SCRIPT.take(at) + Segment(next.phase, next.text, next.rests, before = { repeat(drags) { dragBack() } }) + SCRIPT.drop(at + 1)
        val recording = SteadyStream(compose).record(script) { end(actions = true) }
        val from = recording.stream.indexOfFirst { it.phase == next.phase }
        val frames = recording.stream.drop(from) + recording.end.drop(1)
        val found = movedWhileRead(frames)
        assertTrue(found.isEmpty(), report("Moved while being read", found))
        val seen = read(frames.first()).count { it.visible }
        assertTrue(seen >= MIN_READ, "Only $seen texts of what the reader should be at in view")
        val came = recording.stream.last().streamed.removePrefix(recording.stream[from - 1].streamed)
        assertTrue(came.length > MIN_CAME && comes.all { it in came }, "Only ${came.length} characters came while reading")
    }

    private companion object {
        const val MIN_READ = 3
        const val MIN_CAME = 3_000
    }
}

/** One drag that moves the transcript down by half its height, held still before the finger lifts so the list doesn't fling. */
private fun ComposeTestRule.dragBack() {
    val lists = onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
    val heights = lists.fetchSemanticsNodes().map { it.boundsInRoot.height }
    lists[heights.indexOf(heights.max())].performTouchInput {
        down(Offset(centerX, height * DRAG_FROM))
        repeat(DRAG_STEPS) { moveBy(Offset(0f, height * DRAG_SHARE / DRAG_STEPS)) }
        repeat(DRAG_STEPS) { moveBy(Offset.Zero) }
        up()
    }
}

private const val DRAG_FROM = 0.2f
private const val DRAG_SHARE = 0.5f
private const val DRAG_STEPS = 10

/**
 * Text being read stays where it is: a text in view in one frame is in view in the next, at the same place. The same
 * text is the same node, or, where a row was swapped for another (the saved reply for the live one), the same words.
 */
internal fun movedWhileRead(frames: List<Frame>): List<String> = frames.zipWithNext().mapNotNull { (before, after) ->
    val ids = after.texts.filter { it.visible }.associateBy { it.id }
    val worst = before.texts.filter { it.visible && it.top < before.dockTop - TOLERANCE_PX }.map { was ->
        val now = ids[was.id]?.takeIf { was.continuesIn(it) }
            ?: after.texts.filter { it.visible && it.text == was.text && it.card == was.card }.minByOrNull { abs(it.top - was.top) }
        was to now?.let { it.top - was.top }
    }.maxByOrNull { (_, moved) -> moved?.let(::abs) ?: Float.MAX_VALUE } ?: return@mapNotNull null
    val (text, moved) = worst
    if (moved != null && abs(moved) <= TOLERANCE_PX) return@mapNotNull null
    "frame ${after.index} (${after.phase}): '${text.text.take(32)}' " + if (moved == null) "is gone" else "moved %.1f px".format(moved)
}
