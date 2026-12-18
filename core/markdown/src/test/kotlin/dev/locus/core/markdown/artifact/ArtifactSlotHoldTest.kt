package dev.locus.core.markdown.artifact

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ArtifactSlotHoldTest {
    private fun settle() {
        Snapshot.sendApplyNotifications()
        repeat(5) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(32)) }
    }

    @Test
    fun fullScreenLeavingWithoutADismissFreesTheLiveSlot() {
        val slot = ArtifactLiveSlot()
        var shown by mutableStateOf(true)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContentView(ComposeView(activity).apply { setContent { if (shown) holdLiveSlot(slot, "full:a") } })
        settle()
        assertEquals("full:a", slot.owner)
        // Rotation: the card and its full-screen preview leave composition; nobody taps Close.
        shown = false
        settle()
        assertNull(slot.owner)
        // So the recreated card can draw itself on arrival again.
        assertTrue(slot.claimIfFree("inline:b") {})
    }
}
