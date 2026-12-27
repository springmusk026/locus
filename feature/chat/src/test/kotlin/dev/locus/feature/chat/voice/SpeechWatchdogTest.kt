package dev.locus.feature.chat.voice

import android.os.Looper
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/** [SpeechWatchdog] on Robolectric's main looper, whose clock only moves when told. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SpeechWatchdogTest {
    private val watchdog = SpeechWatchdog()
    private var speaking = false
    private var dead = 0

    private fun watch() = watchdog.watch({ speaking }) { dead++ }

    private fun looks(n: Int) = shadowOf(Looper.getMainLooper()).idleFor(n * SpeechWatchdog.LOOK_MS, TimeUnit.MILLISECONDS)

    @Test
    fun `an engine that goes silent after it began is dead, once`() {
        watch()
        watchdog.heard()
        speaking = true
        looks(20)
        assertEquals(0, dead)
        speaking = false
        looks(SpeechWatchdog.LOOKS_AFTER_START - 1)
        assertEquals(0, dead)
        looks(1)
        assertEquals(1, dead)
        looks(50)
        assertEquals(1, dead)
    }

    @Test
    fun `gaps between chunks aren't a dead engine`() {
        watch()
        watchdog.heard()
        repeat(5) {
            speaking = false
            looks(SpeechWatchdog.LOOKS_AFTER_START - 1)
            speaking = true
            looks(1)
        }
        speaking = false
        // The same when only its callbacks show that it lives.
        repeat(5) {
            looks(SpeechWatchdog.LOOKS_AFTER_START - 1)
            watchdog.heard()
        }
        assertEquals(0, dead)
    }

    @Test
    fun `a voice that takes long to load isn't a dead engine, one that never starts is`() {
        watch()
        looks(SpeechWatchdog.LOOKS_BEFORE_START - 1)
        assertEquals(0, dead)
        looks(1)
        assertEquals(1, dead)
    }

    @Test
    fun `stopping ends the watch, and the next text starts afresh`() {
        watch()
        watchdog.heard()
        looks(SpeechWatchdog.LOOKS_AFTER_START - 1)
        watchdog.stop()
        looks(50)
        assertEquals(0, dead)
        watch()
        looks(SpeechWatchdog.LOOKS_BEFORE_START - 1)
        assertEquals(0, dead)
    }

    @Test
    fun `an engine that can't be asked counts as silent`() {
        watchdog.watch({ error("dead object") }) { dead++ }
        looks(SpeechWatchdog.LOOKS_BEFORE_START)
        assertEquals(1, dead)
    }
}
