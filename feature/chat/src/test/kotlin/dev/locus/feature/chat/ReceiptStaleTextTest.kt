package dev.locus.feature.chat

import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.StaleText
import dev.locus.core.agent.TaskReceipts
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.ReceiptApprovals
import dev.locus.core.model.ReceiptCheck
import dev.locus.core.model.ReceiptTokens
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskReceipt
import dev.locus.core.model.Verification
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A receipt whose tests passed and then files changed reads in English exactly as core writes it ([TaskReceipts],
 * [StaleText]), in Spanish once the language changes, and asks for a look (caution) on its line and Checks field.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReceiptStaleTextTest {
    private fun resources(locale: Locale): Resources {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        return context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(locale) }).resources
    }

    private val english = resources(Locale.US)
    private val spanish = resources(Locale.forLanguageTag("es"))

    private val stale = ReceiptCheck("m", "c1", Verification.Kind.TEST, true, outdatedBy = listOf("src/a.kt", "src/b.kt", "src/c.kt", "src/d.kt"), outdatedCount = 5)
    private val receipt = TaskReceipt(
        taskId = "t", conversationId = "c", outcome = TaskOutcome.DONE, detail = null, startedAt = 0, endedAt = 60_000, steps = 3,
        models = emptyList(), tokens = ReceiptTokens(), cost = null, files = 5, changeTurns = emptyList(),
        checks = listOf(ReceiptCheck("m", "c0", Verification.Kind.TEST, true), stale),
        approvals = ReceiptApprovals(), outsideContent = emptyList(), taintedFromStart = false, helpers = emptyList(), afterMessageId = "m",
    )

    @Test
    fun outOfDateChecksReadAsCoreWritesThem() {
        val variants = listOf(
            receipt,
            receipt.copy(checks = listOf(stale.copy(kind = Verification.Kind.BUILD, outdatedBy = listOf("src/a.kt"), outdatedCount = 1))),
            receipt.copy(checks = listOf(stale, ReceiptCheck("m", "c2", Verification.Kind.CHECK, true, mayBeOutdated = true))),
            receipt.copy(checks = listOf(stale, ReceiptCheck("m", "c3", Verification.Kind.BUILD, false))),
            receipt.copy(checks = listOf(ReceiptCheck("m", "c2", Verification.Kind.TEST, true, mayBeOutdated = true))),
        )
        variants.forEach { r ->
            assertEquals(TaskReceipts.checksLabel(r), receiptChecks(english, r))
            assertEquals(TaskReceipts.checksDetail(r), receiptChecksDetail(english, r))
            assertEquals(TaskReceipts.summary(r), receiptSummary(english, r))
            assertEquals(StaleText.lines(r), receiptCheckLines(english, r))
            assertTrue(StaleText.continuation(r).trimEnd() in receiptExportText(english, r), receiptExportText(english, r))
        }
        assertEquals("tests passed, then files changed", receiptChecks(english, receipt))
        assertEquals("1 passed · 1 out of date\nChanged after the tests: src/a.kt, src/b.kt, src/c.kt and 2 more", receiptChecksText(english, receipt))
        assertNotEquals(receiptChecks(english, receipt), receiptChecks(spanish, receipt))
        assertNotEquals(receiptChecksText(english, receipt), receiptChecksText(spanish, receipt))
        assertTrue("src/a.kt, src/b.kt, src/c.kt" in receiptChecksText(spanish, receipt))
    }

    @Test
    fun anOutOfDatePassAsksForALook() {
        assertEquals(Tone.Caution, receiptChecksTone(receipt))
        assertEquals(Tone.Caution, receiptLineTone(receipt))
        val fresh = receipt.copy(checks = listOf(ReceiptCheck("m", "c0", Verification.Kind.TEST, true)))
        assertNull(receiptChecksTone(fresh))
        assertEquals(Tone.Live, receiptLineTone(fresh))
        // Only the quiet line: still a pass.
        assertNull(receiptChecksTone(fresh.copy(checks = listOf(ReceiptCheck("m", "c0", Verification.Kind.TEST, true, mayBeOutdated = true)))))
        assertEquals(Tone.Critical, receiptChecksTone(fresh.copy(checks = listOf(ReceiptCheck("m", "c0", Verification.Kind.TEST, false)))))
    }
}
