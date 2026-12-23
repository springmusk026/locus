package dev.locus.feature.chat

import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [StreamSteadyTest]'s checks (StreamSteadyChecks.kt) on made-up frames: quiet on a steady run, and each catching its fault. */
class StreamSteadyChecksTest {
    private fun shot(id: Int, top: Float, height: Float, layout: Float = height, kind: TextKind = TextKind.TEXT, card: Int = 0, length: Int = 10, lines: List<CodeLine> = emptyList()) =
        TextShot(id, "text $id", length, kind, card, 0f, top, height, max(0f, top), min(SCREEN, top + height), layout, live = true, lines = lines)

    private fun frame(index: Int, vararg texts: TextShot, rest: Boolean = false) =
        Frame(index, "made up", rest, DOCK, texts.toList(), opaqueTop = DOCK + FADE, viewportBottom = SCREEN)

    /** A heading over a paragraph that grows a line a frame, its end kept on the dock, and a code card above that grows too. */
    private val steady = (0..3).map { i ->
        val paragraph = LINE * (i + 1)
        val code = 300 - i * LINE
        frame(
            i,
            shot(1, code - 2 * LINE, LINE),
            shot(2, code - LINE, LINE, kind = TextKind.LABEL, card = 1),
            shot(3, code, 2 * LINE, kind = TextKind.CODE, card = 1, length = 40 + i, lines = listOf(CodeLine(0, "val x = 1", "0-3:ffc678dd"))),
            shot(4, DOCK - paragraph, paragraph),
            rest = i == 0,
        )
    }

    @Test
    fun `a steady run passes every check`() {
        assertEquals(mapOf("TEXT@0" to 0f), restGaps(steady))
        listOf(
            movedDown(steady), gapsAboveDock(steady), clippedLines(steady), recolouredLines(steady), shrunkCode(steady), shrunkReply(steady),
            glides(steady), shownOutside(steady, NO_REPLY),
        ).forEach { assertEquals(emptyList(), it) }
        val card = steady.last().copy(outside = listOf("Message Locus", NO_REPLY))
        assertEquals(listOf("frame 3 (made up): '$NO_REPLY' shows, dock at 1000.0 px"), shownOutside(listOf(card), NO_REPLY))
    }

    @Test
    fun `a text moving down is caught, with its frame and distance, also when its row was swapped for another`() {
        val found = movedDown(listOf(frame(0, shot(1, 500f, LINE)), frame(1, shot(1, 512f, LINE))))
        assertTrue(found.single().startsWith("frame 1") && "12.0 px" in found.single(), found.toString())
        // The saved reply's paragraph (another node, the same words) lower than the live one's.
        val swapped = listOf(frame(0, shot(1, 500f, LINE)), frame(1, shot(9, 530f, LINE).copy(text = "text 1")))
        assertTrue("30.0 px" in movedDown(swapped).single(), movedDown(swapped).toString())
        // Words that show twice can't say which moved where.
        val twice = listOf(frame(0, shot(1, 500f, LINE), shot(2, 600f, LINE).copy(text = "text 1")), frame(1, shot(8, 530f, LINE).copy(text = "text 1"), shot(9, 630f, LINE).copy(text = "text 1")))
        assertEquals(emptyList(), movedDown(twice))
        // A node id given to other text, and a later card's label with the same words, aren't the text that was there.
        val reused = listOf(frame(0, shot(1, 500f, LINE)), frame(1, shot(1, 800f, LINE).copy(text = "other words")))
        val label = listOf(frame(0, shot(2, 100f, LINE, kind = TextKind.LABEL, card = 1)), frame(1, shot(3, 900f, LINE, kind = TextKind.LABEL, card = 2).copy(text = "text 2")))
        assertEquals(emptyList(), movedDown(reused) + movedDown(label))
    }

    @Test
    fun `a gap above the dock beyond the one at rest is caught`() {
        val frames = listOf(frame(0, shot(1, DOCK - 2 * LINE - 8, 2 * LINE), rest = true), frame(1, shot(1, DOCK - 2 * LINE - 38, 2 * LINE)))
        assertEquals(mapOf("TEXT@0" to 8f), restGaps(frames))
        val found = gapsAboveDock(frames)
        assertTrue(found.single().startsWith("frame 1") && "30.0 px more than at rest" in found.single(), found.toString())
        // A card that has just opened below the paragraph, behind the dock: the reply reaches the dock.
        assertEquals(emptyList(), gapsAboveDock(frames.take(1) + frame(1, shot(1, DOCK - 2 * LINE - 38, 2 * LINE), shot(2, DOCK + 4, LINE, kind = TextKind.LABEL, card = 1))))
        // A fence that has opened before its card is drawn.
        assertEquals(emptyList(), gapsAboveDock(frames.take(1) + frames[1].copy(fences = 1)))
        // Cells under different columns share one gap at rest.
        val cells = listOf(frame(0, shot(1, DOCK - LINE - 40, LINE, kind = TextKind.CELL).copy(left = 64f), rest = true), frame(1, shot(2, DOCK - LINE - 40, LINE, kind = TextKind.CELL).copy(left = 589f)))
        assertEquals(emptyList(), gapsAboveDock(cells))
    }

