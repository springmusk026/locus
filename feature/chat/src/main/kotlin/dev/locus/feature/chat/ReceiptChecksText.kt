package dev.locus.feature.chat

import android.content.res.Resources
import dev.locus.core.agent.StaleText
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.ReceiptCheck
import dev.locus.core.model.TaskReceipt
import dev.locus.core.model.Verification

/*
 * A receipt's Checks field when a run passed and then files changed (docs/design/task-receipt.md, "When a result is
 * out of date"), in the user's language: core's [StaleText] says the same in English (RunTextUiTest).
 */

/** "Changed after the tests: src/a.kt, src/b.kt and 2 more" ([StaleText.changedAfter]). */
internal fun receiptChangedAfter(resources: Resources, c: ReceiptCheck): String {
    val names = c.outdatedBy.take(StaleText.NAMED)
    val listed = names.reduce { all, next -> resources.getString(R.string.chat_receipt_changed_join, all, next) }
    val more = c.outdatedCount - names.size
    val files = if (more > 0) resources.getQuantityString(R.plurals.chat_receipt_changed_more, more, listed, more) else listed
    val id = when (c.kind) {
        Verification.Kind.TEST -> R.string.chat_receipt_changed_after_tests
        Verification.Kind.BUILD -> R.string.chat_receipt_changed_after_build
        Verification.Kind.CHECK -> R.string.chat_receipt_changed_after_check
    }
    return resources.getString(id, files)
}

/** The lines under the Checks field's counts ([StaleText.lines]): what changed after each run, then what can't be seen. */
internal fun receiptCheckLines(resources: Resources, r: TaskReceipt): List<String> =
    r.checks.filter { it.outdated }.map { receiptChangedAfter(resources, it) }.distinct() +
        listOfNotNull(resources.getString(R.string.chat_receipt_may_have_changed).takeIf { r.checks.any { it.mayBeOutdated } })

/** The Checks field's value: "2 passed · 1 out of date", then its [receiptCheckLines], a line each. */
internal fun receiptChecksText(resources: Resources, r: TaskReceipt): String =
    (listOf(receiptChecksDetail(resources, r)) + receiptCheckLines(resources, r)).joinToString("\n")

/**
 * The Checks field's tone: all failed is critical; some failed, or a pass that files changed after, asks for a look
 * (caution, so the passed count doesn't read as failed); otherwise none.
 */
internal fun receiptChecksTone(r: TaskReceipt): Tone? = when {
    r.checks.isNotEmpty() && r.checks.all { it.passed == false } -> Tone.Critical
    r.checks.any { it.passed == false || it.outdated } -> Tone.Caution
    else -> null
}
