package dev.locus.core.data.report

import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.store.StoreBuild
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.REPLY_REPORT_ENTRY
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.UUID

/** How sending a report ended. */
sealed interface ReportOutcome {
    /** The endpoint took it (2xx). */
    data object Sent : ReportOutcome

    /** The phone has no network: nothing was tried. */
    data object Offline : ReportOutcome

    /** The endpoint refused it ([status], e.g. 429 for too many) or couldn't be reached (null). */
    data class Failed(val status: Int?) : ReportOutcome

    /** This build has no report address (GitHub and F-Droid builds). */
    data object NotConfigured : ReportOutcome
}

/** Posts a report body; returns the HTTP status. Throws on a network failure. */
fun interface ReportTransport {
    suspend fun post(url: String, json: String): Int
}

/**
 * Report a reply and Hide this reply (docs/design/report-reply.md). Sends only what the user previewed
 * ([ReplyReports.json]) to [StoreBuild.reportUrl], once per tap; records each sent report in Activity; and
 * keeps hidden replies in settings, on the phone only.
 */
class ReplyReporter(
    private val build: StoreBuild,
    private val appVersion: String,
    private val settings: SettingsRepository,
    private val transport: ReportTransport,
    /** Whether the phone has a network that reaches the internet. */
    private val online: () -> Boolean,
    /** Writes an Activity entry ([dev.locus.core.data.repository.ConversationRepository.record]). */
    private val record: suspend (AuditEntry) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Reports are sent from this build; otherwise the sheet only hides and links to an issue. */
    val sendsReports: Boolean get() = build.sendsReports

    fun build(target: ReportTarget, reason: ReportReason, note: String, includePrompt: Boolean): ReplyReport =
        ReplyReports.build(target, reason, note, includePrompt, appVersion)

    /** Sends [report] about [target]'s reply. Nothing leaves the phone unless this build has a report address. */
    suspend fun send(target: ReportTarget, report: ReplyReport): ReportOutcome = when {
        !build.sendsReports -> ReportOutcome.NotConfigured
        !online() -> ReportOutcome.Offline
        else -> post(target, report)
    }

    private suspend fun post(target: ReportTarget, report: ReplyReport): ReportOutcome {
        val body = ReplyReports.json(report)
        val startedAt = clock()
        val outcome = try {
            val status = transport.post(build.reportUrl, body)
            if (status in HTTP_OK) ReportOutcome.Sent else ReportOutcome.Failed(status)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ReportOutcome.Failed(null)
        }
        if (outcome == ReportOutcome.Sent) recordSent(target.conversationId, body, startedAt)
        return outcome
    }

    /** "conversationId/replyId" of every hidden reply ([dev.locus.core.model.HiddenReplies.key]). */
    val hidden: Flow<Set<String>> = settings.settings.map { it.hiddenReplies.toSet() }.distinctUntilChanged()

    suspend fun setHidden(conversationId: String, replyId: String, hidden: Boolean) =
        settings.setReplyHidden(conversationId, replyId, hidden)

    /** Activity's entry: the body exactly as sent, under the chat the reply is in. */
    private suspend fun recordSent(conversationId: String, body: String, startedAt: Long) = withContext(NonCancellable) {
        runCatching {
            record(
                AuditEntry(
                    id = UUID.randomUUID().toString(),
                    conversationId = conversationId,
                    callId = "report-${UUID.randomUUID()}",
                    toolName = REPLY_REPORT_ENTRY,
                    argumentsJson = body,
                    // Not an approval: the user's own action, like a task's budget summary.
                    decision = ApprovalDecision.AUTO_ALLOWED,
                    resultPreview = "Sent to ${build.reportHost ?: build.reportUrl}.",
                    isError = false,
                    startedAt = startedAt,
                    finishedAt = clock(),
                ),
            )
        }
    }

    private companion object {
        val HTTP_OK = 200..299
    }
}
