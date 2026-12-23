package dev.locus.feature.chat

import androidx.compose.ui.test.junit4.createEmptyComposeRule
import dev.locus.core.data.agent.RunState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertTrue

/**
 * A reply streaming into the real chat screen stays steady, frame by frame, while the reader follows its end, and
 * stays steady when the run ends and the saved reply takes the live one's place. Each test is one check
 * (StreamSteadyChecks.kt) over recorded runs ([SteadyStream]), each run recorded once for all tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StreamSteadyTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun `content never moves back down`() {
        val found = movedDown(recording(STREAM).stream)
        assertTrue(found.isEmpty(), report("Moved back down", found))
    }

    @Test
    fun `no gap opens between the end of the reply and the dock`() {
        val frames = recording(STREAM).stream
        val found = gapsAboveDock(frames)
        assertTrue(found.isEmpty(), report("Gap above the dock (at rest: ${restGaps(frames)})", found))
    }

    @Test
    fun `no line is cut short while it is written`() {
        val found = clippedLines(recording(STREAM).stream)
        assertTrue(found.isEmpty(), report("Cut short", found))
    }

    @Test
    fun `a finished line of code keeps its colours`() {
        val found = recolouredLines(recording(STREAM).stream)
        assertTrue(found.isEmpty(), report("Changed colour", found))
    }

    @Test
    fun `a code card never shows less code than the frame before`() {
        val found = shrunkCode(recording(STREAM).stream)
        assertTrue(found.isEmpty(), report("Less code", found))
    }

    @Test
    fun `the reply never gets shorter while its text grows`() {
        val found = shrunkReply(recording(STREAM).stream)
        assertTrue(found.isEmpty(), report("Reply got shorter", found))
    }

    @Test
    fun `the live row doesn't glide and keeps up with the end`() {
        val found = glides(recording(STREAM).stream)
        assertTrue(found.isEmpty(), report("Glided or fell behind", found))
    }

    @Test
    fun `no 'No reply' card while the saved reply is on its way`() {
        val found = listOf(ENDED, INTERRUPTED).flatMap { run -> shownOutside(recording(run).end, NO_REPLY).map { "$run: $it" } }
        assertTrue(found.isEmpty(), report("No reply card", found))
    }

    @Test
    fun `nothing moves back down and no gap opens when the saved reply takes the live one's place`() {
        val found = listOf(STREAM, ENDED, INTERRUPTED).flatMap { run ->
            val end = recording(run).end
            (movedDown(end) + gapsAboveDock(end)).map { "$run: $it" }
        }
        assertTrue(found.isEmpty(), report("At the reply's end (at rest: ${restGaps(recording(STREAM).end)})", found))
    }

    /**
     * [run], recorded by whichever test needs it first, and checked to have shown what the checks need. [STREAM] ends
     * the plain way: the saved reply and the run's end in one state. The others end as the screen can see it, the run
     * state first (the transcript comes later, from its own flow), for [BETWEEN] frames: [ENDED] as the runner leaves a
     * finished run, [INTERRUPTED] with the run marked interrupted.
     */
    private fun recording(run: String): Recording = recorded.getOrPut(run) {
        when (run) {
            STREAM -> SteadyStream(compose).record(SCRIPT) { end() }
            ENDED -> SteadyStream(compose).record(SHORT_SCRIPT, QUICK) { end(BETWEEN, RunState()) }
            else -> SteadyStream(compose).record(SHORT_SCRIPT, QUICK) { end(BETWEEN, RunState(interrupted = true)) }
        }
    }.also { recording ->
        val vacuous = if (run == STREAM) vacuity(recording.stream) else emptyList()
        // Before it ended, the reply's start had scrolled out of view: the list was following its end.
        val followed = recording.end.first().live.firstOrNull()?.let { !it.visible } == true
        assertTrue(vacuous.isEmpty() && followed, "The run $run didn't show what the checks need:\n" + (vacuous + "followed: $followed").joinToString("\n"))
    }

    private companion object {
        val recorded = HashMap<String, Recording>()
        const val STREAM = "stream"
        const val ENDED = "ended"
        const val INTERRUPTED = "interrupted"

        /** Frames between the run's end and the saved reply: 192 ms. */
        const val BETWEEN = 12

        /** The short reply comes in big pieces: those runs look at its end only. */
        val QUICK = intArrayOf(80)
    }
}
