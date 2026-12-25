package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.ExternalItem
import dev.locus.feature.chat.R

/** The words of a notice that has no detail to show. */
internal fun noticePlain(kind: ExternalItem.Notice.Kind): Int = when (kind) {
    ExternalItem.Notice.Kind.STOPPED -> R.string.external_notice_stopped
    ExternalItem.Notice.Kind.REFUSED -> R.string.external_notice_refused
    ExternalItem.Notice.Kind.LIMIT -> R.string.external_notice_limit
    ExternalItem.Notice.Kind.RESUMED -> R.string.external_notice_resumed
    ExternalItem.Notice.Kind.RESUMED_WITHOUT_HISTORY -> R.string.external_notice_resumed_without_history
    ExternalItem.Notice.Kind.NEW_SESSION -> R.string.external_notice_new_session
    ExternalItem.Notice.Kind.ENDED -> R.string.external_notice_ended
    ExternalItem.Notice.Kind.FAILED -> R.string.external_notice_failed
    ExternalItem.Notice.Kind.DROPPED -> R.string.external_notice_dropped
    ExternalItem.Notice.Kind.RESUMED_WITHOUT_MISSED -> R.string.external_notice_resumed_without_missed
    ExternalItem.Notice.Kind.KEPT, ExternalItem.Notice.Kind.KEPT_LIMIT, ExternalItem.Notice.Kind.KEPT_DISK -> keptPlain(kind)
    ExternalItem.Notice.Kind.REVIEW_NOT_SENT -> R.string.external_notice_review_not_sent
}

/** The same for an agent that works on the user's machine without the phone. */
private fun keptPlain(kind: ExternalItem.Notice.Kind): Int = when (kind) {
    ExternalItem.Notice.Kind.KEPT_LIMIT -> R.string.external_notice_kept_limit
    ExternalItem.Notice.Kind.KEPT_DISK -> R.string.external_notice_kept_disk
    else -> R.string.external_notice_kept_plain
}
