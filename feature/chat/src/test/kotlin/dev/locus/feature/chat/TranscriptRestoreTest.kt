package dev.locus.feature.chat

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import dev.locus.core.screenshot.Step
import dev.locus.core.screenshot.recreateAfter
import dev.locus.core.screenshot.screenAfter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The transcript keeps the reader's place through a rotation, a fold, a window resize or process death (Tier 3's
 * T-Config_State), and a mouse wheel or a trackpad scrolls it up without the list pulling back to the end
 * (T-Mouse_Trackpad_Basic), while a wheel over the composer or a sideways scroll leaves following alone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TranscriptRestoreTest {
    private val rows = mutableStateOf((1..60).map { "Row $it" })
    private lateinit var list: LazyListState
    private lateinit var follower: TranscriptFollower
    private lateinit var scope: CoroutineScope
    private lateinit var view: View

    /** How many times the screen has been created; after the first, [loadsLate] makes its rows arrive a moment later. */
    private var creations = 0

    /**
     * The transcript in the chat's frame, with a composer over its bottom 100dp as the dock is. With [loadsLate], a
     * recreated screen starts with no rows, as one does after process death until the chat loads.
     */
    private fun transcript(loadsLate: Boolean = false, arrivedMeanwhile: Int = 0) = @Composable {
        val generation = remember { ++creations }
        var loaded by remember { mutableStateOf(!loadsLate || generation == 1) }
        LaunchedEffect(Unit) {
            if (!loaded) {
                // A few frames later, as a chat's rows come from the database (frames, not delay: delay runs on real time here).
                repeat(LOAD_FRAMES) { withFrameNanos { } }
                loaded = true
            }
        }
        // [arrivedMeanwhile] rows came while the screen was away (another screen on top, then back): the restored screen has them.
        val all = if (generation > 1) rows.value + (1..arrivedMeanwhile).map { "Reply $it" } else rows.value
        val shown = if (loaded) all else emptyList()
        list = rememberLazyListState()
        scope = rememberCoroutineScope()
        view = LocalView.current
        follower = rememberTranscriptFollower(
            list = list,
            ready = shown.isNotEmpty(),
            contentVersion = shown.size,
            streamLength = { 0 },
            lastUserKey = if (loaded) "u1" else null,
        )
        Box(Modifier.height(400.dp)) {
            ChatTranscriptList(list, shown, key = { it }, contentType = { null }, top = 0.dp, bottom = 100.dp, follower = follower) {
                Text(it, Modifier.fillMaxWidth().height(48.dp))
            }
            Surface(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(100.dp)) { Text("Message Locus") }
        }
    }

    private val readFurtherUp = Step.Act { scope.launch { list.scrollToItem(3); follower.onUserScrollSettled() } }

    @Test
    fun `reading further up keeps its place through recreation`() {
        recreateAfter(listOf(readFurtherUp), transcript())
        // The recreated screen's list: still where the reader was, not back at the end, and nothing new is offered.
        assertEquals(3, list.firstVisibleItemIndex)
        assertFalse(follower.following)
        assertFalse(follower.hasUnseen, "jump to latest with nothing new")
    }

    @Test
    fun `reading further up, it doesn't follow when the rows load late after process death`() {
        recreateAfter(listOf(readFurtherUp), transcript(loadsLate = true))
        assertTrue(rows.value.isNotEmpty() && list.layoutInfo.totalItemsCount > 0, "the rows loaded")
        assertFalse(follower.following)
        assertFalse(follower.hasUnseen, "jump to latest with nothing new")
    }

    @Test
    fun `reading further up, rows that arrived while away are news after the restore`() {
        recreateAfter(listOf(readFurtherUp), transcript(arrivedMeanwhile = 2))
        assertFalse(follower.following)
        assertTrue(follower.hasUnseen, "jump to latest for the reply that came meanwhile")
    }

    @Test
    fun `at the end it still follows after recreation`() {
        recreateAfter(emptyList(), transcript())
        assertEquals(rows.value.size - 1, list.layoutInfo.visibleItemsInfo.last().index)
        assertTrue(follower.following)
    }

    @Test
    fun `a mouse wheel scrolls the transcript up and it stays there`() {
        screenAfter(listOf(Step.Act { repeat(WHEEL_TICKS) { wheel(y = 100f, vertical = 1f) } }), transcript())
        assertTrue(list.layoutInfo.visibleItemsInfo.last().index < rows.value.size - 1, "the end is out of view")
        assertFalse(follower.following)
    }

    @Test
    fun `a wheel over the composer while the reply grows keeps following`() {
        screenAfter(listOf(Step.Act { wheel(y = COMPOSER_Y, vertical = 1f); grow() }), transcript())
        assertTrue(follower.following)
        assertEquals(rows.value.size - 1, list.layoutInfo.visibleItemsInfo.last().index)
    }

    @Test
    fun `a sideways scroll over the transcript while the reply grows keeps following`() {
        screenAfter(listOf(Step.Act { wheel(y = 100f, horizontal = 1f); grow() }), transcript())
        assertTrue(follower.following)
        assertEquals(rows.value.size - 1, list.layoutInfo.visibleItemsInfo.last().index)
    }

    /** More than [dev.locus.core.designsystem.ChatSizes.followSlack] arrives at the end, as a streamed reply does. */
    private fun grow() {
        rows.value = rows.value + (1..5).map { "New $it" }
    }

    /** One notch of a mouse wheel at [y] (1 is away from the user, towards the start), or a sideways one. */
    private fun wheel(y: Float, vertical: Float = 0f, horizontal: Float = 0f) {
        val now = SystemClock.uptimeMillis()
        val properties = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply {
                x = 50f
                this.y = y
                setAxisValue(MotionEvent.AXIS_VSCROLL, vertical)
                setAxisValue(MotionEvent.AXIS_HSCROLL, horizontal)
            },
        )
        val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1, properties, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        view.dispatchGenericMotionEvent(event)
        event.recycle()
    }

    private companion object {
        const val WHEEL_TICKS = 5
        const val LOAD_FRAMES = 3

        /** Inside the composer: the bottom 100 of the transcript's 400 (mdpi, so dp are px). */
        const val COMPOSER_Y = 360f
    }
}
