package dev.locus.feature.chat

/**
 * What of the open chat's run the status line follows (#664): only what changes at discrete events, never the
 * streamed text, reasoning or progress. Strings are as the chat shows them, already in the user's language.
 */
internal data class ChatRunMoment(
    val running: Boolean,
    /** The transcript's last reply ([ChatItem.Assistant.key]); null before the first. */
    val replyKey: String?,
    /** The approval request on the card ([dev.locus.core.agent.ApprovalRequest.key]) and its summary line. */
    val approvalKey: String? = null,
    val approvalSummary: String = "",
    /** The `ask_user` question on the card (its chat and call). */
    val questionKey: String? = null,
    val budgetPaused: Boolean = false,
    /** The run's error as the banner words it; null when there's none. */
    val error: String? = null,
    /** An on-device model has written nothing for a long time ([dev.locus.core.ondevice.FirstTokenWatch]). */
    val modelSilent: Boolean = false,
)

/** One thing the status line says. */
internal sealed interface ChatStatus {
    data object ReplyReady : ChatStatus

    data class NeedsApproval(val summary: String) : ChatStatus

    data object Question : ChatStatus

    data class Failed(val reason: String) : ChatStatus

    data object BudgetPaused : ChatStatus

    data object Stopped : ChatStatus

    data object ModelSilent : ChatStatus
}

/**
 * Turns the open chat's run moments into the events TalkBack hears through the chat's polite status line (#664).
 * The first moment is where the chat opened, so it's not news; after it, only transitions are: a run ending with a
 * new reply (or stopped by the user), a new approval key or question, a budget pause starting, a new error. An
 * approval or question key is said once, even if it goes and comes back. One event per moment, the most pressing.
 * A run that failed at any point, was stopped, or ended waiting on the user (an approval, a question, a budget pause)
 * never says Reply ready: its last reply is an interim line ("Let me check…"), not the answer.
 */
internal class ChatStatusAnnouncer {
    private var last: ChatRunMoment? = null

    /** The moment [next] last saw; null before the first. */
    val lastMoment: ChatRunMoment? get() = last

    private val seenApprovals = HashSet<String>()
    private val seenQuestions = HashSet<String>()
    private var stopRequested = false

    /** The reply the transcript ended with when the run started, and when the run ended (null: not waiting for one). */
    private var replyAtStart: String? = null
    private var endedAt: Long? = null

    /** This run can't end in Reply ready: it failed, was stopped, or ended waiting on the user. */
    private var noReply = false

    /**
     * Everything this has learned, as plain values a bundle can hold (a rotation or the process ending mid-run), so the
     * restored announcer still knows the run it was following and what it already said. [restore] reads it back.
     */
    fun save(): HashMap<String, Any?> {
        val m = last
        return hashMapOf(
            "seen" to (m != null), "running" to m?.running, "replyKey" to m?.replyKey, "approvalKey" to m?.approvalKey,
            "approvalSummary" to m?.approvalSummary, "questionKey" to m?.questionKey, "budgetPaused" to m?.budgetPaused, "error" to m?.error, "modelSilent" to m?.modelSilent,
            "approvals" to ArrayList(seenApprovals), "questions" to ArrayList(seenQuestions),
            "stopRequested" to stopRequested, "replyAtStart" to replyAtStart, "endedAt" to endedAt, "noReply" to noReply,
        )
    }

    /** Takes back what [save] gave; false (nothing changed) when [saved] isn't that. */
    @Suppress("UNCHECKED_CAST")
    fun restore(saved: Map<String, Any?>): Boolean {
        val ok = saved["seen"] is Boolean && saved["approvals"] is List<*> && saved["questions"] is List<*> && saved["noReply"] is Boolean
        if (ok) {
            last = if (saved["seen"] == true) {
                ChatRunMoment(
                    running = saved["running"] == true, replyKey = saved["replyKey"] as String?, approvalKey = saved["approvalKey"] as String?,
                    approvalSummary = saved["approvalSummary"] as? String ?: "", questionKey = saved["questionKey"] as String?,
                    budgetPaused = saved["budgetPaused"] == true, error = saved["error"] as String?, modelSilent = saved["modelSilent"] == true,
                )
            } else {
                null
            }
            seenApprovals.addAll(saved["approvals"] as List<String>)
            seenQuestions.addAll(saved["questions"] as List<String>)
            stopRequested = saved["stopRequested"] == true
            replyAtStart = saved["replyAtStart"] as String?
            endedAt = saved["endedAt"] as Long?
            noReply = saved["noReply"] == true
        }
        return ok
    }

