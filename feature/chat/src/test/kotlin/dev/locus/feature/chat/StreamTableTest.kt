package dev.locus.feature.chat

import androidx.compose.ui.test.junit4.createEmptyComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertTrue

/**
 * Tables streaming into the real chat: their columns are as wide as what they hold needs, so they move as it comes. They
 * may only do so when a cell is finished or while the first row is written, a few times in all, and no text in the chat
 * may move back down, while the table is written or after ([SteadyStream], StreamSteadyChecks.kt).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StreamTableTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun `a table with short and long columns`() = steady(TableSamples.ANIMALS)

    @Test fun `two columns`() = steady(TableSamples.TWO)

    @Test fun `short columns`() = steady(TableSamples.SHORT)

    @Test fun `six columns`() = steady(TableSamples.SIX)

    @Test fun `the longest column first`() = steady(TableSamples.LONG_FIRST)

    @Test fun `long columns beside each other`() = steady(TableSamples.LONG_BOTH)

    @Test fun `rows longer than those before`() = steady(TableSamples.GROWING)

    private fun steady(table: String) {
        val script = listOf(
            Segment("before", "## $FIRST_HEADING\n\nThe table says how it stands:\n\n", rests = true),
            Segment("table", table, rests = true),
            Segment("after", "\nThat's all of it, and nothing else has to change for now.", rests = true),
        )
        val recording = SteadyStream(compose).record(script) { end() }
        // From the frame the table is one: before, its header is a paragraph, which can be taller than the header's row.
        val stream = recording.stream.let { all -> all.drop(all.indexOfFirst { frame -> frame.live.any { it.kind == TextKind.CELL } }) }
        val found = movedDown(stream) + clippedLines(stream) + glides(stream) + movedDown(recording.end)
        assertTrue(found.isEmpty(), report("Unsteady", found))
        val moves = columnMoves(stream)
        val columns = table.lineSequence().first().count { it == '|' } - 1
        val rows = table.trim().lines().size - 2
        assertTrue(moves.size <= 2 * columns + rows, "Columns moved ${moves.size} times:\n" + moves.joinToString("\n"))
        val wrong = moves.filterNot { it.allowed }
        assertTrue(wrong.isEmpty(), "Columns moved while a cell under the first row was written:\n" + wrong.joinToString("\n"))
    }

    private data class Move(val frame: Int, val lefts: List<Float>, val now: List<Float>, val allowed: Boolean)

    /** The frames where a header cell stood elsewhere sideways than the frame before, and whether a cell had ended just before or the first row was under way. */
    private fun columnMoves(frames: List<Frame>): List<Move> {
        fun header(frame: Frame) = frame.live.filter { it.kind == TextKind.CELL }.let { cells -> cells.filter { it.top == cells.first().top } }.map { it.left }
        return frames.withIndex().zipWithNext().mapNotNull { (a, b) ->
            val was = header(a.value)
            val now = header(b.value)
            if (was.isEmpty() || now.size != was.size || now == was) return@mapNotNull null
            // The stream's text reaches the screen within a tick (48 ms) or two, about 6 frames.
            val lately = b.value.streamed.removePrefix(frames[maxOf(0, b.index - 8)].streamed)
            Move(b.index, was, now, '|' in lately || b.value.streamed.substringAfter("---|\n", "").count { it == '\n' } == 0)
        }
    }
}
