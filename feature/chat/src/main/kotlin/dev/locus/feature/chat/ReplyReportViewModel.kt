package dev.locus.feature.chat

import androidx.compose.runtime.compositionLocalOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.report.ReplyReport
import dev.locus.core.data.report.ReplyReporter
import dev.locus.core.data.report.ReplyReports
import dev.locus.core.data.report.ReportOutcome
import dev.locus.core.data.report.ReportReason
import dev.locus.core.data.report.ReportTarget
import dev.locus.core.model.HiddenReplies
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Where a report stands in its sheet (docs/design/report-reply.md). */
enum class ReportSend { Editing, Sending, Sent, Failed, Offline }

/**
 * The report sheet: the reply it's about, what the user picked, and the exact body that would be sent
 * ([report], null until a reason is picked). [sendsReports] is false in builds without a report address.
 */
data class ReportSheetState(
    val target: ReportTarget,
    val sendsReports: Boolean,
    val reason: ReportReason? = null,
    val note: String = "",
    val includePrompt: Boolean = false,
    val send: ReportSend = ReportSend.Editing,
    /** The HTTP status of a refused report; null when the endpoint couldn't be reached. */
    val failedStatus: Int? = null,
    val hidden: Boolean = false,
    val report: ReplyReport? = null,
) {
    /** The body as it's sent, for the preview. */
    val preview: String? get() = report?.let(ReplyReports::json)
    val canSend: Boolean get() = sendsReports && report != null && send != ReportSend.Sending && send != ReportSend.Sent
    val editable: Boolean get() = send == ReportSend.Editing || send == ReportSend.Failed || send == ReportSend.Offline
}

/** What the report sheet's controls do. */
class ReportActions(
    val pick: (ReportReason) -> Unit = {},
    val note: (String) -> Unit = {},
    val includePrompt: (Boolean) -> Unit = {},
    val send: () -> Unit = {},
    val hide: (Boolean) -> Unit = {},
    val close: () -> Unit = {},
)

/**
 * Report and hide for replies, for one screen: which replies are hidden ([hidden], "conversationId/replyId"),
 * and the open sheet ([sheet]). Reports go through [ReplyReporter]; nothing is sent until Send.
 */
@HiltViewModel
class ReplyReportViewModel @Inject constructor(private val reporter: ReplyReporter) : ViewModel() {

    val hidden: StateFlow<Set<String>> = reporter.hidden.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    private val _sheet = MutableStateFlow<ReportSheetState?>(null)
    val sheet: StateFlow<ReportSheetState?> = _sheet.asStateFlow()

    val actions = ReportActions(
        pick = { r -> edit { it.copy(reason = r) } },
        note = { n -> edit { it.copy(note = n.take(ReplyReports.MAX_NOTE)) } },
        includePrompt = { on -> edit { it.copy(includePrompt = on) } },
        send = ::send,
        hide = ::setHidden,
        close = { _sheet.value = null },
    )

    /** What [conversationId]'s reply rows use, given the replies [hidden] now. */
    internal fun reporting(conversationId: String, hidden: Set<String>) = ReplyReporting(
        conversationId = conversationId,
        isHidden = { r -> HiddenReplies.key(conversationId, r) in hidden },
        report = ::open,
        show = { r -> show(conversationId, r) },
    )

    fun open(target: ReportTarget) {
        val hiddenNow = HiddenReplies.key(target.conversationId, target.replyId) in hidden.value
        _sheet.value = ReportSheetState(target, sendsReports = reporter.sendsReports, hidden = hiddenNow)
    }

    /** Show a hidden reply again, from its placeholder in the chat. */
    fun show(conversationId: String, replyId: String) {
        viewModelScope.launch { reporter.setHidden(conversationId, replyId, hidden = false) }
    }

    private fun edit(change: (ReportSheetState) -> ReportSheetState) = _sheet.update { s ->
        if (s == null || !s.editable) return@update s
        val next = change(s)
        next.copy(report = next.reason?.let { reporter.build(next.target, it, next.note, next.includePrompt) })
    }

    private fun send() {
        val s = _sheet.value?.takeIf { it.canSend } ?: return
        val report = s.report ?: return
        _sheet.value = s.copy(send = ReportSend.Sending)
        viewModelScope.launch {
            val outcome = reporter.send(s.target, report)
            _sheet.update { current ->
                if (current?.target != s.target) return@update current
                when (outcome) {
                    ReportOutcome.Sent -> current.copy(send = ReportSend.Sent)
                    ReportOutcome.Offline -> current.copy(send = ReportSend.Offline)
                    is ReportOutcome.Failed -> current.copy(send = ReportSend.Failed, failedStatus = outcome.status)
                    ReportOutcome.NotConfigured -> current.copy(send = ReportSend.Editing)
                }
            }
        }
    }

    private fun setHidden(hide: Boolean) {
        val s = _sheet.value ?: return
        _sheet.value = s.copy(hidden = hide)
        viewModelScope.launch { reporter.setHidden(s.target.conversationId, s.target.replyId, hide) }
    }
}

/**
 * Report and hide as one chat's reply rows use them: null where a screen doesn't offer them (an imported
 * archive, previews). [report] opens the sheet; [isHidden] and [show] are for a hidden reply's placeholder.
 */
internal class ReplyReporting(
    val conversationId: String,
    val isHidden: (replyId: String) -> Boolean,
    val report: (ReportTarget) -> Unit,
    val show: (replyId: String) -> Unit,
)

/** This chat's report and hide for reply rows; null where they aren't offered (an imported archive, previews). */
internal val LocalReplyReporting = compositionLocalOf<ReplyReporting?> { null }
