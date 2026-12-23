package dev.locus.feature.chat

import android.content.Context
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.agent.RunState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The start of a reply in the real chat screen, frame by frame ([steadyStart]): the "Thinking" line gives way to the
 * reply's first text in one frame, for each way a reply can open, after a thought, and when a reply starts over.
 * The text streams a character or two a frame, so each step of an opening ("#", "```kot", "- ") gets frames of its own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StreamStartTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun `a reply that opens with a heading takes the line's place in one frame`() = start(FIRST_HEADING, "## ", listOf(Segment("reply", HEADING)))

    @Test
    fun `a reply that opens with a paragraph takes the line's place in one frame`() = start(PARAGRAPH_WORDS, "", listOf(Segment("reply", PARAGRAPH)))

    @Test
    fun `a reply that opens with a code block keeps the line until its card shows`() = start(CODE_LABEL, "```kotlin\n", listOf(Segment("reply", CODE)))

    @Test
    fun `a reply that opens with a list keeps the line until its first item shows`() = start(ITEM_WORDS, "- ", listOf(Segment("reply", LIST)))

    @Test
    fun `a reply that comes with the thought's end takes the thinking label's place in one frame`() =
        start(FIRST_HEADING, "## ", listOf(Segment("reply", HEADING, run = THOUGHT)), run = THINKING)

    @Test
    fun `a reply that comes a while after the thought's end takes the line's place in one frame`() =
        start(FIRST_HEADING, "## ", listOf(Segment("thought ended", "", rests = true, run = THOUGHT), Segment("reply", HEADING)), run = THINKING)

    @Test
    fun `a reply that starts over shows its new text in the same frame`() =
        start(PARAGRAPH_WORDS, "", listOf(Segment("first try", "$PARAGRAPH_WORDS first.", rests = true), Segment("retry", PARAGRAPH, restarts = true)))

    @Test
    fun `a frame with neither the line nor the reply, or with both, is caught`() {
        fun shot(id: Int, text: String, live: Boolean) = TextShot(id, text, text.length, TextKind.TEXT, top = 0f, height = 40f, clipTop = 0f, clipBottom = 40f, layoutHeight = 40f, live = live)
        fun frame(index: Int, vararg texts: TextShot) = Frame(index, "made up", false, 1_000f, texts.toList(), streamed = "```")
        val frames = listOf(frame(0, shot(1, "Earlier", false), shot(2, "Thinking", false)), frame(1, shot(1, "Earlier", false)), frame(2, shot(2, "Thinking", true), shot(3, "Why", true)))
        val found = statusOrReply(frames) { it == "Thinking" }
        assertEquals(2, found.size, found.toString())
        assertTrue("frame 1" in found[0] && "neither" in found[0] && "frame 2" in found[1] && "both" in found[1], found.toString())
        assertTrue(steadyStart(frames, "```kotlin\n") { it == "Thinking" }.any { "frame 1" in it && "no status line" in it })
    }

    @Test
    fun `above a folding thought the texts may come down by what it lost and no further, and not all at once`() {
        fun shot(id: Int, top: Float) = TextShot(id, "text $id", 6, TextKind.TEXT, top = top, height = 40f, clipTop = top, clipBottom = top + 40f, layoutHeight = 40f, live = false)
        fun frame(index: Int, above: Float, below: Float, panel: Float) =
            Frame(index, "made up", false, 1_000f, listOf(shot(1, above), shot(2, below)), panel = Panel(below - panel, panel).takeIf { panel > 0 })
        fun found(vararg frames: Frame) = movedDown(frames.toList()) + movedApart(frames.toList())
        assertEquals(emptyList(), found(frame(0, 300f, 500f, 100f), frame(1, 316f, 500f, 84f), frame(2, 276f, 440f, 64f)))
        val further = found(frame(0, 300f, 500f, 100f), frame(1, 325f, 500f, 84f))
        assertTrue(further.size == 2 && "25.0 px" in further[0] && "9.0 px apart" in further[1], further.toString())
        assertEquals(1, movedDown(listOf(frame(0, 300f, 500f, 100f), frame(1, 316f, 516f, 84f))).size, "The text below the thought moved down")
        assertEquals(2, found(frame(0, 300f, 500f, 100f), frame(1, 400f, 500f, 0f)).size, "The whole thought went in one frame")
    }

    /** Streams [segments] after a rest on the line alone, from a run in [run], and checks the reply's start. */
    private fun start(first: String, opening: String, segments: List<Segment>, run: RunState = RunState(running = true)) {
        val frames = SteadyStream(compose, first, run).record(listOf(Segment("before the reply", "", rests = true)) + segments, SLOW) {}.stream
        val context = ApplicationProvider.getApplicationContext<Context>()
        val line = context.getString(R.string.chat_screen_thinking)
        // While the model thinks, its thought's label says so in the line's place ("The thinking block already says it").
        val label = context.getString(R.string.chat_thought_thinking, 0).substringBefore('0')
        val isStatus = { text: String -> text == line || text.startsWith(label) }
        val vacuous = startVacuity(frames, opening, isStatus)
        assertTrue(vacuous.isEmpty(), "The run didn't show what the checks need:\n" + vacuous.joinToString("\n"))
        val found = steadyStart(frames, opening, isStatus)
        assertTrue(found.isEmpty(), report("The reply's start", found))
    }

    private companion object {
        /** A character or two a frame, with a pause. */
        val SLOW = intArrayOf(1, 1, 2, 0, 3, 1, 2)
        const val PARAGRAPH_WORDS = "The cart call goes out"
        const val ITEM_WORDS = "Wait for the session"
        const val HEADING = "## $FIRST_HEADING\n\nThe cart call goes out before the session is ready."
        const val PARAGRAPH = "$PARAGRAPH_WORDS before the session is ready, so the test waits for it."
        const val CODE = "```kotlin\nval session = gate.session()\n```\n\nThe test waits for the session."
        const val LIST = "- $ITEM_WORDS before the cart call\n- Retry once\n\nThat's all."
        val THINKING = RunState(running = true, thinkingSince = System.currentTimeMillis() - 3_000, reasoning = "The cart and the session race on the build box.")
        val THOUGHT = THINKING.copy(thoughtMs = 3_000)
    }
}
