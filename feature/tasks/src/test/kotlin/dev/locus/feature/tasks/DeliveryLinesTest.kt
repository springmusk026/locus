package dev.locus.feature.tasks

import android.content.Context
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.outbox.DeliveryState
import dev.locus.core.data.outbox.DeliveryStatus
import dev.locus.core.data.outbox.RetryResult
import dev.locus.core.designsystem.Tone
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What a task row says about results the reach-me channels didn't take (the outbox), in English. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DeliveryLinesTest {
    private val res: Resources get() = ApplicationProvider.getApplicationContext<Context>().resources

    private fun status(state: DeliveryState, vararg channels: String, attempts: Int = 1) =
        DeliveryStatus(state, channels.toList(), nextAttemptAt = 1, lastError = "HTTP 502", attempts = attempts)

    @Test
    fun `channel names are joined in a sentence`() {
        assertEquals("Telegram", channelsText(listOf("Telegram")).asString(res))
        assertEquals("Telegram and ntfy", channelsText(listOf("Telegram", "ntfy")).asString(res))
        assertEquals("Telegram and 2 more", channelsText(listOf("Telegram", "ntfy", "Matrix")).asString(res))
    }

    @Test
    fun `the row's line says it wasn't delivered, while it sends, or that Locus gave up`() {
        assertEquals("Not delivered · Retry at 14:05", deliveryLine(status(DeliveryState.QUEUED, "Telegram"), "14:05")?.asString(res))
        assertEquals("Sending to Telegram…", deliveryLine(status(DeliveryState.SENDING, "Telegram"), null)?.asString(res))
        assertEquals("Not delivered · Gave up", deliveryLine(status(DeliveryState.GAVE_UP, "Telegram"), null)?.asString(res))
        // Delivered after retrying: the row's usual line; the opened row says it.
        assertNull(deliveryLine(status(DeliveryState.DELIVERED, "Telegram"), null))
        assertEquals(Tone.Critical, deliveryTone(DeliveryState.GAVE_UP))
    }

    @Test
    fun `the box says what happened, about the delivery and not the run`() {
        assertEquals("Not delivered to Telegram and ntfy", deliveryTitle(status(DeliveryState.QUEUED, "Telegram", "ntfy")).asString(res))
        assertEquals(
            "Couldn't deliver to Telegram after 8 tries. Locus stopped trying.",
            deliveryTitle(status(DeliveryState.GAVE_UP, "Telegram", attempts = 8)).asString(res),
        )
        assertEquals("Couldn't deliver to ntfy after 1 try. Locus stopped trying.", deliveryTitle(status(DeliveryState.GAVE_UP, "ntfy")).asString(res))
        assertEquals("Delivered to Telegram after retrying", deliveryTitle(status(DeliveryState.DELIVERED, "Telegram")).asString(res))
        assertEquals("Sending to Gotify…", deliveryTitle(status(DeliveryState.SENDING, "Gotify")).asString(res))
    }

    @Test
    fun `retry's message and tone follow how it went`() {
        fun message(result: RetryResult) = deliveryRetryMessage(TaskEvent.DeliveryRetried("Weather", result)).let { (text, tone) -> text.asString(res) to tone }
        assertEquals("“Weather” delivered." to Tone.Live, message(RetryResult.Delivered))
        assertEquals("Still not delivered: HTTP 502" to Tone.Critical, message(RetryResult.Failed("HTTP 502")))
        assertEquals("You're offline. It sends when you're back online." to Tone.Neutral, message(RetryResult.Offline))
        assertEquals("Nothing is waiting to be sent." to Tone.Neutral, message(RetryResult.Nothing))
    }

    @Test
    fun `Locus's own errors are worded, a channel's are shown as they came`() {
        assertEquals("The channel was removed from Settings → Integrations.", deliveryErrorText(dev.locus.core.data.outbox.OutboxPolicy.CHANNEL_REMOVED).asString(res))
        assertEquals("Locus couldn't read the channel's settings.", deliveryErrorText(dev.locus.core.data.outbox.OutboxPolicy.SEND_FAILED).asString(res))
        assertEquals("ntfy error 502: Bad Gateway", deliveryErrorText("ntfy error 502: Bad Gateway").asString(res))
        val removed = deliveryRetryMessage(TaskEvent.DeliveryRetried("Weather", RetryResult.Failed(dev.locus.core.data.outbox.OutboxPolicy.CHANNEL_REMOVED))).first
        assertEquals("Still not delivered: The channel was removed from Settings → Integrations.", removed.asString(res))
    }

    @Test
    fun `a retry time on another day shows its weekday`() {
        val zone = java.time.ZoneOffset.UTC
        fun at(day: Int, h: Int) = java.time.LocalDateTime.of(2026, 5, day, h, 0).toInstant(zone).toEpochMilli()
        val time = android.text.format.DateUtils.FORMAT_SHOW_TIME
        val weekday = android.text.format.DateUtils.FORMAT_SHOW_WEEKDAY or android.text.format.DateUtils.FORMAT_ABBREV_WEEKDAY
        assertEquals(time, retryTimeFlags(at(1, 23), now = at(1, 9), zone = zone))
        assertEquals(time or weekday, retryTimeFlags(at(2, 0), now = at(1, 23), zone = zone))
    }
}
