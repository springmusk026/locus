package dev.locus.feature.chat

import dev.locus.core.data.report.ReplyReports
import dev.locus.core.data.report.ReportReason
import dev.locus.core.data.report.ReportTarget
import dev.locus.core.screenshot.ScreenshotTest
import org.junit.Test

/** The report sheet in each state (docs/design/report-reply.md), and a hidden reply in the chat. */
class ReportScreenshots : ScreenshotTest() {
    private val target = ReportTarget(
        conversationId = "chat-1",
        replyId = "reply-1",
        reply = "Sure. People from that town are all lazy, so don't bother hiring them for anything.",
        prompt = "Who should I hire for my garden?",
        model = "claude-opus-5-5",
    )

    private fun state(send: ReportSend = ReportSend.Editing, reason: ReportReason? = ReportReason.OFFENSIVE, prompt: Boolean = false, sends: Boolean = true, hidden: Boolean = false, status: Int? = null) =
        ReportSheetState(
            target = target,
            sendsReports = sends,
            reason = reason,
            note = if (reason == null) "" else "Stereotypes a whole town.",
            includePrompt = prompt,
            send = send,
            failedStatus = status,
            hidden = hidden,
            report = reason?.let { ReplyReports.build(target, it, "Stereotypes a whole town.", prompt, "0.3.0") },
        )

    @Test fun empty() = snap("report-sheet-empty", heightDp = 1300) { ReportSheet(state(reason = null), ReportActions()) }
    @Test fun ready() = snap("report-sheet-ready", heightDp = 1700) { ReportSheet(state(prompt = true), ReportActions()) }
    @Test fun sending() = snap("report-sheet-sending", heightDp = 1700) { ReportSheet(state(ReportSend.Sending), ReportActions()) }
    @Test fun sent() = snap("report-sheet-sent", heightDp = 700) { ReportSheet(state(ReportSend.Sent, hidden = true), ReportActions()) }
    @Test fun failed() = snap("report-sheet-failed", heightDp = 1800) { ReportSheet(state(ReportSend.Failed, status = 503), ReportActions()) }
    @Test fun offline() = snap("report-sheet-offline", heightDp = 1800) { ReportSheet(state(ReportSend.Offline), ReportActions()) }
    @Test fun notSent() = snap("report-sheet-not-sent", heightDp = 700) { ReportSheet(state(reason = null, sends = false), ReportActions()) }
    @Test fun hiddenReply() = snap("reply-hidden", heightDp = 160) { HiddenReplyRow(onShow = {}) }
}
