package dev.locus.core.markdown

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import dev.locus.core.designsystem.LocusType
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Prepared text is kept across compositions, within a bound (#719). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TextCacheTest {
    private fun settle() {
        Snapshot.sendApplyNotifications()
        repeat(3) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(32)) }
    }

    @Test
    fun aTextShownAgainIsNotPreparedAgain() {
        val reply = "Area: \$\\pi r^2\$ (${System.nanoTime()})"
        var shown by mutableStateOf(true)
        var text by mutableStateOf(reply)
        val before = PreparedMath.computed
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContentView(ComposeView(activity).apply { setContent { if (shown) rememberMathText(text, LocusType.body, Color.Black) } })
        settle()
        assertEquals(before + 1, PreparedMath.computed, "prepared on first show")
        // Scrolled out of the list and back: its remember is gone, the cache isn't.
        repeat(2) {
            shown = false
            settle()
            shown = true
            settle()
        }
        assertEquals(before + 1, PreparedMath.computed, "not prepared again")
        text = reply.replace("Area", "Circle")
        settle()
        assertEquals(before + 2, PreparedMath.computed, "new text is prepared")
    }

    @Test
    fun keepsTheLatestTextsWithinItsBound() {
        val cache = TextCache<String, Int>(maxChars = 10, chars = { it.length }, compute = { it.length })
        cache["aaaa"]
        cache["bbbb"]
        cache["aaaa"] // used again: now the newest
        cache["cccc"] // over 10 characters: the least recently used, "bbbb", goes
        assertEquals(3, cache.computed)
        cache["aaaa"]
        cache["cccc"]
        assertEquals(3, cache.computed, "kept")
        cache["bbbb"]
        assertEquals(4, cache.computed, "evicted, so worked out again")
        // Longer than the bound: worked out every time, never kept, nothing pushed out.
        cache["x".repeat(11)]
        cache["x".repeat(11)]
        assertEquals(6, cache.computed)
        cache["cccc"]
        assertEquals(6, cache.computed)
    }

    @Test
    fun textThatKeepsGrowingStaysWithinTheBound() {
        val cache = TextCache<String, String>(maxChars = 100, chars = { it.length }, compute = { it })
        val stream = StringBuilder()
        repeat(1_000) {
            stream.append('x')
            cache[stream.toString()]
            assertTrue(cache.keptChars <= 100, "kept ${cache.keptChars} characters")
        }
    }
}