    @Test
    fun `a line cut short in view or in the dock's fade is caught, one cut behind the opaque dock or by the viewport's edge isn't`() {
        val found = clippedLines(
            listOf(
                // Laid out two lines tall, shown one: cut in view, then at the dock's top, where its fade would show the rest.
                frame(0, shot(1, 500f, LINE, layout = 2 * LINE)),
                frame(1, shot(1, DOCK - LINE, LINE, layout = 2 * LINE)),
                frame(2, shot(1, DOCK + FADE - LINE, LINE, layout = 2 * LINE)),
                frame(3, shot(1, SCREEN - LINE, 2 * LINE)),
            ),
        )
        assertEquals(2, found.size, found.toString())
        assertTrue(found[0].startsWith("frame 0") && "laid out 80.0 px tall, shown 40.0 px" in found[0] && found[1].startsWith("frame 1"), found.toString())
    }

    @Test
    fun `a line of code shown plain and then coloured is caught, and so is back and forth`() {
        fun code(index: Int, colours: String) = frame(index, shot(1, 500f, 2 * LINE, kind = TextKind.CODE, card = 1, lines = listOf(CodeLine(0, "val x = 1", colours))))
        val found = recolouredLines(listOf(code(0, ""), code(1, "0-3:ffc678dd"), code(2, "0-3:ffc678dd"), code(3, ""), code(4, "0-3:ffc678dd")))
        assertEquals(3, found.size, found.toString())
        assertTrue("frame 1" in found[0] && "plain, then coloured" in found[0] && "coloured, then plain" in found[1], found.toString())
        // A block over 4,000 characters colours its new lines once appends pause: one change, plain to coloured, is fine.
        fun long(index: Int, colours: String) = frame(index, shot(1, 500f, 2 * LINE, kind = TextKind.CODE, card = 3, length = 4_200, lines = listOf(CodeLine(0, "val x = 1", colours))))
        assertEquals(emptyList(), recolouredLines(listOf(long(0, ""), long(1, ""), long(2, "0-3:ffc678dd"))))
        val back = recolouredLines(listOf(long(0, ""), long(1, "0-3:ffc678dd"), long(2, ""), long(3, "0-3:ffc678dd"), long(4, "0-3:ff000000")))
        assertEquals(3, back.size, back.toString())
        assertTrue("frame 2" in back[0] && "coloured, then plain" in back[0] && "colours changed" in back[2], back.toString())
        // Under 4,000 characters, plain then coloured is a fault.
        assertEquals(1, recolouredLines(listOf(code(0, ""), code(1, "0-3:ffc678dd"))).size)
    }

    @Test
    fun `a code card emptied for a frame is caught`() {
        fun card(index: Int, length: Int) = frame(index, shot(1, 500f, LINE, kind = TextKind.LABEL, card = 1), shot(2, 540f, LINE, kind = TextKind.CODE, card = 1, length = length))
        val found = shrunkCode(listOf(card(0, 800), card(1, 0), card(2, 812)))
        assertEquals(listOf("frame 1 (made up): block 1 shows 0 chars of code, 800 the frame before"), found)
    }

    @Test
    fun `a reply that gets shorter is caught`() {
        val found = shrunkReply(listOf(frame(0, shot(1, 100f, LINE), shot(2, 200f, 400f)), frame(1, shot(1, 100f, LINE), shot(2, 200f, 100f))))
        assertTrue(found.single().startsWith("frame 1") && "300.0 px shorter" in found.single(), found.toString())
    }

    @Test
    fun `a glide over two frames and an end behind the dock for two frames are caught, one frame of either isn't`() {
        val glide = listOf(400f, 410f, 420f).mapIndexed { i, top -> frame(i, shot(1, top, LINE), shot(2, DOCK - LINE, LINE), rest = i == 0) }
        assertTrue(glides(glide).single().startsWith("frame 2"), glides(glide).toString())
        assertEquals(emptyList(), glides(glide.take(2)))
        // The paragraph's last line lies behind the dock: the list hasn't caught up with it.
        val behind = (0..3).map { i -> frame(i, shot(1, DOCK - 2 * LINE, 2 * LINE, layout = if (i in 1..2) 3 * LINE else 2 * LINE), rest = i == 0) }
        assertTrue(glides(behind).single().startsWith("frame 2") && "40.0 px behind the dock for 2 frames" in glides(behind).single(), glides(behind).toString())
        assertEquals(emptyList(), glides(behind.take(2)))
    }

    @Test
    fun `a run too short to show anything is called out`() {
        val found = vacuity(steady)
        listOf("only 4 frames", "less than 3 screens", "no table in view", "code blocks of [43]", "only 1 coloured lines", "rests measured only for [TEXT]")
            .forEach { expected -> assertTrue(found.any { expected in it }, "$expected in $found") }
    }

    private companion object {
        const val LINE = 40f
        const val DOCK = 1_000f
        const val SCREEN = 1_200f
        const val FADE = 32f
    }
}
