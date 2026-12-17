package dev.locus.core.markdown.artifact

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ArtifactHangTest {
    private var now = 0L
    private val hang = ArtifactHang(limitMs = 10_000L) { now }

    @Test
    fun anArtifactStuckPastTheLimitIsStopped() {
        assertFalse(hang.unresponsive())
        now = 5_000L
        assertFalse(hang.unresponsive())
        now = 10_000L
        assertTrue(hang.unresponsive())
    }

    @Test
    fun aBusyMomentThatPassesStartsOver() {
        hang.unresponsive()
        now = 9_000L
        hang.responsive()
        now = 12_000L
        assertFalse(hang.unresponsive())
        now = 21_000L
        assertFalse(hang.unresponsive())
        now = 22_000L
        assertTrue(hang.unresponsive())
    }
}
