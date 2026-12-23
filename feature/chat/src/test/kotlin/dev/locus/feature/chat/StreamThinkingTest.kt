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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A reply with thinking, in a chat longer than the screen: the reasoning streams with the live thought open, the
 * thought folds as the answer starts, and at the end the saved turn (its folded Thought row, the answer, the row
 * under it) takes the live one's place, after the run's state was cleared or with it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StreamThinkingTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun `as a thought folds under the answer's start, the transcript comes down with it and no further`() {
        val frames = recording(AT_ONCE).stream.dropWhile { it.phase != ANSWER }
        assertTrue(tallestPanel(frames) >= MIN_PANEL_PX, "The thought is open at only ${tallestPanel(frames)} px")
        assertNull(frames.last().panel, "The thought doesn't fold")
        steady(frames, "At the answer's start")
    }

    @Test
    fun `the saved turn takes the live one's place when the run's state is cleared first`() = steady(recording(BETWEEN).end, "At the end")

    @Test
    fun `the saved turn takes the live one's place when it comes with the run's end`() = steady(recording(AT_ONCE).end, "At the end")

    private fun steady(frames: List<Frame>, at: String) {
        val seen = frames.minOf { frame -> frame.texts.count { !it.live && it.visible } }
        assertTrue(seen >= 2, "Only $seen earlier texts in view")
        // The held live header and the saved Thought row say the same words: never both at once.
        val label = ApplicationProvider.getApplicationContext<Context>().getString(R.string.chat_thought_seconds, (THOUGHT_MS / 1_000).toInt())
        val twice = frames.filter { frame -> frame.texts.count { it.visible && it.text == label } > 1 }.map { "frame ${it.index} (${it.phase}): '$label' shows twice" }
        val found = movedDown(frames) + gapsAboveDock(frames) + movedApart(frames) + twice
        assertTrue(found.isEmpty(), report("$at (at rest: ${restGaps(frames)})", found))
    }

    /** The run ended [ending], recorded once for the tests that look at it. */
    private fun recording(ending: String): Recording = recorded.getOrPut(ending) {
        val thought = ChatItem.Thought("t3", REASONING, THOUGHT_MS, inSteps = false)
        SteadyStream(compose, run = THINKING).record(SCRIPT, QUICK) {
            if (ending == BETWEEN) end(FRAMES_BETWEEN, actions = true, thought = thought) else end(actions = true, thought = thought)
        }
    }

    private companion object {
        val recorded = HashMap<String, Recording>()
        const val BETWEEN = "the run's state cleared first"
        const val AT_ONCE = "all at once"
        const val ANSWER = "answer"
        const val FRAMES_BETWEEN = 4
        /** Three lines or more, at 2 px a dp. */
        const val MIN_PANEL_PX = 90f
        const val THOUGHT_MS = 3_000L
        val QUICK = intArrayOf(9, 14, 6, 0, 12)
        const val REASONING = "The cart call and the session race on the build box. The session usually wins on a laptop, " +
            "so the tests pass there; on the build box the cart goes first and gets an empty session back."
        val THINKING = RunState(running = true, thinkingSince = System.currentTimeMillis() - THOUGHT_MS)
        val SCRIPT = listOf(
            Segment("before the reasoning", "", rests = true),
            Segment("reasoning", REASONING, rests = true, reasons = true),
            Segment(ANSWER, "## $FIRST_HEADING\n\nThe cart call goes out before the session is ready. Waiting for the session first fixes it.", rests = true, run = THINKING.copy(thoughtMs = THOUGHT_MS, reasoning = REASONING)),
        )
    }
}
