package dev.locus.feature.chat

import androidx.compose.ui.test.junit4.createEmptyComposeRule
import dev.locus.core.data.agent.RunState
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
 * A brief reply, so the messages before it stay in view while it's written and when it ends: they move with the reply,
 * as one, and none glides after it. [StreamSteadyTest]'s replies are long, so there the earlier messages are gone by the end.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StreamSteadyEndTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun `earlier messages stay together while a brief reply is written`() = steady(BRIEF_END) { it.stream }

    @Test
    fun `earlier messages stay together when the saved reply and the run's end come at once`() = steady(BRIEF_END) { it.end }

    @Test
    fun `earlier messages stay together when the run ends before the saved reply is there`() = steady(BRIEF_BETWEEN) { it.end }

    @Test
    fun `a message that glides after the others is caught`() {
        fun shot(id: Int, top: Float) = TextShot(id, "text $id", 10, TextKind.TEXT, top = top, height = 40f, clipTop = top, clipBottom = top + 40f, layoutHeight = 40f, live = false)
        fun frame(index: Int, vararg texts: TextShot) = Frame(index, "made up", false, 1_000f, texts.toList())
        assertEquals(emptyList(), movedApart(listOf(frame(0, shot(1, 300f), shot(2, 400f)), frame(1, shot(1, 260f), shot(2, 360f)))))
        val found = movedApart(listOf(frame(0, shot(1, 300f), shot(2, 400f)), frame(1, shot(1, 288f), shot(2, 360f))))
        assertTrue("28.0 px" in found.single(), found.toString())
    }

    private fun steady(ending: String, part: (Recording) -> List<Frame>) {
        val recording = recorded.getOrPut(ending) {
            SteadyStream(compose).record(BRIEF) { if (ending == BRIEF_END) end(actions = true) else end(BETWEEN, RunState(), actions = true) }
        }
        val seen = recording.end.minOf { frame -> frame.texts.count { !it.live && it.visible } }
        assertTrue(seen >= 2, "Only $seen earlier texts in view at the end")
        val frames = part(recording)
        val found = movedApart(frames) + movedDown(frames)
        assertTrue(found.isEmpty(), report("Earlier messages at $ending", found))
    }

    private companion object {
        val recorded = HashMap<String, Recording>()
        const val BRIEF_END = "a plain end"
        const val BRIEF_BETWEEN = "an end before the saved reply"
        const val BETWEEN = 12
        val BRIEF = listOf(
            Segment("brief", "## $FIRST_HEADING\n\nThe cart call goes out before the session is ready. Waiting for the session first fixes it.", rests = true),
        )
    }
}

/**
 * Earlier messages move as one: between two frames, every text above the reply that both show moves by the same distance,
 * but for what a folding thought between them lost ([foldedAbove]).
 */
internal fun movedApart(frames: List<Frame>): List<String> = frames.zipWithNext().mapNotNull { (before, after) ->
    val folded = foldedAbove(before, after, tallestPanel(frames))
    val tops = before.texts.filter { it.visible && !it.live }.associateBy { it.id }
    val moves = after.texts.filter { it.visible && !it.live }.mapNotNull { now -> tops[now.id]?.takeIf { it.text == now.text }?.let { now to now.top - it.top - folded(it) } }
    val least = moves.minByOrNull { it.second } ?: return@mapNotNull null
    val most = moves.maxBy { it.second }
    val apart = abs(most.second - least.second)
    if (apart <= TOLERANCE_PX) return@mapNotNull null
    "frame ${after.index} (${after.phase}): ${"%.1f".format(apart)} px apart: '${least.first.text.take(24)}' moved ${least.second}, '${most.first.text.take(24)}' ${most.second}"
}