    /** The user pressed Stop: the run's end says Stopped rather than Reply ready. Ignored when nothing runs. */
    fun userStopped() {
        if (last?.running == true) stopRequested = true
    }

    /** The event [moment] brings, if any; [now] is a monotonic clock in ms, to tell a late-saved reply from a later change. */
    fun next(moment: ChatRunMoment, now: Long = 0L): ChatStatus? {
        val before = last
        last = moment
        val newApproval = seenApprovals.firstTime(moment.approvalKey)
        val newQuestion = seenQuestions.firstTime(moment.questionKey)
        if (before == null) {
            started(moment)
            return null
        }
        if (moment.running && !before.running) started(moment)
        val ended = before.running && !moment.running
        if (ended) endedAt = now
        noteRun(before, moment, ended)
        return when {
            newApproval -> ChatStatus.NeedsApproval(moment.approvalSummary)
            newQuestion -> ChatStatus.Question
            else -> runEvent(before, moment, ended, now)
        }
    }

    /** What the run itself did between [before] and [moment]: paused, stopped, failed or replied. */
    private fun runEvent(before: ChatRunMoment, moment: ChatRunMoment, ended: Boolean, now: Long): ChatStatus? = when {
        moment.budgetPaused && !before.budgetPaused -> ChatStatus.BudgetPaused
        ended && stopRequested -> stoppedOrFailed(null)
        moment.error != null && moment.error != before.error -> stoppedOrFailed(moment.error)
        moment.modelSilent && !before.modelSilent -> ChatStatus.ModelSilent
        else -> replyReady(moment, now)
    }

    /**
     * What rules out Reply ready for this run: an error while it runs or as it ends (the runner sets the error a
     * moment before it stops), Stop, or an approval, question or budget pause still open when it ends.
     */
    private fun noteRun(before: ChatRunMoment, moment: ChatRunMoment, ended: Boolean) {
        if ((moment.running || ended) && moment.error != null) noReply = true
        val waiting = before.waitsOnUser || moment.waitsOnUser
        if (ended && (stopRequested || waiting)) noReply = true
    }

    /** A run started (or the chat opened): the reply it may end with is the one after [moment]'s. */
    private fun started(moment: ChatRunMoment) {
        replyAtStart = moment.replyKey
        endedAt = null
        stopRequested = false
        noReply = false
    }

    private fun stoppedOrFailed(error: String?): ChatStatus {
        endedAt = null
        val stopped = stopRequested
        stopRequested = false
        return if (stopped || error == null) ChatStatus.Stopped else ChatStatus.Failed(shortReason(error))
    }

    /** Reply ready once the run has ended and the transcript has a reply it didn't have when the run started. */
    private fun replyReady(moment: ChatRunMoment, now: Long): ChatStatus? {
        val ended = endedAt ?: return null
        val expired = noReply || moment.running || now - ended > REPLY_WAIT_MS
        val arrived = !expired && moment.replyKey != null && moment.replyKey != replyAtStart
        if (expired || arrived) endedAt = null
        return if (arrived) ChatStatus.ReplyReady else null
    }
}

/** An approval, a question or a budget pause is open: the run waits on the user. */
private val ChatRunMoment.waitsOnUser: Boolean get() = approvalKey != null || questionKey != null || budgetPaused

/** True the first time [key] comes; null is never news. */
private fun HashSet<String>.firstTime(key: String?): Boolean = key != null && add(key)

/** How long after a run ends its saved reply may still arrive from the database and be announced. */
internal const val REPLY_WAIT_MS = 5_000L

/** The longest reason or summary the status line reads: one short line, the banner or card has the rest. */
internal const val STATUS_REASON_CHARS = 120

/** [text]'s first non-blank line, cut to [STATUS_REASON_CHARS] with an ellipsis. */
internal fun shortReason(text: String): String {
    val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
    return if (line.length <= STATUS_REASON_CHARS) line else line.take(STATUS_REASON_CHARS - 1) + "…"
}
