package dev.locus.feature.tasks

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** When a task runs next, in words: about, because Android may start it later. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NextRunTextTest {
    private val zone = ZoneId.of("Asia/Kathmandu")

    private fun res(language: String): Resources {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }).resources
    }

    private fun millis(day: Int, hour: Int, minute: Int = 0) = LocalDateTime.of(2026, 12, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    // Monday 7 December 2026, 14:00.
    private val clock = RunClock(millis(7, 14), zone, is24Hour = true)

    private fun line(at: Long, onDays: Boolean, language: String = "en") = nextRunLine(res(language), at, onDays, clock)

    @Test
    fun `a task on a plain period says how long, to the nearest hour`() {
        assertEquals("In about 1 minute", line(clock.now + 20_000, onDays = false))
        assertEquals("In about 45 minutes", line(clock.now + 44 * 60_000L + 1, onDays = false))
        assertEquals("In about 1 hour", line(clock.now + 60 * 60_000L, onDays = false))
        assertEquals("In about 5 hours", line(clock.now + (4 * 60 + 40) * 60_000L, onDays = false))
        assertEquals("Wednesday at about 14:00", line(millis(9, 14), onDays = false))
    }

    @Test
    fun `a task at a time of day says the day, then the weekday, then the date`() {
        assertEquals("Today at about 18:30", line(millis(7, 18, 30), onDays = true))
        assertEquals("Tomorrow at about 07:00", line(millis(8, 7), onDays = true))
        assertEquals("Friday at about 07:00", line(millis(11, 7), onDays = true))
        assertEquals("Sunday at about 07:00", line(millis(13, 7), onDays = true))
        // A week on, the weekday alone would read as today.
        assertEquals("Dec 14 at about 07:00", line(millis(14, 7), onDays = true))
    }

    @Test
    fun `one that is due waits for Android, and never claims a time gone by`() {
        assertEquals("Due, starts when Android allows it", line(clock.now, onDays = false))
        assertEquals("Due, starts when Android allows it", line(clock.now - 3_600_000, onDays = true))
    }

    @Test
    fun `under a failed task the schedule comes first`() {
        assertEquals("Every 6 hours · Next in about 5 hours", scheduleAndNext(res("en"), "Every 6 hours", clock.now + 5 * 3_600_000L, false, clock))
        assertEquals("Every 6 hours · due, starts when Android allows it", scheduleAndNext(res("en"), "Every 6 hours", clock.now - 1, false, clock))
        assertEquals("Calendar", scheduleAndNext(res("en"), "Calendar", null, false, clock))
    }

    @Test
    fun `every language says it, starting with a capital where it has them`() {
        assertEquals("Mañana hacia las 7:00", line(millis(8, 7), onDays = true, language = "es"))
        assertEquals("Amanhã por volta das 07:00", line(millis(8, 7), onDays = true, language = "pt"))
        assertEquals("明天约 07:00", line(millis(8, 7), onDays = true, language = "zh-Hans"))
        assertEquals("约 5 小时后", line(clock.now + 5 * 3_600_000L, onDays = false, language = "zh-Hans"))
        val arabic = listOf(1, 2, 5, 11).map { line(clock.now + it * 3_600_000L, onDays = false, language = "ar") }
        assertEquals(4, arabic.toSet().size)
        assertTrue(arabic.all { "نحو" in it }, "$arabic")
    }
}
