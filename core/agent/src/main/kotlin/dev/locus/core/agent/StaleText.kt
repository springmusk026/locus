package dev.locus.core.agent

import dev.locus.core.model.ReceiptCheck
import dev.locus.core.model.TaskReceipt
import dev.locus.core.model.Verification

/**
 * What a receipt says about a run that passed and then files changed ([StaleChecks]), in English: the receipt's
 * export, workflow notes and logs. feature/chat says the same in the user's language.
 */
object StaleText {
    /** Under the checks when a later command's changes can't be seen. */
    const val MAY_HAVE_CHANGED = "A later command may have changed files. Locus doesn't track that in this chat."

    /** How many paths a line names before "and N more". */
    const val NAMED = 3

    /** "src/a.kt", "src/a.kt, src/b.kt and 2 more". */
    fun files(c: ReceiptCheck): String {
        val names = c.outdatedBy.take(NAMED)
        val more = c.outdatedCount - names.size
        return names.joinToString(", ") + if (more > 0) " and $more more" else ""
    }

    /** "Changed after the tests: src/a.kt, src/b.kt and 2 more". */
    fun changedAfter(c: ReceiptCheck): String {
        val what = when (c.kind) {
            Verification.Kind.TEST -> "the tests"
            Verification.Kind.BUILD -> "the build"
            Verification.Kind.CHECK -> "the check"
        }
        return "Changed after $what: ${files(c)}"
    }

    /** [lines] as lines that carry on the Checks item of a Markdown list (indented), for the export; empty without any. */
    fun continuation(r: TaskReceipt): String = lines(r).joinToString("") { "  $it\n" }

    /** The lines under a receipt's checks: what changed after each out-of-date run, then [MAY_HAVE_CHANGED] when it applies. */
    fun lines(r: TaskReceipt): List<String> =
        r.checks.filter { it.outdated }.map(::changedAfter).distinct() + listOfNotNull(MAY_HAVE_CHANGED.takeIf { r.checks.any { it.mayBeOutdated } })
}
