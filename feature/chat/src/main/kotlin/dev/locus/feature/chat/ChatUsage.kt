package dev.locus.feature.chat

import dev.locus.core.agent.RunFailure
import dev.locus.core.data.agent.RunNote
import dev.locus.core.llm.LlmFailure
import dev.locus.core.ui.UsageTarget

/*
 * A chat's ways to Usage & limits (docs/design/usage-limits.md, "Ways in"): whose card it opens on, and which of the
 * run's messages are about a limit.
 */

/** The page with the chat's provider first, or with the one [failure] came from (a backup's own limit) when it's saved. */
internal fun ChatUiState.usageTarget(failure: RunFailure? = null): UsageTarget {
    val named = failure?.let { f -> provider?.takeIf { it.name == f.provider } ?: providers.firstOrNull { it.name == f.provider } }
    return UsageTarget((named ?: provider)?.id)
}

/** The provider refused for a usage, spending or rate limit: the page shows which, and when it starts again. */
internal val RunFailure.isLimit: Boolean get() = kind == LlmFailure.QUOTA || kind == LlmFailure.RATE_LIMIT

/** Where the run's banner links when it's about a limit: a limit the provider refused for, or the task's budget; else null. */
internal fun ChatUiState.limitTarget(): UsageTarget? {
    val failure = run.failure
    return when {
        run.error != null -> failure?.takeIf { it.isLimit }?.let(::usageTarget)
        run.noticeNote is RunNote.BudgetStopped -> usageTarget()
        else -> null
    }
}
