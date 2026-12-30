package dev.locus.feature.analytics.limits

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.acp.QuotaWindow
import dev.locus.core.data.usage.LimitHeadline
import dev.locus.core.data.usage.Money
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The top card never calls a limit close that is reached, and says when it works again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class HeadlineWordsTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val now = 1_793_000_000_000L
    private val hour = 3_600_000L

    private fun usd(amount: Double) = Money(amount, "USD")
    private fun label(h: LimitHeadline) = HeadlineWords.label(context, h)
    private fun line(h: LimitHeadline) = HeadlineWords.line(context, h, now)

    @Test
    fun `reached says so, and when it works again`() {
        val soon = LimitHeadline.Reached("ChatGPT", now + 3 * hour)
        assertEquals("Limit reached", label(soon))
        assertEquals("Works again at " + LimitWords.resetTime(context, now + 3 * hour, now), line(soon))
        val later = LimitHeadline.Window("Claude Code", QuotaWindow(QuotaWindow.Kind.WEEKLY, used = 1.0, resetsAt = now + 72 * hour))
        assertEquals("Limit reached", label(later))
        assertEquals("Weekly · Works again on " + LimitWords.resetTime(context, now + 72 * hour, now), line(later))
        assertNull(line(LimitHeadline.Reached("ChatGPT", resetsAt = null)), "no time was given, so none is promised")
    }

    @Test
    fun `an empty balance is out of balance`() {
        assertEquals("Out of balance", label(LimitHeadline.Balance("DeepSeek", usd(0.0), exhausted = true)))
    }

    @Test
    fun `close is only for close, and anything else has no label`() {
        val near = LimitHeadline.Cap("OpenRouter", left = usd(1.0), cap = usd(10.0), resetsAt = null)
        assertEquals("Closest to a limit", label(near))
        assertEquals(LimitWords.headlineState(context, near, now), line(near))
        assertNull(label(near.copy(left = usd(9.0))))
    }
}
