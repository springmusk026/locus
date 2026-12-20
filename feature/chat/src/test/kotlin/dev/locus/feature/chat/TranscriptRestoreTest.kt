package dev.locus.feature.chat

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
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
 * The transcript keeps the reader's place through a rotation, a fold or a window resize (Tier 3's T-Config_State),
 * and a mouse wheel or a trackpad scrolls it up without the list pulling back to the end (T-Mouse_Trackpad_Basic).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TranscriptRestoreTest {
    private val rows = (1..60).map { "Row $it" }
    private lateinit var list: LazyListState
    private lateinit var follower: TranscriptFollower
    private lateinit var scope: CoroutineScope
    private lateinit var view: View

    private fun transcript() = @Composable {
        list = rememberLazyListState()
        scope = rememberCoroutineScope()
        view = LocalView.current
        follower = rememberTranscriptFollower(list = list, ready = true, contentVersion = rows.size, streamLength = { 0 }, lastUserKey = "u1")
        Box(Modifier.height(400.dp).followsWheel(follower)) {
            LazyColumn(state = list) {
                items(rows) { Text(it, Modifier.fillMaxWidth().height(48.dp)) }
            }
        }
    }

    @Test
    fun `reading further up keeps its place through recreation`() {
        recreateAfter(
            listOf(Step.Act { scope.launch { list.scrollToItem(3); follower.onUserScrollSettled() } }),
            transcript(),
        )
        // The recreated screen's list: still where the reader was, not back at the end.
        assertEquals(3, list.firstVisibleItemIndex)
        assertFalse(follower.following)
    }

    @Test
    fun `at the end it still follows after recreation`() {
        recreateAfter(emptyList(), transcript())
        assertEquals(rows.size - 1, list.layoutInfo.visibleItemsInfo.last().index)
        assertTrue(follower.following)
    }

    @Test
    fun `a mouse wheel scrolls the transcript up and it stays there`() {
        screenAfter(listOf(Step.Act { repeat(WHEEL_TICKS) { wheelUp() } }), transcript())
        assertTrue(list.layoutInfo.visibleItemsInfo.last().index < rows.size - 1, "the end is out of view")
        assertFalse(follower.following)
    }

    /** One notch of a mouse wheel turned away from the user (towards the start), over the list. */
    private fun wheelUp() {
        val now = SystemClock.uptimeMillis()
        val properties = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply {
                x = 50f
                y = 100f
                setAxisValue(MotionEvent.AXIS_VSCROLL, 1f)
            },
        )
        val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1, properties, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        view.dispatchGenericMotionEvent(event)
        event.recycle()
    }

    private companion object {
        const val WHEEL_TICKS = 5
    }
}
