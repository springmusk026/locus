package dev.locus.core.data.agent

import android.content.Context
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.agent.AgentConfig
import dev.locus.core.data.R
import dev.locus.core.linux.EngineText
import dev.locus.core.agent.AgentEvent
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import dev.locus.core.agent.AgentLoop
import dev.locus.core.agent.ApprovalGate
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.BudgetGate
import dev.locus.core.agent.BudgetLimit
import dev.locus.core.agent.BudgetMeter
import dev.locus.core.agent.Outcome
import dev.locus.core.agent.ReviewContext
import dev.locus.core.agent.recoverTranscript
import dev.locus.core.agent.tools.QuestionAnswer
import dev.locus.core.agent.tools.UserQuestion
import dev.locus.core.agent.ChatPolicy
import dev.locus.core.model.ChatMode
import dev.locus.core.model.ModeNote
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.LibraryRepository
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.FallbackChain
import dev.locus.core.model.effectiveModel
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.ondevice.OnDeviceEngines
import dev.locus.core.model.Role
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.ToolCatalog
import dev.locus.core.data.auth.ProviderAccess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.minutes

/** What the UI shows for a conversation while (and just after) the agent works on it. */
data class RunState(
    val running: Boolean = false,
    /** When the run now [running] began (wall clock), for the time on the chat's live line; null before the first. */
    val startedAt: Long? = null,
    val streamingText: String = "",
    val progress: String = "",
    val activeTool: String? = null,
    /** How far the calls running now are, by call id, when the service doing the work says so; gone when the call is over. */
    val toolProgress: Map<String, dev.locus.core.agent.ToolProgress> = emptyMap(),
    /**
     * Approval requests waiting for the user, oldest first: the chat's own agent and its helpers can each
     * be waiting at once. Helpers' requests carry [ApprovalRequest.origin].
     */
    val approvals: List<ApprovalRequest> = emptyList(),
    val error: String? = null,
    /**
     * The model failure behind [error], when it was one: provider, model, status, code, ids and the
     * scrubbed payload for the banner's Details sheet, and how often it came back (what to offer next).
     */
    val failure: dev.locus.core.agent.RunFailure? = null,
    val notice: String? = null,
    /** [progress], [notice] and [error] as data when the runner wrote them ([RunNote]), for the chat to word in the user's language. */
    val progressNote: RunNote? = null,
    val noticeNote: RunNote? = null,
    val errorNote: RunNote? = null,
    /** The last run stopped before finishing (app closed or killed); it can be continued. */
    val interrupted: Boolean = false,
    /** Follow-ups the user might send next, from the helper model; cleared when a run starts. */
    val suggestions: List<String> = emptyList(),
    /** What the model has shown of its reasoning in the current step so far (the tail, coalesced). */
    val reasoning: String = "",
    /** When the current step began thinking (wall clock); null when it hasn't. */
    val thinkingSince: Long? = null,
    /** How long it thought, once the answer or a tool call began; null while still thinking. */
    val thoughtMs: Long? = null,
    /** Calls the safety reviewer stopped in this chat, offered as "Run anyway" chips until dismissed or the next message. */
    val reviewerBlocks: List<ReviewerBlock> = emptyList(),
    /** Helpers (sub-agents) working for this chat now, including background ones after its turn ended. */
    val helpers: Int = 0,
    /**
     * Questions the agent asked with `ask_user`, oldest first, waiting for the user. Mirrors
     * [UserQuestions]; a helper's question shows in its parent chat with [UserQuestion.origin].
     */
    val questions: List<UserQuestion> = emptyList(),
    /**
     * Messages the user sent while the agent worked, oldest first: added at the next step boundary, or
     * when the turn ends. Shown when nothing runs too (after Stop, an error or a restart), to send or discard.
     */
    val queued: List<QueuedMessage> = emptyList(),
    /** The task's spend against its budget while one is set (see [dev.locus.core.agent.RunBudget]); null with no budget. */
    val budget: BudgetMeter? = null,
    /** Set while the task is paused at a budget limit, waiting for Continue or Stop. */
    val budgetPause: BudgetPause? = null,
    /** The agent loop's current step in this turn (1-based); 0 before the first. Shown as the Live Update chip ("Step 3"). */
    val step: Int = 0,
    /** This chat's run is a scheduled task's ([AgentRunner.runInBackground]), not one the user started: never a Live Update. */
    val scheduled: Boolean = false,
    /**
     * Side jobs after the last turn (title, follow-ups, saving a lesson) held because the phone is hot or
     * in battery saver ([DeferredWork]); shown as "Paused: phone is hot" with Run anyway. Null when none.
     */
    val paused: dev.locus.core.model.PauseReason? = null,
    /**
     * A summary Summarise from here wrote, waiting for the user to read, edit and use or discard it
     * (docs/design/rewind.md). In memory only; a new turn drops it.
     */
    val summaryDraft: SummaryDraft? = null,
    /**
     * Compare models (docs/design/compare-models.md): while the second model answers, how it's named
     * ("gpt-5.2 (OpenAI)"), so the chat can say whose answer is streaming and that it only reads. Null otherwise.
     */
    val comparing: String? = null,
    /**
     * Plan mode's "Run with" (docs/design/plan-run.md): while the approved plan's task runs on a model other than
     * the chat's, how that model is named ("claude-haiku-5-5 (Anthropic)"), for the live label. Null otherwise.
     */
    val planRun: String? = null,
    /**
     * While this run is on a backup model ([AgentEvent.FellBack]), that model's window, so the header's meter and the
     * context sheet measure against the model actually running (#765). Null on the chat's own model, and when the
     * backup's window is unknown ([fellBack] then says it's on a backup all the same). A new run starts on the chat's
     * own model again, so it's cleared when a run starts and when it ends.
     */
    val servedWindow: Int? = null,
    /** Whether this run moved to a backup model ([servedWindow]). */
    val fellBack: Boolean = false,
    /**
     * The checklist the agent keeps for this turn (`todo_write`), as its latest successful call wrote it; null
     * before it writes one. Shown as one segment per step in the run's Live Update ([planProgress]).
     */
    val todos: List<dev.locus.core.model.TodoItem>? = null,
    /**
     * The chat's parked approval (docs/design/approvals-waiting.md, "Parked approvals"): nobody answered its card in
     * time, so the run stopped there and waits, without the service, for the answer that resumes it. Its request is
     * also in [approvals] until it's answered; once [ParkedApproval.expired], only here, until dismissed. Null: none.
     */
    val parked: ParkedApproval? = null,
    /** What a reply had said when it stopped, or before it was started over (docs/design/half-replies.md); null: nothing. */
    val half: HalfReply? = null,
) {
    /** The request to show now (the oldest). */
    val pendingApproval: ApprovalRequest? get() = approvals.firstOrNull()

    /** The call whose parked approval can still be answered; null when none waits (answered, dismissed, expired). */
    val waitingCall: String? get() = parked?.takeUnless { it.expired }?.callId

    /** The question to show now (the oldest). */
    val pendingQuestion: UserQuestion? get() = questions.firstOrNull()
}

/**
 * A summary of the chat from a message on ([messageId], the one the user picked), written but not used yet.
 * [checkpoint] is what will be stored, its summary as the model wrote it; [leaf] is the chat's last message
 * when it was written: if the chat moved on since, the draft no longer fits and isn't used.
 */
data class SummaryDraft(val messageId: String, val leaf: String?, val checkpoint: Part.Checkpoint) {
    /** The model's summary, for the editor to start from. */
    val text: String get() = checkpoint.summary

    /** How many of the model's messages it stands in for. */
    val replaced: Int get() = checkpoint.replacedMessages
}

/**
 * What Rewind here (docs/design/rewind.md) would do from [messageId]: the [files] change tracking would put back
 * or leave, the [effects] that ran after the point and stay, and, for a message the user sent, its text
 * ([draft]) for the composer.
 */
data class RewindPreview(
    val messageId: String,
    val userMessage: Boolean,
    val files: List<dev.locus.core.data.repository.RewindFile>,
    val effects: List<dev.locus.core.agent.Rewind.Effect>,
    val draft: String?,
)

/** What a rewind did: the files' [outcome], and the [draft] to put back into the composer (a user message's text). */
data class RewindResult(val outcome: dev.locus.core.data.repository.RewindOutcome, val draft: String?)

/**
 * How one run ended ([AgentRunner.runInBackground], [AgentRunner.awaitRun]): [outcome], with [detail]
 * where it has one, the error that stopped it ([outcome] FAILED), and [text], the run's own latest
 * reply (never an earlier run's). Only a DONE run's [text] is its answer; see [endLine].
 */
data class BackgroundRun(
    val text: String?,
    val error: String?,
    val outcome: dev.locus.core.model.TaskOutcome = if (error == null) dev.locus.core.model.TaskOutcome.DONE else dev.locus.core.model.TaskOutcome.FAILED,
    val detail: String? = null,
) {
    /** The run's answer: its final reply when it finished, else null. */
    val answer: String? get() = text.takeIf { outcome == dev.locus.core.model.TaskOutcome.DONE }

    /** The user took the chat over while this scheduled run worked: it stopped at a step boundary ([TAKEN_OVER]). */
    val takenOver: Boolean get() = outcome == dev.locus.core.model.TaskOutcome.STOPPED && detail == TAKEN_OVER

    /** One line saying how a run that didn't finish ended ("Stopped: …"); null for a finished run. */
    val endLine: String? get() = when (outcome) {
        dev.locus.core.model.TaskOutcome.DONE -> null
        dev.locus.core.model.TaskOutcome.FAILED -> "Failed: ${error ?: detail ?: "unknown error"}"
        dev.locus.core.model.TaskOutcome.STOPPED -> "Stopped" + (detail?.let { ": $it" } ?: " in Locus.")
        dev.locus.core.model.TaskOutcome.BUDGET -> "Stopped: " + (detail ?: "the task reached its budget.")
        dev.locus.core.model.TaskOutcome.REFUSED -> "The model declined this request" + (detail?.let { " ($it)" }.orEmpty()) + "."
        dev.locus.core.model.TaskOutcome.STEP_LIMIT -> "Stopped at the step limit" + (detail?.let { " ($it)" }.orEmpty()) + "."
        dev.locus.core.model.TaskOutcome.INTERRUPTED -> "Stopped: Locus was closed before the task ended."
        dev.locus.core.model.TaskOutcome.TOOL_LOOP -> detail ?: "Stopped: the model kept calling tools it can't use."
        dev.locus.core.model.TaskOutcome.PARKED -> "Waiting for your approval in Locus" + (detail?.let { ": $it" } ?: ".")
    }

    /** Nothing was sent: the chat had a run going, so this one never started. */
    val busy: Boolean get() = error == BUSY

    companion object {
        internal const val BUSY = "This chat already has a task running."

        /** The [detail] of a scheduled run the user took over ([takenOver]): "Stopped: you took over the chat". */
        const val TAKEN_OVER = "you took over the chat"
    }
}

/** Why Locus starts a turn on its own, without the user's tap; what to say if Android won't let it run. */
internal enum class BackgroundStart(@param:androidx.annotation.StringRes val titleRes: Int, val notice: String) {
    HELPER(R.string.data_notif_continue_helper, "A helper finished while Locus was in the background. Continue with its report?"),
    QUEUED(R.string.data_notif_continue_queued, "Locus couldn't send your queued message while it was in the background. Continue?"),
}

/** A task paused at a budget limit: "Paused: reached the 200k-token budget for this task." ([reached] as data). */
data class BudgetPause(val limit: BudgetLimit, val message: String, val reached: dev.locus.core.agent.BudgetReached? = null)

/** A call the safety reviewer blocked; "Run anyway" runs exactly this call. */
data class ReviewerBlock(
    val callId: String,
    val toolName: String,
    /** One line saying what the call does. */
    val summary: String,
    val argumentsJson: String,
    val reason: String,
    /** The user chose Run anyway while the agent was still working; it runs at the task's next step boundary. */
    val queued: Boolean = false,
    /** The user chose Run anyway, and the task ended (Stop, an error) before the call finished: offered again, saying how far it got (#821). */
    val interruption: Interruption? = null,
    /** [summary] as data, for the chip to say in the user's language ([ApprovalRequest.summaryText]). */
    val summaryText: dev.locus.core.model.ApprovalLineText? = null,
) {
    /** How far a call the user chose to run got before its task ended. */
    enum class Interruption {
        /** Its tool never began: running it now runs it once. */
        NOT_STARTED,

        /** Its tool had begun: it may have done part of its work, so running it again may do that twice. */
        CUT_OFF,
    }
}

/**
 * Owns agent runs for the whole app, outside any screen, so a task keeps going when the user
 * navigates away or the app is backgrounded (the foreground [AgentService] keeps the process alive).
 */
@Singleton
class AgentRunner @Inject constructor(
    @param:ApplicationContext private val context: Context,
    @param:ApplicationScope private val scope: CoroutineScope,
    private val access: ProviderAccess,
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
    private val tools: ToolCatalog,
    private val library: LibraryRepository,
    private val onDevice: OnDeviceEngines,
    private val helper: HelperModel,
    private val reviewerModel: ReviewerModel,
    private val subagents: SubagentRunner,
    private val sent: SentRequests,
    private val questions: UserQuestions,
    private val usage: dev.locus.core.data.repository.UsageLog,
    private val directory: dev.locus.core.data.repository.ModelDirectory,
    private val receipts: dev.locus.core.data.repository.TaskReceiptRepository,
    private val projects: dev.locus.core.data.repository.ProjectRepository,
    private val deferred: DeferredWork,
    /** Change tracking, for Rewind here's files (docs/design/rewind.md). */
    private val changes: dev.locus.core.data.repository.ChangeRepository,
    /** What scheduled and triggered runs propose instead of doing (docs/design/needs-you.md). */
    private val proposals: dev.locus.core.data.needsyou.ProposalRepository,
) {
    /** The wall clock a parked approval's expiry is set and checked by; tests move it to stand for a sleeping phone. */
    @androidx.annotation.VisibleForTesting(otherwise = androidx.annotation.VisibleForTesting.PRIVATE)
    internal var wallClock: () -> Long = System::currentTimeMillis

    /** The task each running scheduled run belongs to, by chat: its proposals are recorded under it. */
    private val proposers = ConcurrentHashMap<String, dev.locus.core.data.needsyou.ProposalOrigin>()

    /**
     * Each chat's project folder ("" outside projects), to show undone paths as its agent sees them: set by its
     * runs, or looked up the first time a note needs it ([folderOf]). A chat with messages can't change project.
     */
    private val folders = ConcurrentHashMap<String, String>()

    private val _states = MutableStateFlow<Map<String, RunState>>(emptyMap())

    /** How each chat's current task ended so far (the last run's outcome), for its receipt record. */
    private val taskEnds = ConcurrentHashMap<String, TaskEnd>()

    /**
     * Each chat's last model failure, kept across runs (unlike [RunState.failure], which a new run clears)
     * so a Try again that fails the same way at the same point is recognised as a repeat. Dropped when a
     * run of the chat completes.
     */
    private val lastFailures = ConcurrentHashMap<String, dev.locus.core.agent.RunFailure>()

    /** The failure to show for [outcome], counted against the chat's last one; null when it wasn't a model failure. */
    internal suspend fun runFailure(
        conversationId: String,
        outcome: Outcome.Failed,
        provider: dev.locus.core.model.ProviderConfig,
        backupLimit: dev.locus.core.model.BackupLimit? = null,
    ): dev.locus.core.agent.RunFailure? {
        val error = outcome.error ?: return null
        val served = outcome.providerId?.let { settings.current().provider(it) } ?: provider
        val history = conversations.history(conversationId)
        val failure = dev.locus.core.agent.RunFailure.of(
            error = error,
            message = outcome.message,
            provider = served.name,
            model = outcome.model ?: provider.model,
            at = System.currentTimeMillis(),
            previous = lastFailures[conversationId],
            transcriptMark = history.lastOrNull()?.id,
            // Scrubbed again with the vault's values: the sheet shows it and Copy puts it on the clipboard.
            rawBody = error.rawBody?.let { access.scrubForDisplay(it) },
            contextTokens = history.lastOrNull { it.usage != null }?.usage?.context,
            // The window of the model that ran (a backup after a fallback), by the rule compaction and the meter use (#671).
            contextWindow = directory.reportedWindow(served.copy(model = outcome.model ?: served.model), settings.current()),
            overflow = outcome.overflow,
        ).copy(backupLimit = backupLimit)
        lastFailures[conversationId] = failure
        return failure
    }

    private data class TaskEnd(val outcome: dev.locus.core.model.TaskOutcome, val detail: String? = null)

    /**
     * How [conversationId]'s run ended, for its task record (the receipt) and whoever waits for it
     * ([awaitRun]): its last turn's outcome, or Stop when the job was cancelled, or the error that
     * escaped it. Nothing of it reaches the model.
     */
    private fun taskEndOf(conversationId: String, failure: Throwable?, stopped: String? = null): TaskEnd {
        val end = when (failure) {
            is kotlinx.coroutines.CancellationException -> TaskEnd(dev.locus.core.model.TaskOutcome.STOPPED, stopped)
            null -> taskEnds.remove(conversationId)
                ?: _states.value[conversationId]?.error?.let { TaskEnd(dev.locus.core.model.TaskOutcome.FAILED, it) }
                ?: TaskEnd(dev.locus.core.model.TaskOutcome.DONE)
            else -> TaskEnd(dev.locus.core.model.TaskOutcome.FAILED, failure.message ?: failure::class.java.simpleName)
        }
        taskEnds.remove(conversationId)
        return end
    }

    private fun taskEnd(outcome: Outcome): TaskEnd = when (outcome) {
        Outcome.Completed -> TaskEnd(dev.locus.core.model.TaskOutcome.DONE)
        is Outcome.Failed -> TaskEnd(dev.locus.core.model.TaskOutcome.FAILED, outcome.message)
        is Outcome.Refused -> TaskEnd(dev.locus.core.model.TaskOutcome.REFUSED, outcome.detail)
        is Outcome.StepLimitReached -> TaskEnd(dev.locus.core.model.TaskOutcome.STEP_LIMIT, "after ${outcome.steps} steps")
        is Outcome.BudgetStopped -> TaskEnd(dev.locus.core.model.TaskOutcome.BUDGET, outcome.message)
        is Outcome.ToolLoopStopped -> TaskEnd(dev.locus.core.model.TaskOutcome.TOOL_LOOP, outcome.loop.message)
        // Not done: the receipt and the notification say it stopped, and why (#524).
        is Outcome.CutOff -> TaskEnd(dev.locus.core.model.TaskOutcome.STOPPED, RunNote.CutOff(outcome.paused).detail)
        Outcome.Interrupted -> TaskEnd(dev.locus.core.model.TaskOutcome.STOPPED, BackgroundRun.TAKEN_OVER)
        is Outcome.Parked -> TaskEnd(dev.locus.core.model.TaskOutcome.PARKED, outcome.step.request.summary.lineSequence().first())
    }

    /** The one-line receipt of [conversationId]'s latest task, for a notification; null when there's none. */
    suspend fun receiptLine(conversationId: String): String? =
        receipts.latest(conversationId, _states.value[conversationId]?.waitingCall)?.let(dev.locus.core.agent.TaskReceipts::notificationLine)
    val states: StateFlow<Map<String, RunState>> = _states.asStateFlow()

    /**
     * Each chat's one run: the job holding the chat. A slot is taken only with [ConcurrentHashMap.putIfAbsent]
     * (so of callers racing on any thread exactly one gets it) and freed only by the job that holds it
     * (`remove(key, job)`), once that job's cleanup is done. A `containsKey` check elsewhere is a fast path.
     */
    private val jobs = ConcurrentHashMap<String, Job>()

    /** Jobs that hold a chat's slot without keeping the app busy: scheduled runs and branch switches. */
    private val quietJobs: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    /** Held while a run takes a chat's slot and shows itself running, and by [updateIfIdle]. */
    private val slotLock = Any()

    /**
     * Chats the user stopped (#821): Stop ([cancel]), Stop at a budget pause, or deleting the chat ([forget]). Until the
     * user goes on (a run of theirs takes the slot: Send, Continue, Regenerate, Edit, Run anyway, answering a parked
     * card), no run Locus starts by itself takes the chat ([takeSlot]): not a helper's report, a queued message or a
     * taken-over scheduled run's message. Set and checked under [slotLock]. Memory only: after a restart nothing
     * continues by itself anyway.
     */
    private val stoppedChats: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Chats whose user closed the wake-budget notice, until the budget has time again ([offerWakeNoticeAgain]). Not in
     * [RunState], which each run starts afresh ([takeSlot]): a new turn while the budget is still spent doesn't say it again.
     */
    private val wakeNoticeClosed: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Each waiting approval card's answer, by its key ([ApprovalRequest.key]: chat and call, #521). */
    private val approvals = ConcurrentHashMap<String, CompletableDeferred<dev.locus.core.agent.ApprovalReply>>()

    /** Parked approvals, saved per chat (docs/design/approvals-waiting.md, "Parked approvals"). */
    private val parkedRuns = ParkedRuns(
        java.io.File(context.noBackupFilesDir, "parked"),
        clock = { wallClock() },
        report = { title, details -> dev.locus.core.datastore.DiagnosticsLog.forApp(context).record(dev.locus.core.datastore.DiagnosticsLog.Kind.STORAGE, title, details) },
    )

    /** Runs and holds a parked approval restored at startup took the chat from (#857). */
    private val displaced = DisplacedRuns()

    /** A run that just parked, by chat, until its job's end hands the chat to a [ParkHold] ([endJob]). */
    private val parkedSteps = ConcurrentHashMap<String, dev.locus.core.agent.ParkedStep>()

    /**
     * At a run's end ([endJob]): a run that parked hands the chat to its hold (true). Not held, the call it parked on
     * is answered "not run"; so is a resumed one this run never got to.
     */
    private suspend fun handOverParked(conversationId: String, failure: Throwable?, self: Job): Boolean {
        val parkedStep = parkedSteps.remove(conversationId)
        val resumed = resuming.remove(conversationId)
        val held = parkedStep != null && failure == null && holdParked(conversationId, parkedStep, replacing = self)
        val unanswered = (parkedStep ?: resumed)?.takeIf { !held }
        if (unanswered != null) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                if (dev.locus.core.agent.ParkedApprovals.stillParked(unanswered, conversations.history(conversationId))) closeParked(conversationId, unanswered, STOPPED_WHILE_PARKED)
            }
        }
        return held
    }

    /** Whether [history] still ends on [step]'s expired result. */
    private fun expiredLast(step: dev.locus.core.agent.ParkedStep, history: List<Message>): Boolean =
        history.lastOrNull()?.toolResults?.any { it.callId == step.callId && it.content == dev.locus.core.agent.ParkedApprovals.EXPIRED } == true

    /** The answer each parked card still waits on, by its key ([ApprovalRequest.key]), from the live wait to its [ParkHold]. */
    private val parkedAnswers = ConcurrentHashMap<String, CompletableDeferred<dev.locus.core.agent.ApprovalReply>>()

    /** Each parked chat's hold: it keeps the chat's slot, without the service, until the answer, a dismissal or the expiry. */
    private val holds = ConcurrentHashMap<String, ParkHold>()

    /**
     * A parked step answered, by chat, while the run resuming it hasn't stored its results: if that run ends without
     * reaching it (no provider, Stop, an error), [endJob] answers the call so the transcript stays valid.
     */
    private val resuming = ConcurrentHashMap<String, dev.locus.core.agent.ParkedStep>()

    /** How long a card waits with its run held before the run parks; tests shorten it. */
    internal var parkAfter: kotlin.time.Duration = PARK_AFTER
    /** The user undid changes to [paths] in [conversationId]: the agent is told before its next request. */
    fun noteUndo(conversationId: String, note: UndoNote) = rewinds.noteUndo(conversationId, note)

    /** "Run anyway" on calls the safety reviewer blocked: run now, or queued for the running turn's next step boundary. */
    private val overrides = ReviewerOverrides(conversations, settings, tools, projects, this::update)

    /** Approve in Needs you (docs/design/needs-you.md). */
    private val proposalApprover = ProposalApprover(proposals, conversations, settings, tools, projects, library)

    /** A chat's slot and run state, for [proposalApprover], [compaction], [rewinds], [budgets] and [afterTurn]. */
    private val chatSlot = object : ChatSlot {
        override fun <T> hold(conversationId: String, block: suspend () -> T) = holdSlot(conversationId, block)
        override fun update(conversationId: String, transform: (RunState) -> RunState) = this@AgentRunner.update(conversationId, transform)
    }

    /** Summaries: before a turn, Compact now, and Summarise from here (docs/design/compaction.md, docs/design/rewind.md). */
    private val compaction = ChatCompaction(
        conversations, settings, tools, CompactionModels(access, onDevice, directory, usage), chatSlot,
    ) { _states.value[it]?.summaryDraft }

    /** Rewind here and the notes it and Undo leave for the agent (docs/design/rewind.md). */
    private val rewinds = ChatRewind(conversations, tools, changes, chatSlot, ::folderOf)

    /** Each running task's budget, its pauses and its Activity entries (see [dev.locus.core.agent.RunBudget]). */
    private val budgets = TaskBudgets(conversations, settings, directory, chatSlot)

    /** Title, follow-up suggestions and the lesson-saving reflection after a finished turn. */
    private val afterTurn = AfterTurnJobs(
        scope, deferred,
        TitleAndSuggestions(settings, conversations, helper, chatSlot) { jobs.containsKey(it) },
        ReflectionPass(access, library.lessonProposals, conversations, settings, tools, usage, projects, directory),
        library, chatSlot,
    )

    /** What the user sent while a chat's agent worked (steer and queue); saved per chat, see [MessageQueue]. */
    private val queue = MessageQueue(
        java.io.File(context.noBackupFilesDir, "queued"),
        writer = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "locus-queue").apply { isDaemon = true } }::execute,
        report = { title, details -> dev.locus.core.datastore.DiagnosticsLog.forApp(context).record(dev.locus.core.datastore.DiagnosticsLog.Kind.STORAGE, title, details) },
    )

    /** Replies that stopped or were started over half-written, kept for the screen (docs/design/half-replies.md). */
    private val halves = HalfReplies(
        java.io.File(context.noBackupFilesDir, HalfReplies.DIR),
        writer = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "locus-half-replies").apply { isDaemon = true } }::execute,
        report = { title, details -> dev.locus.core.datastore.DiagnosticsLog.forApp(context).record(dev.locus.core.datastore.DiagnosticsLog.Kind.STORAGE, title, details) },
    )

    /** [conversationId]'s half-written reply has no place any more. */
    private fun dropHalf(conversationId: String) {
        halves.drop(conversationId)
        update(conversationId) { it.copy(half = null) }
    }

    /** Finished background helpers' reports nobody has collected yet, saved so they outlive the process (#857). */
    private val helperReports = HelperReports(
        HelperReportFiles(
            java.io.File(context.noBackupFilesDir, "helper-reports"),
            report = { title, details -> dev.locus.core.datastore.DiagnosticsLog.forApp(context).record(dev.locus.core.datastore.DiagnosticsLog.Kind.STORAGE, title, details) },
        ),
    )

    /** What recovery found at the last start in chats that ended unfinished, so they aren't read in full again (#557). */
    private val recoveredChats = RecoveredChats(java.io.File(context.noBackupFilesDir, RecoveredChats.FILE))

    val pendingApprovals: List<ApprovalRequest> get() = _states.value.values.flatMap { it.approvals }

    /** Open `ask_user` questions across all chats, oldest first. */
    val pendingQuestions: List<UserQuestion> get() = questions.desk.pending.value

    /** Runs keeping the app busy: chats' turns plus background helpers that outlive them. */
    val activeCount: Int get() = jobs.values.count { it !in quietJobs } + subagents.engine.activeCount

    /** The helpers in [activeCount] that work for scheduled runs' chats, counted the same way (for [runNeedsCpu]). */
    val scheduledHelpersActive: Int
        get() = _states.value.filterValues { it.scheduled }.keys.sumOf { subagents.engine.activeFor(it) }

    /** Ticks when a background helper starts or its result comes in: [activeCount] changed, though [states] may not have (#534). */
    val helpersActive: kotlinx.coroutines.flow.StateFlow<Int> get() = subagents.engine.active

    /**
     * Completed once startup recovery ([recoverInterrupted]) has ended, however it ended. Everything that touches a
     * transcript waits for it first (a run, a scheduled run, a branch switch, Rewind, a summary, an approved
     * proposal), so recovery never answers a cut-off call after a message that was sent meanwhile. A run or a held
     * slot waits inside the code that frees its slot, so one cancelled meanwhile (Stop) frees it; a scheduled run
     * waits before it takes the slot, so its worker cancelled meanwhile holds nothing.
     */
    private val recovered = CompletableDeferred<Unit>()

    /** Runs first in startup recovery; tests hold recovery here, or make it fail. */
    internal var beforeRecovery: suspend () -> Unit = {}

    /** Startup recovery, then [recovered] in any case: a failed recovery (reported by the app scope) holds nothing up. */
    private suspend fun recoverAtStartup() {
        try {
            beforeRecovery()
            recoverInterrupted()
        } finally {
            recovered.complete(Unit)
        }
    }

    init {
        subagents.parent = object : SubagentParent {
            override suspend fun requestApproval(parentConversationId: String, request: ApprovalRequest) = awaitApproval(parentConversationId, request)

            override suspend fun requestReply(parentConversationId: String, request: ApprovalRequest) = awaitReply(parentConversationId, request)

            override fun unattended(parentConversationId: String) = _states.value[parentConversationId]?.scheduled == true

            override fun backgroundFinished(parentConversationId: String) {
                scope.launch { continueWithHelperReports(parentConversationId) }
            }

            // Steering the user sent a helper that finished first: queued in its chat, so it isn't lost.
            override fun notesUndelivered(parentConversationId: String, label: String, notes: List<String>) {
                notes.forEach { queue.add(parentConversationId, "For $label, which finished before it read this: $it") }
            }

            override suspend fun keepReport(state: dev.locus.core.agent.tools.SubagentState, report: String) = helperReports.keep(
                SavedHelperReport(state.agentId, state.parentConversationId, state.status.wire, report, state.finishedAt ?: System.currentTimeMillis()),
            )

            override fun dropReport(agentId: String) = helperReports.drop(listOf(agentId))

            override fun collected(callId: String, agentIds: List<String>) = helperReports.collected(callId, agentIds)
        }
        // Completed on the job's end as well: a recovery cancelled before its first line never reaches its finally.
        scope.launch { recoverAtStartup() }.invokeOnCompletion { recovered.complete(Unit) }
        // Each chat shows whether its side jobs are on hold for heat or battery saver.
        scope.launch {
            deferred.paused.collect { all ->
                (all.keys + _states.value.filterValues { it.paused != null }.keys).forEach { id ->
                    if (_states.value[id]?.paused != all[id]) update(id) { it.copy(paused = all[id]) }
                }
            }
        }
        // Each chat shows its own open questions (a helper's land in its parent chat).
        scope.launch {
            questions.desk.pending.collect { open ->
                val byChat = open.groupBy { it.chatId }
                (byChat.keys + _states.value.filterValues { it.questions.isNotEmpty() }.keys).forEach { id ->
                    val list = byChat[id].orEmpty()
                    if (_states.value[id]?.questions != list) update(id) { it.copy(questions = list) }
                }
            }
        }
        // Each chat shows its queued messages.
        scope.launch {
            queue.queued.collect { all ->
                (all.keys + _states.value.filterValues { it.queued.isNotEmpty() }.keys).forEach { id ->
                    val list = all[id].orEmpty()
                    if (_states.value[id]?.queued != list) update(id) { it.copy(queued = list) }
                }
            }
        }
        // Each chat's count of working helpers, for the notification ("Working · 2 helpers") and the chat.
        scope.launch {
            subagents.engine.states
                .map { all -> all.values.filter { it.status == dev.locus.core.model.SubagentStatus.RUNNING }.groupingBy { it.parentConversationId }.eachCount() }
                .distinctUntilChanged()
                .collect { counts ->
                    (counts.keys + _states.value.filterValues { it.helpers > 0 }.keys).forEach { id ->
                        val n = counts[id] ?: 0
                        if ((_states.value[id]?.helpers ?: 0) != n) update(id) { it.copy(helpers = n) }
                    }
                }
        }
    }

    /**
     * A background helper finished and its report wasn't collected: if the chat is idle (and the user
     * wants it), the report is added to the chat and the agent continues. A busy chat picks it up when
     * its turn ends.
     */
    private suspend fun continueWithHelperReports(conversationId: String) {
        if (!settings.current().subagentReportsContinue || jobs.containsKey(conversationId) || !hasHelperReports(conversationId)) return
        // The user stopped the chat: the reports go in it, and it offers Continue instead of going on (#821).
        if (!start(conversationId, auto = BackgroundStart.HELPER) {} && conversationId in stoppedChats) keepHelperReports(conversationId)
    }

    /**
     * Adds a stopped chat's waiting helper reports to it without running ([continueWithHelperReports]), holding its
     * slot so they never land inside a turn, and offers Continue. Stored, a report is shown and outlives the process.
     * Nothing when a run holds the chat: that run adds them when it ends. What the user does meanwhile isn't lost:
     * Continue goes once the hold ends ([resume]), and so does a message sent after the Stop ([queueBehindRun]).
     */
    private fun keepHelperReports(conversationId: String) {
        val hold = holdSlot(conversationId) {
            val reports = takeHelperReports(conversationId)
            if (reports.isNotEmpty()) {
                // Taken means collected: stored even if the hold is cancelled meanwhile.
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { appendHelperReports(conversationId, reports) }
                update(conversationId) { it.copy(interrupted = true) }
            }
        } ?: return
        scope.launch {
            hold.join()
            // Sent after the Stop, while the hold had the chat: it goes now. One queued before the Stop waits still.
            // Otherwise a report that came meanwhile is kept too.
            if (conversationId !in stoppedChats && queue.has(conversationId)) resume(conversationId, BackgroundStart.QUEUED) else continueWithHelperReports(conversationId)
        }
    }

    /** The job holding the chat for a moment without a run ([holdSlot]); null for a run, a scheduled run or a parked approval. */
    private fun briefHold(conversationId: String): Job? =
        jobs[conversationId]?.takeIf { it in quietJobs && !takeovers.containsKey(conversationId) && !holds.containsKey(conversationId) }

    /** Whether finished helpers' reports wait for [conversationId]: this process's, or ones saved before a restart. */
    private fun hasHelperReports(conversationId: String): Boolean =
        subagents.engine.hasUncollected(conversationId) || helperReports.hasLater(conversationId)

    /**
     * The reports [hasHelperReports] finds, oldest first, marked collected: whoever takes them stores them. One helper's
     * report once: this process's (a continued helper's new one) over one saved before the restart.
     */
    private fun takeHelperReports(conversationId: String): List<dev.locus.core.agent.tools.SubagentEngine.FinishedReport> {
        val live = subagents.engine.takeUncollectedReports(conversationId)
        return helperReports.takeLater(conversationId).filter { saved -> live.none { it.agentId == saved.agentId } } + live
    }

    /**
     * Adds finished helpers' reports to the chat as a note for the agent (append-only). Their saved copies ([HelperReports])
     * name the note before it's stored and go once it is, so a restart in between neither loses nor repeats them.
     */
    private suspend fun appendHelperReports(conversationId: String, finished: List<dev.locus.core.agent.tools.SubagentEngine.FinishedReport>) {
        val reports = finished.map { it.report }
        val labels = reports.mapNotNull { Regex("<subagent_report agent=\"([^\"]*)\"").find(it)?.groupValues?.get(1) }
        val note = "[From Locus, not typed by the user] " +
            (if (reports.size == 1) "A helper you started in the background finished. Its report:" else "Helpers you started in the background finished. Their reports:") +
            "\n\n${reports.joinToString("\n\n")}\n\nContinue the task with this."
        val id = UUID.randomUUID().toString()
        val agents = finished.map { it.agentId }
        helperReports.claim(agents, id)
        conversations.append(
            Message(
                id, conversationId, Role.USER,
                listOf(Part.Text("[sub-agent report] ${labels.joinToString().ifEmpty { "A helper" }} finished"), Part.Text(ModeNote.result(note))),
                System.currentTimeMillis(),
            ),
        )
        helperReports.drop(agents)
    }

    /** Queues [request] in the chat until the user answers; an unanswered request is a denial, so a forgotten phone never approves anything. */
    private suspend fun awaitApproval(conversationId: String, request: ApprovalRequest): Boolean = awaitReply(conversationId, request).answer.allowed

    /**
     * As [awaitApproval], with the user's "don't ask again" choice when the card offered one, or the reason
     * they gave when they denied it there ([denyWithReason]). The wait is part of the run, so an on-device model the
     * run used stays loaded through it ([dev.locus.core.llm.ModelRun]); once the run parks, it no longer does ([ParkHold]).
     */
    private suspend fun awaitReply(conversationId: String, request: ApprovalRequest, park: Boolean = false): dev.locus.core.agent.ApprovalReply {
        val answer = CompletableDeferred<dev.locus.core.agent.ApprovalReply>()
        approvals[request.key] = answer
        update(conversationId) { it.copy(approvals = it.approvals + request) }
        var parking = false
        return try {
            // Waiting for the user doesn't count against the task's time budget.
            val wait: suspend () -> dev.locus.core.agent.ApprovalReply = {
                if (park) {
                    // The chat's own agent: after a short live wait the run parks instead of holding the phone awake.
                    withTimeoutOrNull(parkAfter) { answer.await() } ?: run {
                        parking = true
                        parkedAnswers[request.key] = answer
                        throw dev.locus.core.agent.ApprovalParked(request)
                    }
                } else {
                    // A helper's request: its run lives inside the parent's call, so it can't park; unanswered is no.
                    withTimeoutOrNull(30.minutes) { answer.await() } ?: dev.locus.core.agent.ApprovalReply(dev.locus.core.agent.ApprovalAnswer.DENY)
                }
            }
            budgets[conversationId]?.waitingForUser(wait) ?: wait()
        } finally {
            // Parking, the card stays and its answer still arrives through [answer]: the run's end hands both to a ParkHold.
            if (!parking) {
                // Only this wait's own entry: another card can't be removed by it (#521).
                approvals.remove(request.key, answer)
                update(conversationId) { st -> st.copy(approvals = st.approvals.filterNot { it.key == request.key }) }
            }
        }
    }

    /**
     * Sends a message. While the agent works on this chat, it's queued instead (steer and queue): added
     * at the next step boundary, or as the next turn if this one ends first. Messages still queued from
     * before (after Stop or a restart) go first, in order.
     *
     * [picked] is an element the user picked in the browser (core/browser `PickedElement.forModel`): it goes
     * with the message as outside text for the model ([ModeNote.result]), never as the user's words. [note] rides on
     * the message, queued or not: [ModeNote.shared] for a draft another app shared (SharedDrafts). [quotes] are passages of
     * earlier replies the user quoted (docs/design/quote-reply.md): they go as one more result part, never as their words.
     */
    fun send(
        conversationId: String,
        text: String,
        attachments: List<Part.Attachment> = emptyList(),
        picked: String? = null,
        note: String? = null,
        quotes: List<dev.locus.core.model.QuotedPassage> = emptyList(),
    ) {
        val nothing = text.isBlank() && attachments.isEmpty() && picked == null && quotes.isEmpty()
        val results = listOfNotNull(picked, dev.locus.core.agent.QuotedReplies.forModel(quotes))
        // A read-only imported archive takes no messages, not even queued ones (see [startRun]).
        if (nothing || dev.locus.core.model.ImportedChats.isImported(conversationId)) return
        // Its place among queued messages (#857): only those queued before it go first, whatever its run waits for.
        val ticket = queue.ticket()
        val queueIt = { notes: String? -> queue.add(conversationId, text.trim(), attachments, note = notes, result = picked, quotes = quotes, ticket = ticket) }
        if (jobs.containsKey(conversationId)) {
            val takeover = takeovers[conversationId]
            if (takeover != null) {
                // A scheduled or triggered run holds the chat: sending takes it over (docs/design/scheduled-runs.md). The
                // message waits, marked, and runs as a normal turn once the run has stopped at its next step boundary.
                queueBehindRun(conversationId) { queueIt(listOfNotNull(ModeNote.TAKEN_OVER, note).joinToString("\n\n")) }
                takeOver(conversationId, takeover)
            } else {
                queueBehindRun(conversationId) { queueIt(note) }
            }
            return
        }
        // A new message moves on: earlier blocked calls are no longer offered.
        update(conversationId) { it.copy(reviewerBlocks = emptyList()) }
        val keep = keepUnsent(conversationId) { plan ->
            conversations.appendUserMessage(conversationId, text.trim(), attachments, modeNote = plan, extraNotes = listOfNotNull(note), results = results)
        }
        val started = start(conversationId, keep = keep, requeue = { queueIt(note) }) {
            if (refusesExternal(conversationId)) return@start
            // Before the context overflows, fold older turns into a summary (where the provider doesn't do it itself).
            if (compaction.needsCompaction(conversationId)) compaction.compactBeforeTurn(conversationId)
            appendQueued(conversationId, before = ticket)
            val planMode = conversations.get(conversationId)?.planMode == true
            storeSent(conversationId) {
                conversations.appendUserMessage(
                    conversationId, text.trim(), attachments,
                    modeNote = ModeNote.PLAN_MODE.takeIf { planMode },
                    extraNotes = listOfNotNull(rewinds.takeUndoNote(conversationId), note),
                    results = results,
                )
            }
            run(conversationId)
        }
        // A turn started in between: this message waits for its next step boundary.
        if (!started) queueBehindRun(conversationId) { queueIt(note) }
    }

    /**
     * Compare models (docs/design/compare-models.md): sends [text] once and has it answered twice, as two
     * sibling branches under the same user message, in one task (one budget, one receipt).
     *
     * 1. [other] answers first, read-only ([ChatPolicy.compareDenial]): it may look, never change, so it sees
     *    the workspace as it was and nothing is done twice. No backup models, no steering, no side jobs.
     * 2. The chat's own model then answers from the same user message, exactly as a normal send does (same
     *    request, same cache), with the chat's permissions. Its branch is the one shown when both are done.
     *
     * The second model failing doesn't stop the first: it's a notice ([RunNote.CompareFailed]). Stop ends both.
     * Not while the chat runs (false then): a comparison is a task of its own, never queued into another.
     * [onSent] gets the user message's id once it's stored, for "Keep this one".
     */
    fun sendCompare(
        conversationId: String,
        text: String,
        attachments: List<Part.Attachment> = emptyList(),
        other: dev.locus.core.model.ModelRef,
        picked: String? = null,
        /** As [send]'s. */
        note: String? = null,
        /** As [send]'s. */
        quotes: List<dev.locus.core.model.QuotedPassage> = emptyList(),
        onSent: suspend (userMessageId: String) -> Unit = {},
    ): Boolean {
        val nothing = text.isBlank() && attachments.isEmpty() && picked == null && quotes.isEmpty()
        val results = listOfNotNull(picked, dev.locus.core.agent.QuotedReplies.forModel(quotes))
        if (nothing || dev.locus.core.model.ImportedChats.isImported(conversationId) || jobs.containsKey(conversationId)) return false
        update(conversationId) { it.copy(reviewerBlocks = emptyList()) }
        val keep = keepUnsent(conversationId) { plan ->
            conversations.appendUserMessage(conversationId, text.trim(), attachments, modeNote = plan, extraNotes = listOfNotNull(note), results = results)
        }
        val ticket = queue.ticket()
        val requeue: suspend () -> Unit = { queue.add(conversationId, text.trim(), attachments, note = note, result = picked, quotes = quotes, ticket = ticket) }
        return start(conversationId, keep = keep, requeue = requeue) {
            if (refusesExternal(conversationId)) return@start
            if (compaction.needsCompaction(conversationId)) compaction.compactBeforeTurn(conversationId)
            appendQueued(conversationId, before = ticket)
            val planMode = conversations.get(conversationId)?.planMode == true
            val user = storeSent(conversationId) {
                conversations.appendUserMessage(
                    conversationId, text.trim(), attachments,
                    modeNote = ModeNote.PLAN_MODE.takeIf { planMode },
                    extraNotes = listOfNotNull(rewinds.takeUndoNote(conversationId), note),
                    results = results,
                )
            }
            onSent(user.id)
            try {
                run(conversationId, compare = other)
            } finally {
                update(conversationId) { it.copy(comparing = null) }
            }
            // The second model's failure is a notice: the chat's own model still answers.
            _states.value[conversationId]?.error?.let { reason ->
                val label = settings.current().provider(other.providerId)?.let { FallbackChain.label(it, other.model) } ?: other.model
                update(conversationId) { it.copy(error = null, failure = null).withNotice(RunNote.CompareFailed(label, reason)) }
            }
            // The chat's own answer starts from the same message, as a sibling of the comparison's, and never replaces it.
            dropHalf(conversationId)
            conversations.setActiveLeaf(conversationId, user.id)
            run(conversationId)
        }
    }

    /**
     * Queues a message for the chat's running turn with [add]. If that turn ended in between (after its
     * last look at the queue), nothing would pick the message up, so a turn starts with it: its run id then.
     */
    private fun queueBehindRun(conversationId: String, add: () -> Unit): String? {
        add()
        // Sent after a Stop, while the stopped run (or a scheduled run being taken over) still holds the chat: the user
        // goes on, so what's queued may go once the chat is free (#821). One queued before the Stop waits still.
        goOn(conversationId)
        return if (jobs.containsKey(conversationId)) null else resume(conversationId, auto = null)
    }

    /** The user went on in [conversationId] after a Stop: runs Locus starts by itself may take it again ([stoppedChats]). */
    private fun goOn(conversationId: String) {
        synchronized(slotLock) { stoppedChats -= conversationId }
    }

    /**
     * An external-agent chat (docs/design/unified-agent-chats.md): its messages go to the agent through
     * ExternalAgents, never into Locus's transcript or a provider request. A send that reaches the runner
     * anyway (a stale screen, a share, automation) stores nothing and runs nothing.
     */
    private suspend fun refusesExternal(conversationId: String): Boolean = conversations.get(conversationId)?.external == true

    /**
     * Starts a saved workflow as a new task (docs/design/workflows.md): its goal is the user's message
     * and its plan rides on it as a note, never in the system prompt. It isn't queued into a running
     * task, since it's a task of its own: false when the chat is busy.
     */
    fun sendWorkflow(conversationId: String, rendered: dev.locus.core.agent.workflow.RenderedWorkflow, extraNotes: List<String> = emptyList()): String? {
        if (jobs.containsKey(conversationId)) return null
        update(conversationId) { it.copy(reviewerBlocks = emptyList()) }
        val ticket = queue.ticket()
        val notes = listOfNotNull(rendered.note) + extraNotes
        val requeue: suspend () -> Unit = { queue.add(conversationId, rendered.text, note = notes.joinToString("\n\n").ifEmpty { null }, ticket = ticket) }
        return startRun(conversationId, keep = keepUnsent(conversationId) { plan -> conversations.appendUserMessage(conversationId, rendered.text, modeNote = plan, extraNotes = notes) }, requeue = requeue) {
            if (refusesExternal(conversationId)) return@startRun
            if (compaction.needsCompaction(conversationId)) compaction.compactBeforeTurn(conversationId)
            appendQueued(conversationId, before = ticket)
            val planMode = conversations.get(conversationId)?.planMode == true
            storeSent(conversationId) {
                conversations.appendUserMessage(
                    conversationId, rendered.text,
                    modeNote = ModeNote.PLAN_MODE.takeIf { planMode },
                    extraNotes = listOfNotNull(rewinds.takeUndoNote(conversationId), rendered.note) + extraNotes,
                )
            }
            // A workflow that carries its own budget (the research workflow) runs with it instead of the chat's.
            rendered.plan.budget?.let { own -> budgets.startOwn(conversationId, own) }
            run(conversationId)
        }
    }

    /**
     * Starts a task another app asked for through the automation intents (docs/design/android-bridge.md):
     * [text] goes in as the user's message with [note] ([ModeNote.external]) beside it, which taints the
     * run, so it is held to the same approvals as any chat and more. Returns the run's id for [awaitRun];
     * null when the chat is busy.
     */
    fun sendFromApp(conversationId: String, text: String, note: String): String? {
        if (text.isBlank() || jobs.containsKey(conversationId)) return null
        val ticket = queue.ticket()
        val requeue: suspend () -> Unit = { queue.add(conversationId, text.trim(), note = note, ticket = ticket) }
        return startRun(conversationId, keep = keepUnsent(conversationId) { plan -> conversations.appendUserMessage(conversationId, text.trim(), modeNote = plan, extraNotes = listOf(note)) }, requeue = requeue) {
            if (refusesExternal(conversationId)) return@startRun
            // What was queued before it goes first, as for a send (#857).
            appendQueued(conversationId, before = ticket)
            val planMode = conversations.get(conversationId)?.planMode == true
            storeSent(conversationId) {
                conversations.appendUserMessage(conversationId, text.trim(), modeNote = ModeNote.PLAN_MODE.takeIf { planMode }, extraNotes = listOf(note))
            }
            run(conversationId)
        }
    }

    /** How [sendRemote] handled a message. */
    sealed interface RemoteSend {
        /** A new task; its result comes from [awaitRun] with [run]. */
        data class Started(val run: String) : RemoteSend

        /** Joined the running task as a mid-task note. */
        data object Queued : RemoteSend

        data object Failed : RemoteSend
    }

    /**
     * A message from the Telegram bot in remote mode (docs/design/telegram-remote.md): it starts a task in
     * [conversationId], or, while one runs there, joins it as a mid-task note. Either way [note]
     * ([ModeNote.telegram]) rides on it, so the run is tainted and the text never counts as the user's.
     */
    fun sendRemote(conversationId: String, text: String, note: String): RemoteSend {
        if (text.isBlank()) return RemoteSend.Failed
        val fresh = if (jobs.containsKey(conversationId)) null else sendFromApp(conversationId, text, note)
        // Busy (or a turn won the chat a moment ago): it joins that turn as a mid-task note. If that
        // turn ended just now, the message starts the next one instead.
        val started = fresh ?: queueBehindRun(conversationId) { queue.add(conversationId, text.trim(), note = note) }
        return started?.let { RemoteSend.Started(it) } ?: RemoteSend.Queued
    }

    /** Changes a queued message's text; false when it was already sent (the caller then sends the text as a new message). */
    fun editQueued(conversationId: String, id: String, text: String): Boolean = queue.edit(conversationId, id, text)

    /** Cancels a queued message; false when it was already sent. */
    fun cancelQueued(conversationId: String, id: String): Boolean = queue.remove(conversationId, id)

    /** Throws away every queued message of the chat (Discard). */
    fun discardQueued(conversationId: String) = queue.clear(conversationId)

    /**
     * [conversationId]'s project folder ("" outside projects): from its runs, else from its project, since the
     * first note after a restart goes out before any run has set it (#434).
     */
    private suspend fun folderOf(conversationId: String): String =
        folders[conversationId] ?: projects.scopeOf(conversations.get(conversationId))?.folder.orEmpty().also { folders[conversationId] = it }

    /**
     * Adds the chat's queued messages, oldest first, as the user's messages; true if there were any. With [before] (a
     * send's ticket), only those queued before it: later ones join at the next step boundary, as during any run.
     */
    private suspend fun appendQueued(conversationId: String, before: Long = Long.MAX_VALUE): Boolean {
        val taken = queue.take(conversationId, before)
        if (taken.isEmpty()) return false
        // The user's messages (a takeover of a scheduled run among them): a task's run chat is theirs now.
        conversations.detachRun(conversationId)
        val planMode = conversations.get(conversationId)?.planMode == true
        taken.forEach { q ->
            conversations.append(q.toChatMessage(conversationId, planMode))
            queue.delivered(conversationId, q.id)
        }
        return true
    }

    /**
     * A run's step boundary: blocked calls the user chose to run anyway (run now, each result a note
     * inside the task), then the chat's queued messages, for the loop to append. Queued messages are
     * confirmed once stored (see [run]).
     */
    private suspend fun boundaryMessages(conversationId: String): List<Message> {
        val ran = overrides.runQueued(conversationId)
        val taken = queue.take(conversationId)
        val undone = rewinds.takeUndoNote(conversationId)
        if (taken.isEmpty() && undone == null) return ran
        if (taken.isNotEmpty()) conversations.detachRun(conversationId)
        val planMode = conversations.get(conversationId)?.planMode == true
        // Marked as mid-task: the agent reads it now and carries on, rather than taking it as a new task.
        val messages = taken.map { it.toChatMessage(conversationId, planMode, midTask = true) }
        // An undo rides on the last message the user queued, or joins as a note of its own (ModeNote.isAgentNote).
        val note = undone?.let { Part.Text(ModeNote.wrap(it)) }
        return ran + when {
            note == null -> messages
            messages.isEmpty() -> listOf(Message(UUID.randomUUID().toString(), conversationId, Role.USER, listOf(note), System.currentTimeMillis()))
            else -> messages.dropLast(1) + messages.last().let { it.copy(parts = it.parts + note) }
        }
    }

    /**
     * Runs the turn after [fromMessageId] (the user message or checkpoint it answered) again, as a new
     * branch beside the old reply. If the run adds nothing (no provider, an error before the first
     * step), the old branch is shown again. False when nothing started: the chat was busy (it says so).
     */
    fun regenerate(conversationId: String, fromMessageId: String): Boolean {
        if (busy(conversationId)) return false
        update(conversationId) { it.copy(reviewerBlocks = emptyList()) }
        return start(conversationId) {
            // Asked again by the user: a task's run chat is theirs now.
            conversations.detachRun(conversationId)
            val previous = conversations.activeLeaf(conversationId)
            conversations.setActiveLeaf(conversationId, fromMessageId)
            try {
                run(conversationId)
            } finally {
                // The look as well: after a Stop, Room refuses even a read from a cancelled job, and the old reply stayed hidden.
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    if (previous != null && conversations.activeLeaf(conversationId) == fromMessageId) {
                        conversations.setActiveLeaf(conversationId, previous)
                        // The new reply's text has no place beside the old one; text the old branch ended with keeps its own.
                        dropStoredHalf(conversationId)
                    }
                }
            }
        }
    }

    /**
     * Sends [text] as an edit of the user message [messageId]: a sibling of it (same attachments), so
     * the original and its replies stay as another branch. Automatic compaction waits for the next send.
     * False when nothing started (nothing to send, or the chat was busy, which it says), so the caller
     * keeps the text and the attachments (#339). The edit keeps the passages [messageId] quoted, then [quotes] (the
     * composer's) after them (docs/design/quote-reply.md, "Drafts").
     */
    fun edit(
        conversationId: String,
        messageId: String,
        text: String,
        attachments: List<Part.Attachment> = emptyList(),
        quotes: List<dev.locus.core.model.QuotedPassage> = emptyList(),
    ): Boolean {
        val nothing = text.isBlank() && attachments.isEmpty() && quotes.isEmpty()
        if (nothing || busy(conversationId)) return false
        update(conversationId) { it.copy(reviewerBlocks = emptyList()) }
        val ticket = queue.ticket()
        // Its words, should a restored parked approval take the chat first (#857): as the edit would have sent them.
        val requeue: suspend () -> Unit = {
            val original = conversations.history(conversationId).firstOrNull { it.id == messageId }
            queue.add(
                conversationId, text.trim(), (original?.attachments.orEmpty() + attachments).distinct(),
                // Another app's text stays another app's (#709).
                note = original?.let(ModeNote::anotherAppNote),
                quotes = original?.let(dev.locus.core.agent.QuotedReplies::of).orEmpty() + quotes, ticket = ticket,
            )
        }
        return start(conversationId, keep = keepEdit(conversationId, messageId, text, attachments, quotes), requeue = requeue) {
            val original = conversations.history(conversationId).firstOrNull { it.id == messageId } ?: return@start
            val planMode = conversations.get(conversationId)?.planMode == true
            storeSent(conversationId) {
                conversations.appendUserMessage(
                    conversationId, text.trim(), (original.attachments + attachments).distinct(),
                    modeNote = ModeNote.PLAN_MODE.takeIf { planMode },
                    // An edit of another app's text is still that app's (#709).
                    extraNotes = listOfNotNull(rewinds.takeUndoNote(conversationId), ModeNote.anotherAppNote(original)), replacing = messageId,
                    results = editedQuotes(original, quotes),
                )
            }
            run(conversationId)
        }
    }

    /** Whether something holds [conversationId]'s slot; the chat then says the edit or retry wasn't started (#339). */
    private fun busy(conversationId: String): Boolean =
        jobs.containsKey(conversationId).also { if (it) update(conversationId) { s -> s.withNotice(RunNote.BusyNotStarted) } }

    /**
     * Shows the branch through [messageId]. Not while the chat is running. A branch cut off mid-call
     * gets its missing results (as after a restart), and one whose last turn never finished offers Continue.
     */
    fun switchBranch(conversationId: String, messageId: String) {
        // Holds the chat's slot while it moves the transcript, so no run starts on it halfway.
        holdSlot(conversationId) { showBranch(conversationId, messageId) }
    }

    private suspend fun showBranch(conversationId: String, messageId: String) {
        if (!conversations.switchBranch(conversationId, messageId)) return
        val recovery = recoverTranscript(conversations.history(conversationId))
        if (recovery.missingResults.isNotEmpty()) {
            conversations.append(Message(UUID.randomUUID().toString(), conversationId, Role.TOOL, recovery.missingResults, System.currentTimeMillis()))
        }
        update(conversationId) {
            it.copy(
                error = null, failure = null, suggestions = emptyList(), reviewerBlocks = emptyList(),
                interrupted = recovery.unfinished,
            ).withNotice(RunNote.BranchUnfinished.takeIf { recovery.unfinished })
        }
    }

    /**
     * The user approved the plan the agent proposed: plan mode goes off for this chat (as in Claude
     * Code, approving exits plan mode) and an approval message starts the work.
     *
     * With [runOn] (plan mode's "Run with", docs/design/plan-run.md), the task the approval starts runs on that
     * model instead of the chat's: the same frozen system prompt, tool list and append-only path, the chat's
     * permissions, its own backups. When that task ends, however it ends, the chat is back on its own model.
     * A model that can't run it (provider gone, no key, no tool calling) sends nothing: the plan still waits,
     * and a notice says why.
     */
    fun approvePlan(conversationId: String, runOn: dev.locus.core.model.ModelRef? = null) {
        if (jobs.containsKey(conversationId)) return
        scope.launch {
            val conversation = conversations.get(conversationId) ?: return@launch
            val current = settings.current()
            val chat = current.provider(conversation.providerId)?.let { chatProvider(it, conversation) }
            val target = dev.locus.core.model.PlanRun.runOn(chat?.let { dev.locus.core.model.ModelRef(it.id, it.model) }, runOn)
            if (target == null || chat == null) {
                conversations.setPlanMode(conversationId, false)
                send(conversationId, dev.locus.core.model.AgentControlTools.PLAN_APPROVED)
                return@launch
            }
            val base = dev.locus.core.model.PlanRun.available(current, target)
            val label = base?.let { FallbackChain.label(it, target.model) } ?: dev.locus.core.model.ModelNames.short(target.model)
            val problem = planRunProblem(conversation, base, target)
            if (problem != null) {
                update(conversationId) { it.withNotice(RunNote.PlanRunUnavailable(label, problem.english, problem.text)) }
                return@launch
            }
            val running = PlanRunning(target, label, FallbackChain.label(chat, chat.model))
            val started = start(conversationId) {
                conversations.setPlanMode(conversationId, false)
                if (compaction.needsCompaction(conversationId)) compaction.compactBeforeTurn(conversationId)
                appendQueued(conversationId)
                // The same approval message as a normal Approve: the run model reads the plan and this, nothing rewritten.
                conversations.appendUserMessage(
                    conversationId, dev.locus.core.model.AgentControlTools.PLAN_APPROVED,
                    extraNotes = listOfNotNull(rewinds.takeUndoNote(conversationId)),
                )
                planRuns[conversationId] = running
                // The budget's cost limit applies when the run model's prices are known.
                budgets.start(conversationId, runsOn = target)
                run(conversationId)
            }
            // Another turn took the chat in between: nothing was sent, and the plan still waits.
            if (!started) update(conversationId) { it.withNotice(RunNote.PlanRunUnavailable(label, PLAN_ANOTHER_TASK.english, PLAN_ANOTHER_TASK.text)) }
        }
    }

    /**
     * Why [target] can't run an approved plan in [conversation] ([base] is its provider, null when that's gone),
     * or null when it can. Unknown tool calling doesn't stop it (docs/design/model-capabilities.md).
     */
    private suspend fun planRunProblem(
        conversation: dev.locus.core.model.Conversation,
        base: dev.locus.core.model.ProviderConfig?,
        target: dev.locus.core.model.ModelRef,
    ): dev.locus.core.data.auth.ProviderProblem? {
        if (base == null) return PLAN_PROVIDER_GONE
        val config = chatProvider(base, conversation.copy(modelOverride = target.model))
        return access.problem(config)
            ?: PLAN_NO_TOOLS.takeIf { !conversation.chatOnly && directory.capabilities(base, config.model).tools == dev.locus.core.llm.Support.NO }
    }

    /** The model running a chat's approved plan ([approvePlan]): which one, and how it and the chat's own model are named. */
    private data class PlanRunning(val ref: dev.locus.core.model.ModelRef, val label: String, val chatLabel: String)

    /** By chat: the plan's model, for the task the approval started; removed when that task ends. In memory only. */
    private val planRuns = ConcurrentHashMap<String, PlanRunning>()

    /** The running task's token budget as its requests send it (see [dev.locus.core.llm.ChatRequest.taskBudget]); null with none. */
    fun taskBudgetTokens(conversationId: String): Long? = budgets.tokens(conversationId)

    /** Summarises the chat so far into a checkpoint now (the user asked to). */
    fun compactNow(conversationId: String) {
        start(conversationId, task = false) { compaction.compactNow(conversationId) }
    }

    // ---- Summarise from here and Rewind here (docs/design/rewind.md) --------------------------------

    /**
     * Summarise from here: the chat's model summarises the model's context from [messageId] on (see
     * [dev.locus.core.agent.Compaction.from]), with the user's [instructions], into a [SummaryDraft] the user
     * reads and edits before it's used ([useSummary]). The request is the chat's next turn plus one question, so
     * it reads the prompt cache, and nothing is stored until the user uses the summary. Not while a run is going.
     */
    fun summariseFrom(conversationId: String, messageId: String, instructions: String?) {
        start(conversationId, task = false) { compaction.summariseFrom(conversationId, messageId, instructions) }
    }

    /**
     * Stores the draft summary with [text] as the user left it: a checkpoint appended at the end of the chat
     * (history stays append-only). Not used when the chat moved on since it was written, or while a run goes.
     */
    fun useSummary(conversationId: String, text: String) = compaction.useSummary(conversationId, text)

    /** Throws the draft summary away (its tokens are spent; nothing was stored). */
    fun discardSummary(conversationId: String) = compaction.discardSummary(conversationId)

    /**
     * Saves [text] as the summary of the checkpoint [checkpointId], which must be the chat's last message (the
     * model hasn't read it yet): a new checkpoint that supersedes it is appended; the old one stays stored.
     * False when it isn't the last message any more, or a run holds the chat.
     */
    suspend fun editSummary(conversationId: String, checkpointId: String, text: String): Boolean = compaction.editSummary(conversationId, checkpointId, text)

    /**
     * What Rewind here from [messageId] would do (nothing is changed): null when it isn't offered there
     * ([dev.locus.core.agent.Rewind.plan]).
     */
    suspend fun previewRewind(conversationId: String, messageId: String): RewindPreview? = rewinds.preview(conversationId, messageId)

    /**
     * Rewinds the chat to [messageId]: the workspace files the later turns changed go back (newest first, a file
     * changed since is left as it is), the chat continues from there as a new branch (the old continuation stays
     * in the tree), and the agent is told before its next request. Holds the chat's slot meanwhile. Null when it
     * isn't offered there or a run holds the chat.
     */
    suspend fun rewind(conversationId: String, messageId: String): RewindResult? = rewinds.rewind(conversationId, messageId)

    /**
     * Runs [block] holding the chat's slot without showing a run (like a branch switch), so no turn starts on the
     * chat halfway. Null when a run holds it; its result is null, [block] not run, when a parked approval restored at
     * startup took the chat while it waited for recovery ([DisplacedRuns]).
     */
    private fun <T> holdSlot(conversationId: String, block: suspend () -> T): kotlinx.coroutines.Deferred<T?>? {
        if (jobs.containsKey(conversationId)) return null
        val job = scope.async(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]!!
            try {
                recovered.await()
                // A parked approval restored at startup took the chat meanwhile (#857): busy, as if it had been back first.
                if (displaced.taken(self)) null else block()
            } finally {
                displaced.forget(self)
                jobs.remove(conversationId, self)
                quietJobs.remove(self)
            }
        }
        quietJobs += job
        val won = jobs.putIfAbsent(conversationId, job) == null
        if (won) {
            job.start()
        } else {
            quietJobs -= job
            job.cancel()
        }
        return job.takeIf { won }
    }

    /**
     * Picks up a run that was cut off (see [RunState.interrupted]) from where the transcript ends, with
     * any messages still queued (added first). Also how queued messages are sent after Stop or a restart.
     */
    fun resume(conversationId: String) {
        // Tapped while something holds the chat for a moment (a stopped chat's helper reports being stored): it goes after.
        val hold = briefHold(conversationId)
        if (resume(conversationId, auto = null) == null && hold != null) {
            goOn(conversationId)
            scope.launch {
                hold.join()
                // As a start of Locus's own, so a Stop tapped since the Continue still wins ([takeSlot]). Not when a
                // message sent meanwhile already took the chat on: there's nothing left to continue.
                if (_states.value[conversationId]?.interrupted == true || queue.has(conversationId)) resume(conversationId, BackgroundStart.QUEUED)
            }
        }
    }

    /** The run's id; null when the chat already had a turn going, or Android refused the service for an [auto] start. */
    private fun resume(conversationId: String, auto: BackgroundStart?): String? =
        startRun(conversationId, auto) {
            val added = appendQueued(conversationId)
            // Only helper reports waiting (a continuation Android refused in the background): the loop
            // below adds them and runs; running first would just ask the model again for nothing.
            val reportsOnly = !added && settings.current().subagentReportsContinue && hasHelperReports(conversationId)
            if (!reportsOnly) run(conversationId)
        }

    /** Resumes [conversationId] on its own (not on the user's tap), as after a queued message; for tests. */
    internal fun resumeAutomatically(conversationId: String) {
        resume(conversationId, BackgroundStart.QUEUED)
    }

    /**
     * Called when Android refused to start [AgentService] for a turn Locus started on its own, with the
     * chat and what to tell the user; posts "tap to continue". Replaced in tests.
     */
    internal var onBackgroundStartRefused: (conversationId: String, title: EngineText, text: EngineText) -> Unit = { id, title, text ->
        scope.launch {
            val quiet = runCatching { id in settings.current().mutedChats }.getOrDefault(false)
            AgentService.postTapToContinue(context, id, title, text, quiet)
        }
    }

    /**
     * Tells the user a run they started ended while its chat wasn't on screen (docs/design/needs-you.md, "Finished"):
     * a notification that opens the chat. Not after Stop (they were there to tap it); scheduled runs have their own
     * notification (TaskWorker). Replaced in tests.
     */
    internal var onRunFinished: (conversationId: String, end: dev.locus.core.data.attention.EndNotice, lock: dev.locus.core.data.attention.AskLock) -> Unit = { id, end, lock ->
        if (dev.locus.core.data.attention.notifyRunEnd(userStarted = true, stopped = false, onScreen = dev.locus.core.data.attention.ChatPresence.onScreen(id))) {
            AgentService.postRunFinished(context, id, end, lock)
        }
    }

    /** "Finished" for a run the user started ([task]: not a summary they asked for, nor a scheduled task's). */
    private suspend fun notifyRunEnded(conversationId: String, end: TaskEnd, task: Boolean, scheduled: Boolean) {
        // Parked: its approval's own notification says it waits; a second "finished" would say the wrong thing.
        // A reply still cut off at the output limit (#524) ends STOPPED, but nobody stopped it: it's announced like a failure.
        val silent = end.outcome in SILENT_ENDS && end.detail !in CUT_OFF_DETAILS
        if (!task || scheduled || silent) return
        val history = conversations.history(conversationId)
        val plan = dev.locus.core.agent.workflow.WorkflowRender.active(history)?.takeIf { it.id == dev.locus.core.agent.workflow.ResearchWorkflow.ID }
        val reply = history.lastOrNull { it.role == dev.locus.core.model.Role.ASSISTANT }?.text
        val notice = dev.locus.core.data.attention.runEndNotice(end.outcome, researchGoal = plan?.goal, reply = reply)
            .copy(chat = dev.locus.core.data.attention.chatNamed(conversations.get(conversationId)?.title), quiet = conversationId in settings.current().mutedChats)
        // A locked chat's notice names nothing (FinishedNotices.shown); the hook gets what would be posted.
        val lock = dev.locus.core.data.attention.AskLock.of(settings.current().appLock)
        onRunFinished(conversationId, dev.locus.core.data.attention.FinishedNotices.shown(conversationId, notice, lock), lock)
    }

    /**
     * False when the chat already has a turn going, or when Locus started it on its own ([auto]: a
     * helper's report, a queued message) and Android refused the foreground service (nothing started).
     */
    private fun start(
        conversationId: String,
        auto: BackgroundStart? = null,
        task: Boolean = true,
        keep: (suspend () -> Unit)? = null,
        requeue: (suspend () -> Unit)? = null,
        block: suspend () -> Unit,
    ): Boolean = startRun(conversationId, auto, task, keep, requeue = requeue, block = block) != null

    /**
     * As [start], returning the new run's id (for [awaitRun]) instead; null when nothing started. [keep] stores what the
     * user sent when the run ends before [block] stored it ([storeSent]), so neither Stop nor a failed write loses it.
     */
    private fun startRun(
        conversationId: String,
        auto: BackgroundStart? = null,
        task: Boolean = true,
        keep: (suspend () -> Unit)? = null,
        /** A parked run's hold whose slot this run takes over ([ParkHold]); null: the chat must be free. */
        replacing: Job? = null,
        /** Queues what the user sent instead, should a restored parked approval take the chat first ([RunRecord.requeue]). */
        requeue: (suspend () -> Unit)? = null,
        block: suspend () -> Unit,
    ): String? {
        // An imported chat is a read-only archive (docs/design/import-chats.md): nothing ever runs in it, so
        // its messages never become a provider request. Its screen offers no way to send; this is the backstop.
        if ((replacing == null && jobs.containsKey(conversationId)) || dev.locus.core.model.ImportedChats.isImported(conversationId)) return null
        val record = RunRecord(UUID.randomUUID().toString(), keep, requeue)
        // Created lazily and started only once it holds the chat's slot, so a caller that loses the race
        // runs nothing and changes nothing.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]!!
            // Its model requests belong to this run: an on-device model it used stays loaded until the job ends (#811).
            kotlinx.coroutines.withContext(dev.locus.core.llm.ModelRun(self)) {
                // Set in here: withContext throws without running this when the job is stopped already, and then the
                // cleanup below is owed.
                record.ran = true
                runJob(conversationId, record, task, self, block)
            }
        }
        val started = takeSlot(conversationId, job, replacing, automatic = auto != null, goesOn = auto == null && task) && startHeld(conversationId, auto, record, job)
        // Stopped after it started but before its first line ran, runJob never runs: its cleanup does it here.
        if (started) job.invokeOnCompletion { if (!record.ran) scope.launch(start = CoroutineStart.ATOMIC) { endUnstarted(conversationId, record, job) } }
        return if (started) record.id else null
    }

    /** A run stopped before its job's first line ([startRun]): what the user sent is kept, then the usual cleanup frees the slot. */
    private suspend fun endUnstarted(conversationId: String, record: RunRecord, self: Job) {
        try {
            keepStopped(conversationId, record, self)
        } finally {
            endJob(conversationId, record, null, kotlinx.coroutines.CancellationException("Stopped before it started"), self)
        }
    }

    /**
     * Waits for startup recovery ([recovered]). Stopped meanwhile, the run keeps what the user sent ([RunRecord.keep]),
     * as Stop leaves a run that hadn't asked the model yet: stored in the chat once recovery is done, still holding
     * the slot, so it lands after recovery's answers and before any later run.
     */
    private suspend fun awaitRecovery(conversationId: String, record: RunRecord, self: Job) {
        try {
            recovered.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            keepStopped(conversationId, record, self)
            // Always the Stop itself, whatever keeping the message did.
            throw e
        }
    }

    /**
     * Stores what the user sent with a run that ended before it did ([RunRecord.keep]), once recovery is done. Not
     * for a chat being deleted ([forget] drops it) or already gone; a failure to store it never hides the Stop. A
     * parked approval restored meanwhile took the chat ([DisplacedRuns]): nothing goes after its unanswered call, the
     * message is queued, and the Stop stays.
     */
    private suspend fun keepStopped(conversationId: String, record: RunRecord, self: Job) {
        if (record.keep == null) return
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            recovered.await()
            if (displaced.taken(self)) {
                requeueDisplaced(conversationId, record)
            } else {
                record.keep?.let { keep -> runCatching { keep() } }
                record.keep = null
            }
        }
    }

    /**
     * Stores what the user sent ([append]) in the chat, in one piece with forgetting [RunRecord.keep]: a run that ends
     * before this (Stop while an earlier turn is summarised, a write that failed) still keeps the message
     * ([keepStopped]), and one that ends after it has nothing left to keep (#873).
     */
    private suspend fun <T> storeSent(conversationId: String, append: suspend () -> T): T =
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { append().also { runRecords[conversationId]?.keep = null } }

    /**
     * What a run a restored parked approval took the chat from ([DisplacedRuns]) was sent with: queued at its place, to
     * go once the card is answered or dismissed. Nothing for a chat being deleted ([forget] dropped [RunRecord.keep]).
     * Answered meanwhile, with the chat free and not stopped, it goes now, as a message queued behind a run does.
     */
    private suspend fun requeueDisplaced(conversationId: String, record: RunRecord) {
        if (record.keep == null) return
        record.keep = null
        record.requeue?.let { requeue -> runCatching { requeue() } }
        if (conversationId !in stoppedChats && !jobs.containsKey(conversationId)) resume(conversationId, auto = null)
    }

    /** A message [append]s without running: not in an external agent's chat, with the plan-mode note a send would have. */
    private fun keepUnsent(conversationId: String, append: suspend (planNote: String?) -> Unit): suspend () -> Unit = {
        val conversation = conversations.get(conversationId)
        if (conversation != null && !conversation.external) append(ModeNote.PLAN_MODE.takeIf { conversation.planMode })
    }

    /** [edit]'s message, kept as the edit of [messageId] (the branch shown) when its run is stopped before it starts. */
    private fun keepEdit(
        conversationId: String,
        messageId: String,
        text: String,
        attachments: List<Part.Attachment>,
        quotes: List<dev.locus.core.model.QuotedPassage>,
    ): suspend () -> Unit =
        keepUnsent(conversationId) { plan ->
            val original = conversations.history(conversationId).firstOrNull { it.id == messageId } ?: return@keepUnsent
            conversations.appendUserMessage(
                conversationId, text.trim(), (original.attachments + attachments).distinct(),
                modeNote = plan, extraNotes = listOfNotNull(ModeNote.anotherAppNote(original)), replacing = messageId,
                results = editedQuotes(original, quotes),
            )
        }

    /** An edit's quotes part: the passages [original] was sent with, then the composer's [added]; none when neither has any. */
    private fun editedQuotes(original: Message, added: List<dev.locus.core.model.QuotedPassage>): List<String> =
        listOfNotNull(dev.locus.core.agent.QuotedReplies.forModel(dev.locus.core.agent.QuotedReplies.of(original) + added))

    /** What a run's [self] job does ([startRun]): [block], what's waiting after it, then the cleanup however it ended. */
    private suspend fun runJob(conversationId: String, record: RunRecord, task: Boolean, self: Job, block: suspend () -> Unit) {
        var taskId: String? = null
        var failure: Throwable? = null
        try {
            // Not before startup recovery has answered the chat's cut-off calls. Inside the try: Stop while it
            // waits ends the job through endJob, which frees the slot.
            awaitRecovery(conversationId, record, self)
            // A parked approval restored meanwhile took the chat (#857): nothing runs on its unanswered call.
            if (displaced.taken(self)) return requeueDisplaced(conversationId, record)
            // The task's record for its receipt ([task] is false for a summary the user asked for: not a task).
            taskEnds.remove(conversationId)
            taskId = if (task) receipts.begin(conversationId) else null
            // One budget for everything this job runs: the turn, and any continuation with helper reports.
            budgets.start(conversationId)
            block()
            continueWithWaiting(conversationId)
        } catch (e: Throwable) {
            failure = e
            keepStopped(conversationId, record, self)
            throw e
        } finally {
            endJob(conversationId, record, taskId, failure, self)
        }
    }

    /**
     * Calls the user ran anyway while the turn was going, reports of background helpers that finished
     * meanwhile, and messages the user queued after the last step boundary: add them now, then let the
     * agent continue. After an error, queued messages wait for the user.
     */
    private suspend fun continueWithWaiting(conversationId: String) {
        // A parked run waits for its answer: what's waiting goes on once that resumes it. Stopped at a budget pause, the
        // task doesn't go on: what's waiting stays for the user (#821).
        while (!parkedSteps.containsKey(conversationId) && conversationId !in stoppedChats) {
            val reportsContinue = settings.current().subagentReportsContinue
            // Taken with nothing that can be stopped in between, so a Stop never finds them taken and not yet tried.
            val queued = overrides.take(conversationId)
            val reports = if (reportsContinue) takeHelperReports(conversationId) else emptyList()
            val messages = _states.value[conversationId]?.error == null && queue.has(conversationId)
            if (queued.isEmpty() && reports.isEmpty() && !messages) break
            // Taken means collected: the reports are stored even when Stop comes meanwhile, or nothing would ever
            // add them (#814). Storing them never hides the Stop itself.
            val store = suspend { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { if (reports.isNotEmpty()) appendHelperReports(conversationId, reports) } }
            try {
                // The turn ended before a step boundary: they run now and start the next turn. Stopped part-way, what ran
                // is stored and the rest is offered again ([ReviewerOverrides.runTaken]).
                overrides.runTaken(conversationId, queued) { conversations.append(it) }
            } catch (e: Throwable) {
                runCatching { store() }.onFailure(e::addSuppressed)
                throw e
            }
            store()
            if (messages) appendQueued(conversationId)
            run(conversationId)
        }
    }

    /**
     * Queued messages the ending run took and never confirmed wait again, except those the chat already has: a Stop just
     * as one was stored ends the run before it is confirmed, and waiting again it would be sent twice (#873).
     */
    private suspend fun restoreTaken(conversationId: String) {
        if (!queue.hasTaken(conversationId)) return
        val inChat = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            runCatching { conversations.history(conversationId).mapTo(HashSet()) { it.id } }.getOrDefault(HashSet())
        }
        queue.restore(conversationId, inChat)
    }

    /** A run's cleanup ([runJob]): how it ended for whoever waits, its receipt, the chat's slot and state, and what comes next. */
    private suspend fun endJob(conversationId: String, record: RunRecord, taskId: String?, failure: Throwable?, self: Job) {
        // Displaced by a restored parked approval: the chat and its state are the hold's; this run only says how it ended.
        if (displaced.forget(self)) return endDisplaced(conversationId, record, failure)
        // An approved plan's model serves this task only (docs/design/plan-run.md): the chat is back on its own.
        val ranPlan = planRuns.remove(conversationId)
        val scheduled = _states.value[conversationId]?.scheduled == true
        val end = taskEndOf(conversationId, failure)
        // Whoever waits for this run hears how it ended now, before any cleanup that could fail.
        finishRecord(conversationId, record, end)
        taskId?.let { receipts.finish(it, end.outcome, end.detail) }
        // Taken for a step boundary but never stored (cancelled in between): back in the queue.
        restoreTaken(conversationId)
        // Cancelled with overrides still queued: offer them again rather than run them.
        overrides.offerAgain(conversationId, parked = parkedSteps.containsKey(conversationId))
        // Stopped before it got to the call it was started for: the card is still there to tap.
        runAnywayStarting.removeAll { it.first == conversationId }
        budgets.finish(conversationId)
        library.refresh()
        // Parked: the chat goes to its hold, in the same step, so nothing else can start on the unanswered call.
        val held = handOverParked(conversationId, failure, self)
        // The slot is held until the cleanup above is done (none of it may touch a newer run's
        // budget or overrides), and freed only if this job still holds it.
        if (!held) jobs.remove(conversationId, self)
        // Background helpers may still be asking; their requests stay. Skipped if a newer run
        // took the chat meanwhile: its state is its own. Emitted after the slot is free, so
        // AgentService sees the run gone and can stop.
        updateIfIdle(conversationId) { st ->
            st.copy(
                running = false, streamingText = "", progress = "", reasoning = "", thinkingSince = null, thoughtMs = null, activeTool = null,
                approvals = st.approvals.filter { it.origin != null || it.key == st.parked?.request?.key }, budgetPause = null, planRun = null,
                servedWindow = null, fellBack = false,
            )
                // The wake-budget notice is for a run that goes on (#711). The plan's notice is said where the user
                // looks next, unless the run ended with a notice of its own.
                .withoutWakeBudgetNotice()
                .let { s -> if (ranPlan != null && s.notice == null) s.withNotice(RunNote.PlanRunDone(ranPlan.label, ranPlan.chatLabel)) else s }
        }
        // A run the user started that ended while its chat was out of sight says so (docs/design/needs-you.md).
        // Not when a queued message starts the next turn right away: that one says so when it ends.
        // Not after Stop or an error: those wait in the chat for Send or Discard.
        val continues = self.isActive && conversationId !in stoppedChats && _states.value[conversationId]?.error == null && queue.has(conversationId)
        if (!continues) scope.launch { notifyRunEnded(conversationId, end, task = taskId != null, scheduled = scheduled) }
        // A helper that finished just as this turn ended.
        scope.launch { continueWithHelperReports(conversationId) }
        // Sent just as the turn was ending (after its last check): start the next turn with it.
        if (continues) scope.launch { resume(conversationId, BackgroundStart.QUEUED) }
    }

    /** Whoever waits for a run a restored parked approval took the chat from hears it's parked (or stopped, after Stop). */
    private fun endDisplaced(conversationId: String, record: RunRecord, failure: Throwable?) {
        val outcome = if (failure is kotlinx.coroutines.CancellationException) dev.locus.core.model.TaskOutcome.STOPPED else dev.locus.core.model.TaskOutcome.PARKED
        finishRecord(conversationId, record, TaskEnd(outcome, holds[conversationId]?.step?.request?.summary?.lineSequence()?.first()))
    }

    /**
     * The one place a run takes a chat: atomic, so of callers racing on any threads exactly one wins. Taking
     * the slot and showing the run happen together under slotLock, so an older run's last updateIfIdle lands
     * either before both or not at all. A [job] that lost is cancelled.
     *
     * A run Locus starts by itself ([automatic]) never takes a chat the user stopped ([stoppedChats]); a task the user
     * starts ([goesOn]) takes it and lifts that. Both under slotLock, as Stop sets it, so a Stop either comes first
     * (and this start loses) or finds this run holding the slot (and cancels it).
     */
    private fun takeSlot(conversationId: String, job: Job, replacing: Job? = null, automatic: Boolean = false, goesOn: Boolean = false): Boolean {
        val won = synchronized(slotLock) {
            val taken = when {
                automatic && conversationId in stoppedChats -> false
                replacing != null -> jobs.replace(conversationId, replacing, job)
                else -> jobs.putIfAbsent(conversationId, job) == null
            }
            taken.also { won ->
                if (won && goesOn) stoppedChats -= conversationId
                // Background helpers' pending approvals and count carry over into the new turn, as do queued messages.
                // A parked card doesn't: the new run is its answer, or the chat moved on after it expired.
                if (won) {
                    // The chat moves on past an expired card: its record goes too.
                    if (replacing == null && _states.value[conversationId]?.parked != null) parkedRuns.remove(conversationId)
                    update(conversationId) {
                        val approvals = it.approvals.filterNot { a -> a.key == it.parked?.request?.key }
                        RunState(running = true, startedAt = System.currentTimeMillis(), reviewerBlocks = it.reviewerBlocks, approvals = approvals, helpers = it.helpers, questions = it.questions, queued = it.queued, paused = it.paused, half = it.half)
                    }
                }
            }
        }
        if (!won) job.cancel()
        return won
    }

    /** Starts [job], which holds the chat's slot; false (the slot freed) when Android refused the service for a run Locus started on its own. */
    private fun startHeld(conversationId: String, auto: BackgroundStart?, record: RunRecord, job: Job): Boolean {
        // Only the slot's holder is the chat's current run, so only its replies are recorded as this run's.
        runRecords[conversationId] = record
        rememberRecord(record)
        if (!startService() && auto != null) {
            // Not run without the service: in the background Android would soon freeze or kill the
            // process mid-task. The chat offers Continue instead, and the user gets a notification.
            // The job never started, so its cleanup never runs: the slot is freed here, after the state
            // (freed first, a newer run could take the chat and then be shown as stopped).
            job.cancel()
            update(conversationId) { it.copy(running = false, interrupted = true).withNotice(RunNote.BackgroundRefused(helper = auto == BackgroundStart.HELPER)) }
            finishRecord(conversationId, record, TaskEnd(dev.locus.core.model.TaskOutcome.STOPPED, "Android didn't let Locus start in the background"))
            jobs.remove(conversationId, job)
            runCatching { onBackgroundStartRefused(conversationId, EngineText.Res(auto.titleRes), EngineText.Res(R.string.data_notif_continue_text)) }
            return false
        }
        job.start()
        return true
    }


    /** One run of a chat, from taking its slot to freeing it: the reply it ended with and how it ended. */
    private class RunRecord(
        val id: String,
        /** Stores the user's message when the run ends before it did so itself ([storeSent]); null when there's none, once it's stored, or dropped by [forget]. */
        @Volatile var keep: (suspend () -> Unit)? = null,
        /**
         * Queues the user's message at its place when a parked approval restored at startup took the chat from this run
         * before it started ([requeueDisplaced]); only while [keep] is there (not for a chat being deleted).
         */
        val requeue: (suspend () -> Unit)? = null,
    ) {
        /** Set by the job's first line: a job cancelled before it never ran runJob ([startRun]). */
        @Volatile var ran = false

        /** The text of this run's latest reply; null when its latest reply had none (only tool calls). */
        @Volatile var reply: String? = null
        val result = CompletableDeferred<BackgroundRun>()
    }

    /** Each chat's current run, while it holds the chat's slot. */
    private val runRecords = ConcurrentHashMap<String, RunRecord>()

    /** Recent runs by id, for [awaitRun]: bounded, since nobody may ever ask about most of them. */
    private val recentRuns = object : LinkedHashMap<String, RunRecord>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RunRecord>?) = size > RECENT_RUNS
    }

    private fun rememberRecord(record: RunRecord) = synchronized(recentRuns) { recentRuns[record.id] = record }

    /** Ends [record] with [end]: only what this run produced, never an earlier run's answer. */
    private fun finishRecord(conversationId: String, record: RunRecord, end: TaskEnd) {
        runRecords.remove(conversationId, record)
        val error = if (end.outcome == dev.locus.core.model.TaskOutcome.FAILED) _states.value[conversationId]?.error ?: end.detail else null
        record.result.complete(BackgroundRun(text = record.reply, error = error, outcome = end.outcome, detail = end.detail))
    }

    /**
     * Waits until the run [runId] ([sendFromApp], [sendWorkflow], [sendRemote]) has ended, and returns
     * how it ended with its own final reply: never a reply from an earlier or later run of the chat.
     * Null for a run this process doesn't know (too old, or from before a restart).
     */
    suspend fun awaitRun(runId: String): BackgroundRun? {
        val record = synchronized(recentRuns) { recentRuns[runId] } ?: return null
        return record.result.await()
    }

    /**
     * Starts [AgentService]. False when Android refused: on Android 12+ a foreground service can't be
     * started while the app is in the background (ForegroundServiceStartNotAllowedException, an
     * IllegalStateException), unless an exemption applies. A turn the user started from the screen
     * still runs; one Locus started on its own waits for the user (see [start]).
     */
    private fun startService(): Boolean = try {
        ContextCompat.startForegroundService(context, AgentService.intent(context))
        true
    } catch (_: IllegalStateException) {
        false
    }

    /**
     * The user's Stop for [conversationId] (the chat's Stop button; also a temporary chat left running for a day, which
     * is deleted next): its run and helpers stop, and nothing starts the chat again by itself until the user goes on
     * ([stoppedChats]).
     */
    fun cancel(conversationId: String) {
        // Stop in a scheduled run's chat: the user takes it over; it stops at its next step boundary, and its
        // worker records the end (docs/design/scheduled-runs.md). Never cancelled mid-call.
        takeovers[conversationId]?.let { takeOver(conversationId, it) }
        synchronized(slotLock) {
            // Marked before the run is cancelled, with the slot held still, so nothing slips in between ([takeSlot]).
            stoppedChats += conversationId
            // Not a scheduled run (its worker owns its end) or a branch switch.
            jobs[conversationId]?.takeIf { it !in quietJobs }?.cancel()
        }
        subagents.engine.cancelChildren(conversationId)
    }

    /**
     * The chat [conversationId] is being deleted (#338): its run and its helpers stop, messages queued in it and
     * side jobs held for it are dropped, and nothing about it is kept here. Returns once its run and then its background
     * helpers have ended (each at most [FORGET_WAIT_MS]), so the caller deletes the rows after the last write. A scheduled run's worker owns its job:
     * it is taken over and stops at its next step boundary, with nothing queued to continue.
     */
    /**
     * Whether anything of chat [conversationId] is held here now: a run or hold on its slot, its state, queued
     * messages, a takeover, a scheduled run, or a leftover of its last run. What [forget] clears: a chat with none of
     * it needs no [forget] when it's deleted (run-chat retention deletes many such at once).
     */
    fun knows(conversationId: String): Boolean =
        jobs.containsKey(conversationId) || _states.value.containsKey(conversationId) || queue.has(conversationId) ||
            takeovers.containsKey(conversationId) || scheduledRuns.containsKey(conversationId) || holds.containsKey(conversationId) ||
            folders.containsKey(conversationId) || taskEnds.containsKey(conversationId) || lastFailures.containsKey(conversationId) ||
            runRecords.containsKey(conversationId)

    suspend fun forget(conversationId: String) {
        // Nothing starts in a chat that's going, not even what its stopping run's end would start (#821).
        synchronized(slotLock) { stoppedChats += conversationId }
        wakeNoticeClosed -= conversationId
        // A run stopped before it started keeps nothing in a chat that's going.
        runRecords[conversationId]?.keep = null
        queue.clear(conversationId)
        overrides.drop(conversationId)
        takeovers[conversationId]?.let { takeOver(conversationId, it) }
        subagents.engine.cancelChildren(conversationId)
        // A parked approval goes with its chat: never answerable again.
        holds.remove(conversationId)?.let { hold ->
            approvals.remove(hold.step.request.key)
            hold.job.cancelAndJoin()
        }
        parkedRuns.remove(conversationId)
        jobs[conversationId]?.takeIf { it !in quietJobs }?.let { job ->
            job.cancel()
            kotlinx.coroutines.withTimeoutOrNull(FORGET_WAIT_MS) { job.join() }
        }
        // A scheduled or triggered run doesn't go on to its step boundary either: it stops now, waited for as long.
        scheduledRuns[conversationId]?.let { job ->
            job.cancel(dev.locus.core.agent.ChatDeleted(conversationId))
            kotlinx.coroutines.withTimeoutOrNull(FORGET_WAIT_MS) { job.join() }
        }
        // Background helpers run outside the chat's job: they get as long to store their last rows (the answers of the
        // calls they were stopped in), so none lands after the chat's rows are deleted. Also any started meanwhile.
        subagents.engine.stopChildrenAndWait(conversationId, FORGET_WAIT_MS)
        // Nor a report the stopped run's end would keep ([keepHelperReports]): none is left to take, and one being stored is waited for.
        subagents.engine.takeUncollected(conversationId)
        // Nor one saved for after a restart (#852).
        helperReports.forget(listOf(conversationId))
        briefHold(conversationId)?.let { hold -> kotlinx.coroutines.withTimeoutOrNull(FORGET_WAIT_MS) { hold.join() } }
        deferred.drop(conversationId)
        folders.remove(conversationId)
        taskEnds.remove(conversationId)
        lastFailures.remove(conversationId)
        // A run still holding the slot (a scheduled one, until its step boundary) keeps its state until it ends.
        synchronized(slotLock) { if (!jobs.containsKey(conversationId)) _states.update { it - conversationId } }
    }

    /**
     * The files kept here for chats [ids], whose rows are gone, go: queued messages, a half-written reply, a
     * parked approval, helpers' reports, what recovery found. Stops nothing ([forget] did that). False when one couldn't be deleted. Deletes
     * files on the caller's thread.
     */
    suspend fun forgetSaved(ids: Collection<String>): Boolean {
        val reports = helperReports.forget(ids)
        val parked = parkedRuns.forget(ids)
        val half = halves.forget(ids)
        val recovered = recoveredChats.forget(ids)
        return queue.forget(ids) && parked && reports && half && recovered
    }

    /** The running part of each chat's scheduled or triggered run ([deletable]): what deleting the chat stops. */
    private val scheduledRuns = ConcurrentHashMap<String, Job>()

    /**
     * Runs [block] (a scheduled run's turn) as a job that deleting the chat cancels ([forget]). Stopped so, it ends as a
     * stopped task whose chat was deleted; the worker's own coroutine goes on to record that. The job is the run's
     * [dev.locus.core.llm.ModelRun]: an on-device model it used stays loaded until it ends (#811).
     */
    private suspend fun deletable(conversationId: String, block: suspend () -> Unit) = coroutineScope {
        val job = launch { dev.locus.core.llm.asModelRun { block() } }
        scheduledRuns[conversationId] = job
        try {
            job.join()
        } finally {
            scheduledRuns.remove(conversationId, job)
        }
        if (job.isCancelled && isActive) taskEnds[conversationId] = TaskEnd(dev.locus.core.model.TaskOutcome.STOPPED, CHAT_DELETED)
    }

    /** A scheduled or triggered run the user may take over: set once they send a message or tap Stop in its chat. */
    private class Takeover {
        @Volatile var requested = false
    }

    /** The running scheduled or triggered run of each chat ([runInBackground]), for the user to take over. */
    private val takeovers = ConcurrentHashMap<String, Takeover>()

    private fun takeOver(conversationId: String, takeover: Takeover) {
        if (takeover.requested) return
        takeover.requested = true
        update(conversationId) { it.withProgress(RunNote.TakingOver) }
    }

    /**
     * After a scheduled run the user took over: their queued message runs as a normal turn (the chat's own
     * rules, not the background ones). Nothing runs if the queue is empty by then (Stop alone, or another start
     * already took the message), so the model is never asked again with nothing new.
     */
    private fun continueAfterTakeover(conversationId: String) {
        if (!queue.has(conversationId)) return
        val started = startRun(conversationId, BackgroundStart.QUEUED) {
            if (appendQueued(conversationId)) run(conversationId)
        }
        if (started != null) update(conversationId) { it.withNotice(RunNote.TookOver(message = true)) }
    }

    /** Answers the card [key] ([ApprovalRequest.key]) with Allow or Deny. */
    fun answer(key: String, approved: Boolean) = answer(key, if (approved) dev.locus.core.agent.ApprovalAnswer.ALLOW else dev.locus.core.agent.ApprovalAnswer.DENY)

    /**
     * The user's answer to an approval card, with "Allow for this chat" or "Always allow …" where the
     * card offered it; the agent loop stores that choice (docs/design/remembered-approvals.md).
     */
    fun answer(key: String, answer: dev.locus.core.agent.ApprovalAnswer) {
        deliver(key, dev.locus.core.agent.ApprovalReply(answer))
    }

    /**
     * Deny from the in-app card with the user's [reason] ("Don't email them, use Slack"), which the model
     * reads in the call's result, cleaned and capped by [dev.locus.core.agent.DenyReason]. A blank reason is
     * a plain Deny. Only the app's own card calls this: notifications, Telegram and voice answer plain Deny.
     */
    fun denyWithReason(key: String, reason: String) {
        val cleaned = dev.locus.core.agent.DenyReason.clean(reason)
        deliver(key, dev.locus.core.agent.ApprovalReply(dev.locus.core.agent.ApprovalAnswer.DENY, cleaned))
    }

    /**
     * Hands [reply] to the card [key] names ([ApprovalRequest.key]): a run's live wait, or a parked run's hold, which
     * resumes it. Of answers racing (the chat, a notification, Telegram), only the first counts. While Locus is still
     * starting (a notification's button woke it), a parked card isn't back yet: the answer waits for startup recovery.
     */
    private fun deliver(key: String, reply: dev.locus.core.agent.ApprovalReply) {
        val waiting = approvals.remove(waitingKey(key))
        if (waiting != null) {
            waiting.complete(reply)
        } else if (!recovered.isCompleted) {
            scope.launch {
                recovered.await()
                approvals.remove(waitingKey(key))?.complete(reply)
            }
        }
    }

    /**
     * [key] as [approvals] has it. A bare call id (a notification posted by a version before keys, #521) names a card
     * only while exactly one card waits on that id; with two it could be either, so it answers neither.
     */
    private fun waitingKey(key: String): String {
        if (!dev.locus.core.agent.ApprovalKeys.isBare(key)) return key
        return approvals.keys.filter { dev.locus.core.agent.ApprovalKeys.callId(it) == key }.singleOrNull() ?: key
    }

    /**
     * Dismisses [conversationId]'s parked approval without answering it: the call doesn't run, the agent reads that
     * the user dismissed it, and the task stays ended. An expired one's card just goes.
     */
    fun dismissParked(conversationId: String) {
        val hold = holds[conversationId]
        if (hold != null) {
            hold.dismissed.complete(Unit)
            return
        }
        parkedRuns.remove(conversationId)
        update(conversationId) { it.copy(parked = null) }
    }

    /** The run of [conversationId] parked on [step]: saved, and kept for its job's end to hand the chat to a hold. */
    private fun park(conversationId: String, step: dev.locus.core.agent.ParkedStep): ParkedApproval {
        parkedSteps[conversationId] = step
        return parkedRuns.park(step).copy(request = step.request)
    }

    /**
     * Puts [conversationId]'s parked [step] in a [ParkHold] that takes the chat's slot: from the run that parked
     * ([replacing], in its end) or, at startup, from nobody. False when the slot wasn't there to take.
     */
    private fun holdParked(
        conversationId: String,
        step: dev.locus.core.agent.ParkedStep,
        replacing: Job?,
        shown: ParkedApproval? = null,
        /** At startup: the hold takes the slot from whatever holds it, still waiting for recovery ([DisplacedRuns]). */
        displace: Boolean = false,
    ): Boolean {
        val card = shown ?: _states.value[conversationId]?.parked ?: return false
        val answer = parkedAnswers.remove(step.request.key) ?: approvals[step.request.key] ?: CompletableDeferred()
        val hold = ParkHold(conversationId, step, card.expiresAt, answer)
        quietJobs += hold.job
        var took: Job? = null
        val won = synchronized(slotLock) {
            when {
                replacing != null -> jobs.replace(conversationId, replacing, hold.job)
                // The card wins over what was sent before it was back, as it would have had it been back first (#857).
                displace -> {
                    took = jobs.put(conversationId, hold.job)
                    took?.let(displaced::displace)
                    true
                }
                else -> jobs.putIfAbsent(conversationId, hold.job) == null
            }
        }
        if (won) {
            holds[conversationId] = hold
            // A notification's button may have answered already (the deferred is completed): the hold sees it at once.
            if (!answer.isCompleted) approvals[step.request.key] = answer
            update(conversationId) { st ->
                val listed = st.approvals.any { it.key == step.request.key }
                val shownState = st.copy(approvals = if (listed) st.approvals else st.approvals + card.request, parked = card)
                // The run it took the chat from showed itself running; nothing runs now.
                if (took == null) shownState else shownState.copy(running = false, streamingText = "", activeTool = null).withProgress(null)
            }
            hold.job.start()
        } else {
            // Its cleanup ([ParkHold]) runs on the cancel.
            hold.job.cancel()
        }
        return won
    }

    /**
     * A parked run's hold on its chat (docs/design/approvals-waiting.md, "Parked approvals"). It holds the slot as a
     * quiet job, so the service and the wake lock see nothing running and nothing else starts on the unanswered call,
     * and waits for the answer (which resumes the run in a run of its own), a dismissal, or the expiry. Nothing runs
     * meanwhile, for up to days, so it isn't a [dev.locus.core.llm.ModelRun]: the on-device model the run used counts as
     * idle from when the run parked, and the run's live wait before parking held it (#811).
     */
    private inner class ParkHold(
        val conversationId: String,
        val step: dev.locus.core.agent.ParkedStep,
        val expiresAt: Long,
        val answer: CompletableDeferred<dev.locus.core.agent.ApprovalReply>,
    ) {
        val dismissed = CompletableDeferred<Unit>()

        /** Set once it has its answer, dismissal or expiry, before it acts on it: from then on it won't take reports kept for later. */
        @Volatile var settled = false
        val job: Job = scope.launch(start = CoroutineStart.LAZY) { hold() }.also { job ->
            // Also when it's cancelled before it started: the slot never stays taken.
            job.invokeOnCompletion {
                holds.remove(conversationId, this)
                approvals.remove(step.request.key, answer)
                quietJobs -= job
                jobs.remove(conversationId, job)
            }
        }

        private suspend fun hold() {
            // The timer stops while the phone sleeps, so the answer is checked against the wall clock too.
            val wait = (expiresAt - wallClock()).coerceAtLeast(0)
            val reply = withTimeoutOrNull(wait) {
                kotlinx.coroutines.selects.select<dev.locus.core.agent.ApprovalReply?> {
                    answer.onAwait { it }
                    dismissed.onAwait { null }
                }
            }
            settled = true
            when {
                reply != null && wallClock() < expiresAt -> resumeParked(this, reply)
                reply == null && dismissed.isCompleted -> {
                    closeParked(conversationId, step, dev.locus.core.agent.ParkedApprovals.DISMISSED)
                    // Chosen while the task waited, which won't go on now (#821).
                    overrides.offerAgain(conversationId, parked = false)
                    // Reports from before a restart go in without asking the model: the task stays ended.
                    keepLaterReports(conversationId)
                    // The user is here: what they sent meanwhile goes now. After an expiry it waits for them instead.
                    scope.launch {
                        job.join()
                        continueWithHelperReports(conversationId)
                        if (queue.has(conversationId)) resume(conversationId, BackgroundStart.QUEUED)
                    }
                }
                else -> {
                    expireParked(conversationId, step)
                    overrides.offerAgain(conversationId, parked = false)
                    keepLaterReports(conversationId)
                }
            }
        }
    }

    /**
     * Reports saved before a restart that waited for what held [conversationId] then ([HelperReports.keepForLater]): kept
     * in the chat, by whoever holds its slot, without running, and the chat offers Continue (#857).
     */
    private suspend fun keepLaterReports(conversationId: String) {
        val later = helperReports.takeLater(conversationId)
        if (later.isEmpty()) return
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { appendHelperReports(conversationId, later) }
        update(conversationId) { it.copy(interrupted = true) }
    }

    /**
     * The user answered a parked card: the record goes before the call can run (a process that dies from here on
     * never runs it twice; startup recovery answers it from the audit log), then a run takes the hold's slot and
     * goes on from the parked step with the answer.
     */
    private fun resumeParked(hold: ParkHold, reply: dev.locus.core.agent.ApprovalReply) {
        val conversationId = hold.conversationId
        if (!parkedRuns.remove(conversationId)) {
            // A record that can't be deleted would bring the card back after a restart, where a second Allow could
            // run the call again: it doesn't run at all.
            scope.launch {
                closeParked(conversationId, hold.step, STOPPED_WHILE_PARKED)
                keepLaterWhenFree(conversationId)
            }
            return
        }
        val answer = dev.locus.core.agent.ParkedAnswer(hold.step, reply)
        resuming[conversationId] = hold.step
        val started = startRun(conversationId, replacing = hold.job) { run(conversationId, resume = answer) }
        if (started == null) {
            resuming.remove(conversationId)
            // Not taken over (the chat was deleted meanwhile): leave the transcript valid.
            scope.launch {
                closeParked(conversationId, hold.step, STOPPED_WHILE_PARKED)
                keepLaterWhenFree(conversationId)
            }
        }
    }

    /**
     * Ends [step] without running it: its result says [reason], the calls after it weren't reached, and the chat's card
     * and record go. Holding the chat's slot (or from a job that held it), so nothing is appended in between.
     */
    private suspend fun closeParked(conversationId: String, step: dev.locus.core.agent.ParkedStep, reason: String) {
        parkedRuns.remove(conversationId)
        approvals.remove(step.request.key)
        parkedAnswers.remove(step.request.key)
        val history = conversations.history(conversationId)
        dev.locus.core.agent.ParkedApprovals.closing(step, history, reason, UUID.randomUUID().toString(), System.currentTimeMillis())
            ?.let { storeClosing(it) }
        update(conversationId) { st -> st.copy(approvals = st.approvals.filterNot { it.key == step.request.key }, parked = null) }
    }

    /** Stores a parked step's [closing] results. One may be a helper's report the step collected before it parked: it's in the chat now. */
    private suspend fun storeClosing(closing: Message) {
        conversations.append(closing)
        helperReports.storedIn(closing)
    }

    /** Nobody answered within [ParkedRuns.EXPIRY]: the call didn't run, the agent reads that, and the chat shows it expired. */
    private suspend fun expireParked(conversationId: String, step: dev.locus.core.agent.ParkedStep) {
        approvals.remove(step.request.key)
        val history = conversations.history(conversationId)
        dev.locus.core.agent.ParkedApprovals.closing(step, history, dev.locus.core.agent.ParkedApprovals.EXPIRED, UUID.randomUUID().toString(), System.currentTimeMillis())
            ?.let { storeClosing(it) }
        val record = parkedRuns.expire(conversationId)
        update(conversationId) { st ->
            st.copy(approvals = st.approvals.filterNot { it.key == step.request.key }, parked = (st.parked ?: record?.shown())?.copy(expired = true))
        }
    }

    /**
     * At startup ([recoverInterrupted]): each saved park whose chat still ends on its call gets its card and hold back;
     * one past its time expires now. An expired one shows until dismissed. Returns the chats left alone by recovery.
     */
    private suspend fun restoreParked(): Set<String> {
        val kept = mutableSetOf<String>()
        for (record in parkedRuns.load()) {
            val chat = record.chatId
            val step = record.step()
            val history = if (conversations.get(chat) == null) null else conversations.history(chat)
            when {
                history == null -> parkedRuns.remove(chat)
                // Its card shows until dismissed while the chat still ends on the expired result; recovery reads that
                // result as finished, so the chat isn't kept from it.
                record.expired -> if (expiredLast(step, history)) update(chat) { it.copy(parked = record.shown()) } else parkedRuns.remove(chat)
                !dev.locus.core.agent.ParkedApprovals.stillParked(step, history) -> parkedRuns.remove(chat)
                // Answered and started before the process died: recovery answers it from the audit log, never twice.
                step.callId in conversations.auditedDangling(chat, history) -> parkedRuns.remove(chat)
                holdParked(chat, step, replacing = null, shown = record.shown(), displace = true) -> kept += chat
                else -> parkedRuns.remove(chat)
            }
        }
        return kept
    }

    /** The user's answer to a budget pause: Continue (one more increment) or Stop. */
    fun answerBudget(conversationId: String, continueTask: Boolean) = budgets.answer(conversationId, continueTask)

    /** Answers the open `ask_user` question [key] ([UserQuestion.key]); false when it isn't open any more or the answer was empty. */
    fun answerQuestion(key: String, answer: QuestionAnswer): Boolean = questions.desk.answer(key, answer)

    /** A notification button: the option at [index] of the open question [key]. */
    fun answerQuestionOption(key: String, index: Int): Boolean = questions.desk.answerOption(key, index)

    /**
     * The user overrides the safety reviewer for a blocked call: it runs with exactly the arguments
     * the agent gave. While the agent works, at its next step boundary, inside the task (its result
     * joins as a note the next request sees); when the chat is idle, now, starting a turn.
     */
    fun runAnyway(conversationId: String, callId: String) {
        // The card is read after the check: once a run has got to a call, its card is gone.
        val starting = conversationId to callId in runAnywayStarting
        val block = _states.value[conversationId]?.reviewerBlocks?.firstOrNull { !starting && it.callId == callId && !it.queued } ?: return
        // No step is coming in a stopped run that's still ending, or in a moment's hold: queued there, nothing would run it.
        val ending = briefHold(conversationId) ?: jobs[conversationId]?.takeIf { it !in quietJobs && !it.isActive && !it.isCompleted }
        when {
            ending != null -> runAnywayAfter(ending, conversationId, callId)
            jobs.containsKey(conversationId) -> {
                update(conversationId) { st -> st.copy(reviewerBlocks = st.reviewerBlocks.map { if (it.callId == callId) it.copy(queued = true) else it }) }
                overrides.enqueue(conversationId, block)
                // Chosen after a Stop, while a run being taken over still holds the chat: the user goes on (#821).
                goOn(conversationId)
            }
            else -> runAnywayNow(conversationId, block)
        }
    }

    /** Run anyway in an idle chat: the call runs and starts a turn with its result. */
    private fun runAnywayNow(conversationId: String, block: ReviewerBlock) {
        // Its card goes once the run gets to it: a second tap before that must not run it twice.
        val key = conversationId to block.callId
        if (!runAnywayStarting.add(key)) return
        val started = start(conversationId) {
            // Refused (the tool is gone, or a limit now says no): the chat says why and no turn starts,
            // which would send a request ending on the assistant's last reply (#337).
            val ran = try { overrides.run(conversationId, block, midTask = false) } finally { runAnywayStarting -= key } ?: return@start
            conversations.append(ran)
            run(conversationId)
        }
        if (!started) runAnywayStarting -= key
    }

    /** Run anyway tapped while [ending] still holds the chat: once it's done, unless the user tapped Stop since. A second tap adds nothing. */
    private fun runAnywayAfter(ending: Job, conversationId: String, callId: String) {
        goOn(conversationId)
        val key = conversationId to callId
        if (!runAnywayWaiting.add(key)) return
        scope.launch {
            ending.join()
            runAnywayWaiting -= key
            if (conversationId !in stoppedChats) runAnyway(conversationId, callId)
        }
    }

    /** The calls [runAnyway] started a run for that hasn't got to them yet, by chat and call. */
    private val runAnywayStarting: MutableSet<Pair<String, String>> = ConcurrentHashMap.newKeySet()

    /** The calls [runAnywayAfter] waits to run, by chat and call. */
    private val runAnywayWaiting: MutableSet<Pair<String, String>> = ConcurrentHashMap.newKeySet()

    fun dismissReviewerBlock(conversationId: String, callId: String) =
        update(conversationId) { st -> st.copy(reviewerBlocks = st.reviewerBlocks.filterNot { it.callId == callId && !it.queued }) }

    /**
     * The day's wake-lock budget ran out while runs still work ([RunWakeLock]): every running chat that has no
     * notice of its own gets [RunNote.WakeBudgetSpent], so the user knows it may slow down with the screen off.
     * A chat that isn't running doesn't keep it, and one whose user closed it doesn't get it back ([wakeNoticeClosed]).
     */
    fun noteWakeBudgetSpent() {
        _states.update { all -> all.mapValues { (id, s) -> if (id in wakeNoticeClosed) s.withoutWakeBudgetNotice() else s.withWakeBudgetNotice() } }
    }

    /** The day's budget has real time left ([RunWakeLock]): when it runs out again, chats that closed the notice are told once more. */
    fun offerWakeNoticeAgain() = wakeNoticeClosed.clear()

    /** The budget has time again: takes [RunNote.WakeBudgetSpent] off the chats that show it, and nothing else. */
    fun clearWakeBudgetNotice() {
        _states.update { all -> all.mapValues { (_, s) -> s.withoutWakeBudgetNotice() } }
    }

    /** The user closed the chat's messages. The wake-budget notice then stays closed ([wakeNoticeClosed]), or the next state change would bring it back. */
    fun dismissMessages(conversationId: String) {
        // Before the state changes: AgentService notes the spent budget again on that very change.
        if (_states.value[conversationId]?.noticeNote == RunNote.WakeBudgetSpent) wakeNoticeClosed += conversationId
        update(conversationId) { it.copy(error = null, failure = null, notice = null, noticeNote = null, interrupted = false) }
    }

    /**
     * Approve in Needs you: runs proposal [id] once, exactly as proposed, through the same checks as a call in a chat
     * with today's settings (docs/design/needs-you.md), and adds how it went to the run's chat as a note the agent
     * reads next time. It holds the chat while it runs, so it never lands in the middle of a turn.
     */
    suspend fun approveProposal(id: String): ProposalApproval = proposalApprover.approve(id, chatSlot)

    /** Declines proposal [id] in Needs you; false when it was no longer waiting. */
    suspend fun declineProposal(id: String): Boolean = proposals.decline(id)

    /**
     * After the process was killed mid-run (update, crash, Android reclaiming memory), a transcript
     * can end with tool calls that never got results, which providers reject. Answer those calls as
     * interrupted, and mark every conversation whose last turn the agent never finished.
     */
    private suspend fun recoverInterrupted() {
        // A proposal a dead process was running may or may not have happened: it is never run again.
        runCatching { proposals.recoverInterrupted() }
        // Tasks the app was killed in the middle of end now, as interrupted, so their receipts say so.
        // Nothing has started yet: every run waits for this to end ([recovered]), so every open task is a dead process's.
        receipts.closeInterrupted { false }
        recoverQueued()
        // Before the chats are repaired: a half-written reply is only as good as its place at the chat's end.
        runCatching { halves.restore { id -> conversations.get(id)?.let { conversations.history(id) } } }.getOrDefault(emptyMap())
            .forEach { (id, half) -> update(id) { it.copy(half = half) } }
        // Parked approvals come back first, with their cards and holds; their chats' unanswered calls are theirs.
        val parkedChats = runCatching { restoreParked() }.getOrDefault(emptySet())
        // Reports background helpers finished with before the process died (#857).
        val reports = runCatching { helperReports.load() }.getOrDefault(emptyList())
        // Helpers cut off with the app keep their chat, are marked interrupted and are never offered "Continue". One
        // that had finished, its report saved, keeps how it ended.
        for (helperChat in conversations.helpersWithStatus(dev.locus.core.model.SubagentStatus.RUNNING)) {
            val ended = reports.firstOrNull { it.agentId == helperChat.id }?.status?.let(dev.locus.core.model.SubagentStatus::parse)
            if (!subagents.engine.isChild(helperChat.id)) recoverHelper(helperChat.id, ended ?: dev.locus.core.model.SubagentStatus.INTERRUPTED)
        }
        // allOnce() lists the user's chats only; hidden helper chats were handled above.
        // A chat whose last message is a finished reply has nothing to recover: it isn't read in full. Should that
        // read fail, every chat is read, as before.
        val settled = runCatching { conversations.settledChats() }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault(emptySet())
        recoveredChats.load()
        for (conversation in conversations.allOnce()) {
            // Imported archives never ran here, so there's nothing to recover (and thousands of them shouldn't slow startup).
            // A chat whose run is waiting for this ([recovered]) is recovered too, before that run touches it.
            if (dev.locus.core.model.ImportedChats.isImported(conversation.id) || conversation.id in parkedChats || conversation.id in settled) continue
            val id = conversation.id
            recoveredChats.recover(id, conversations.activeLeaf(id), known = { offerContinue(id, it) }, read = { recoverChat(id) })
        }
        recoveredChats.save()
        // After the chats' own cut-off calls were answered: what was saved for them goes in once.
        if (reports.isNotEmpty()) recoverHelperReports(reports)
    }

    /**
     * Saved reports that never reached their chat before the process died (#857): each idle chat gets one note with them
     * now, holding its slot, as a stopped chat's reports are kept: nothing runs by itself, and the chat offers Continue.
     * A chat something holds while it waits for recovery gets them where it goes on, on the branch it goes on with
     * ([keepLaterWhenFree]): a run at its end, a parked card once it's answered, dismissed or expired, a hold (Rewind, a
     * branch switch) once it's done. With reports set not to continue, they stay saved and nothing is added, as in this
     * process. One chat that fails doesn't keep the others from theirs.
     */
    private suspend fun recoverHelperReports(records: List<SavedHelperReport>) {
        if (!settings.current().subagentReportsContinue) {
            // Nobody takes them: no chat is read for them, and an old one goes, so they neither pile up nor all arrive
            // the day the setting is turned on.
            helperReports.drop(records.filter { wallClock() - it.finishedAt > ParkedRuns.EXPIRY.inWholeMilliseconds }.map { it.agentId })
            return
        }
        val due = HelperReportRecovery(conversations, helperReports).due(records)
        for ((chat, list) in due) {
            helperReports.keepForLater(chat, list)
            val before = queue.ticket()
            val marker = Job()
            quietJobs += marker
            if (jobs.putIfAbsent(chat, marker) != null) {
                quietJobs -= marker
                keepLaterWhenFree(chat)
                continue
            }
            try {
                runCatching { keepLaterReports(chat) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            } finally {
                jobs.remove(chat, marker)
                quietJobs -= marker
                marker.complete()
            }
            sendQueuedSince(chat, before)
        }
    }

    /**
     * A message sent while a report was being added ([keepLaterReports]) found the chat held and was queued: it goes now
     * (#857). Messages saved before the restart alone wait for the user, as ever ([before] is a ticket taken first).
     */
    private fun sendQueuedSince(conversationId: String, before: Long) {
        if (conversationId !in stoppedChats && queue.hasSince(conversationId, before)) resume(conversationId, auto = null)
    }

    /**
     * Queued messages survive the app being killed ([recoverInterrupted]): forget those already in their chat
     * (added just before it died) and those of deleted chats. The rest show in their chat, to send or discard.
     */
    private suspend fun recoverQueued() {
        for (chatId in queue.load()) {
            if (conversations.get(chatId) == null) {
                queue.clear(chatId)
            } else {
                queue.dropDelivered(chatId, conversations.history(chatId).mapTo(HashSet()) { it.id })
            }
        }
    }

    /**
     * Reports kept for later in [conversationId] ([HelperReports.keepForLater]), once nothing that will deliver them
     * holds the chat: a run adds them at its end (as a live report), and so does a parked card that hasn't settled yet.
     * After any other hold they're kept as a stopped chat's are ([keepLaterReports]), so none waits with nobody to add it.
     */
    private fun keepLaterWhenFree(conversationId: String) {
        if (!helperReports.hasLater(conversationId)) return
        scope.launch {
            while (helperReports.hasLater(conversationId)) {
                val holder = jobs[conversationId]
                val unsettledCard = holds[conversationId]?.let { it.job == holder && !it.settled } == true
                when {
                    holder == null -> {
                        val before = queue.ticket()
                        holdSlot(conversationId) { keepLaterReports(conversationId) }?.join()
                        sendQueuedSince(conversationId, before)
                    }
                    holder !in quietJobs || unsettledCard -> return@launch
                    else -> holder.join()
                }
            }
        }
    }

    /** A helper cut off with the app ([recoverInterrupted]): its open calls answered, marked interrupted (or as it [ended]). */
    private suspend fun recoverHelper(helperId: String, ended: dev.locus.core.model.SubagentStatus) {
        val helperHistory = conversations.history(helperId)
        // The audit log tells a call that was running from calls that never started.
        val recovery = recoverTranscript(helperHistory, conversations.auditedDangling(helperId, helperHistory))
        if (recovery.missingResults.isNotEmpty()) {
            conversations.append(Message(UUID.randomUUID().toString(), helperId, Role.TOOL, recovery.missingResults, System.currentTimeMillis()))
        }
        conversations.setHelperStatus(helperId, ended)
    }

    /**
     * A user's chat after the app was killed ([recoverInterrupted]): its open calls answered, and Continue offered if its
     * turn never finished. Whether it didn't, or null when answering calls gave the chat a new end.
     */
    private suspend fun recoverChat(conversationId: String): Boolean? {
        val history = conversations.history(conversationId)
        // A parent cut off mid agent_spawn or agent_send: say which helper it was, so the agent can pick up from there.
        val helperTools = setOf(dev.locus.core.model.SubagentTools.SPAWN, dev.locus.core.model.SubagentTools.SEND)
        val helpers = if (history.any { m -> m.toolCalls.any { it.name in helperTools } }) conversations.helpers(conversationId) else emptyList()
        val helpersByCall = helpers.associateBy { it.parentCallId }
        val helpersById = helpers.associateBy { it.id }
        val recovery = recoverTranscript(history, conversations.auditedDangling(conversationId, history)) { call ->
            when (call.name) {
                dev.locus.core.model.SubagentTools.SPAWN ->
                    helpersByCall[call.id].let { dev.locus.core.agent.tools.SubagentReport.interruptedResult(it?.id, it?.title) }
                dev.locus.core.model.SubagentTools.SEND ->
                    dev.locus.core.agent.tools.SubagentReport.sendTarget(call.argumentsJson)?.let(helpersById::get)
                        ?.let { dev.locus.core.agent.tools.SubagentReport.interruptedResult(it.id, it.title) }
                else -> null
            }
        }
        if (recovery.missingResults.isNotEmpty()) {
            conversations.append(Message(UUID.randomUUID().toString(), conversationId, Role.TOOL, recovery.missingResults, System.currentTimeMillis()))
        }
        offerContinue(conversationId, recovery.unfinished)
        return recovery.unfinished.takeIf { recovery.missingResults.isEmpty() }
    }

    private fun offerContinue(conversationId: String, unfinished: Boolean) {
        // Not when a run of the user's is waiting for recovery to take the chat on: it finishes the turn, so there's
        // nothing to Continue (and the run's own end never clears the mark).
        val waiting = jobs[conversationId]?.let { it !in quietJobs } == true
        if (unfinished && !waiting) update(conversationId) { it.copy(interrupted = true).withNotice(RunNote.ClosedMidTask) }
    }

    /**
     * [text] as a background or remote run of [conversationId] may send it to the user's reach-me channels (its final
     * answer). Once the chat has read outside content or private data, each link the address rules would hold back is
     * replaced with a plain "[link removed]" ([dev.locus.core.agent.Taint.withoutHeldLinks]), as notify_me's would be
     * in that run, since nobody is there to approve it. Then, always, it is made link-safe
     * ([dev.locus.core.agent.integrations.OutboundText]): addresses to hosts the user didn't name or set up are shown
     * as plain text. The channels check it again after cutting it, trusting the hosts left intact
     * ([dev.locus.core.agent.integrations.OutboundGuard.keepingHostsIn]). The chat's own reply is left as it is.
     */
    suspend fun forChannels(conversationId: String, text: String): String {
        val reads = ChatReads.of(conversationId, conversations, settings, tools)
        val held = dev.locus.core.agent.Taint.withoutHeldLinks(text, reads.sources, reads.privateReads, reads.trusted)
        return dev.locus.core.agent.integrations.OutboundText.neutralise(held, reads.trusted)
    }

    /**
     * Runs one turn without the foreground service, for scheduled tasks. Only read-only tools run;
     * nothing that changes files, sends data or needs approval. Returns how this run ended, with its
     * own final reply. It holds the chat's slot like any run, so nothing else (the user opening the
     * chat and sending) starts a second agent on it meanwhile; their message waits in the queue.
     */
    suspend fun runInBackground(
        conversationId: String,
        text: String,
        notes: List<String> = emptyList(),
        /** The task the run belongs to: its outward calls become proposals under it instead of being refused (docs/design/needs-you.md). */
        origin: dev.locus.core.data.needsyou.ProposalOrigin? = null,
        /** What the run is to do when that isn't the user's text (a follow-up's check, which the agent wrote): kept out of their words. */
        results: List<String> = emptyList(),
    ): BackgroundRun {
        // Not before startup recovery is done; waiting before the slot is taken, a worker cancelled meanwhile holds nothing.
        recovered.await()
        val slot = backgroundSlot(conversationId)
            ?: return BackgroundRun(text = null, error = BackgroundRun.BUSY, outcome = dev.locus.core.model.TaskOutcome.FAILED)
        val startedAt = System.currentTimeMillis()
        val record = RunRecord(UUID.randomUUID().toString())
        runRecords[conversationId] = record
        if (origin != null) proposers[conversationId] = origin
        val takeover = Takeover()
        takeovers[conversationId] = takeover
        try {
            update(conversationId) { it.copy(scheduled = true) }
            taskEnds.remove(conversationId)
            val taskId = receipts.begin(conversationId)
            var failure: Throwable? = null
            // A scheduled workflow's plan rides on the message as a note, as in a chat (docs/design/workflows.md).
            conversations.appendUserMessage(conversationId, text.trim(), extraNotes = notes, results = results, ownRun = true)
            // A scheduled run has the chat's budget too (or its workflow's own); with nobody to ask, reaching it stops the run.
            val planBudget = notes.firstNotNullOfOrNull { dev.locus.core.agent.workflow.WorkflowRender.planInNote(it) }?.budget
            budgets.start(conversationId, planBudget)
            try {
                deletable(conversationId) { run(conversationId, background = true) }
            } catch (e: Throwable) {
                failure = e
                throw e
            } finally {
                val stopped = if (failure is kotlinx.coroutines.TimeoutCancellationException) "it reached the time limit for a scheduled run" else "Android stopped the scheduled run"
                val end = taskEndOf(conversationId, failure, stopped)
                finishRecord(conversationId, record, end)
                taskId?.let { receipts.finish(it, end.outcome, end.detail) }
                budgets.finish(conversationId)
                // Helpers of a scheduled run end with it: a late report must never restart this chat as a normal (writable) turn.
                // All that still work are its own: it doesn't start while the user's do ([backgroundSlot]).
                subagents.engine.endUnattended(conversationId, startedAt)
                // No longer a scheduled run's chat: the widget, waiting chats and receipts treat it as the user's again (#341).
                update(conversationId) {
                    it.copy(running = false, scheduled = false, streamingText = "", progress = "", activeTool = null, approvals = emptyList(), servedWindow = null, fellBack = false)
                }
                library.refresh()
            }
        } finally {
            runRecords.remove(conversationId, record)
            proposers.remove(conversationId)
            takeovers.remove(conversationId, takeover)
            jobs.remove(conversationId, slot)
            quietJobs -= slot
            slot.complete()
            // The user took over: their message, queued meanwhile, now runs as a normal turn.
            if (takeover.requested) continueAfterTakeover(conversationId)
            // A report of the user's own helpers that was waiting: nothing could hand it over while this run had the chat.
            else scope.launch { continueWithHelperReports(conversationId) }
        }
        return record.result.await()
    }

    /**
     * Takes [conversationId]'s slot for a run nobody attends, or null when the chat is busy: a run has it, or helpers the
     * user's last turn started still work for it (their reports are that turn's, and this run's end stops its helpers).
     */
    private fun backgroundSlot(conversationId: String): kotlinx.coroutines.CompletableJob? {
        // A marker for the slot: not cancelled by Stop (the worker owns this run's end), not counted as busy.
        val slot = Job()
        quietJobs += slot
        val taken = jobs.putIfAbsent(conversationId, slot) == null
        if (taken && subagents.engine.activeFor(conversationId) == 0) return slot
        if (taken) {
            jobs.remove(conversationId, slot)
            // One that ended in this moment found the slot taken.
            scope.launch { continueWithHelperReports(conversationId) }
        }
        quietJobs -= slot
        return null
    }

    /**
     * One turn of [conversationId] from its active leaf. With [compare], the turn is a comparison's second
     * answer ([sendCompare]): that model instead of the chat's, read-only, with no backups, steering or side jobs.
     * Everything else (the frozen system prompt, the tool list, the path) is the chat's, as for any turn.
     */
    private suspend fun run(
        conversationId: String,
        background: Boolean = false,
        compare: dev.locus.core.model.ModelRef? = null,
        resume: dev.locus.core.agent.ParkedAnswer? = null,
    ) {
        // Parked earlier in this job: the transcript ends on the parked call, so nothing more runs until it's answered.
        // An external agent's chat is the agent's (docs/design/unified-agent-chats.md): Locus's loop never runs in it.
        val conversation = conversations.get(conversationId)?.takeUnless { it.external || parkedSteps.containsKey(conversationId) } ?: return
        val turn = prepareTurn(conversationId, conversation, background, compare) ?: return
        // Read once for the turn: the workflow, the reviewer and the model's context all come from the same transcript.
        val history = conversations.history(conversationId)
        val loop = turnLoop(conversationId, turn, history)
        val half = halves.turn(conversationId, history, _states.value[conversationId]?.half, saved = !conversation.temporary)
        val events = TurnEvents(conversationId, turn.provider, turn.backups, half)
        // Each turn starts on its own model: a backup an earlier turn of this job fell back to no longer serves (#765).
        update(conversationId) { it.copy(servedWindow = null, fellBack = false, half = half.half) }
        streamTurn(conversation, loop, events, modelContext(history), resume)

        // Side jobs aren't urgent: while the phone is hot or in battery saver they wait (DeferredWork).
        if (events.completed && !turn.readOnly && compare == null) afterTurn.schedule(conversation, turn.provider, turn.current, events.toolsUsed)
    }

    /** What a turn of [conversation] runs on ([prepareTurn]): [base] is the provider before the chat's model and effort. */
    private data class Turn(
        val conversation: dev.locus.core.model.Conversation,
        val current: dev.locus.core.model.AppSettings,
        val background: Boolean,
        val compare: dev.locus.core.model.ModelRef?,
        val readOnly: Boolean,
        val base: dev.locus.core.model.ProviderConfig,
        val provider: dev.locus.core.model.ProviderConfig,
        /** The backups it may move to, as the chat and its project allow ([TurnBackups]). */
        val backups: TurnBackups,
    )

    /**
     * The settings a turn reads once, whether it may write, and the model it runs on. Null when it can't
     * start (its provider is gone or isn't ready): the chat shows why, and the task ends as failed.
     */
    private suspend fun prepareTurn(
        conversationId: String,
        conversation: dev.locus.core.model.Conversation,
        background: Boolean,
        compare: dev.locus.core.model.ModelRef?,
    ): Turn? {
        // Nobody waits for a scheduled run, so it never pays for fast mode.
        val current = settings.current().let { if (background) dev.locus.core.model.FastMode.without(it) else it }
        // A scheduled run, or the Telegram chat under its default rules (docs/design/telegram-remote.md):
        // read-only, nothing that asks. The Telegram chat can still be steered, since someone is there.
        val readOnly = background || current.telegramRemote.lockedChat(conversationId)
        // An approved plan's task on the model the user picked for it (docs/design/plan-run.md). Its provider
        // must still be there: it never falls back to another provider the way a chat's own does.
        val planRun = if (compare == null && !background) planRuns[conversationId] else null
        val base = turnBase(conversationId, conversation, current, planRun, compare) ?: return null
        return readyProvider(conversationId, conversation, base, planRun, compare)?.let { provider ->
            // Read again before each switch, so a choice narrowed mid-run applies at once (docs/design/fallbacks.md).
            val now = suspend { BackupsNow(settings.current(), conversations.get(conversationId)?.projectId) }
            Turn(conversation, current, background, compare, readOnly, base, provider, TurnBackups.of(current, provider, conversation, compare, now))
        }
    }

    /** The provider a turn starts from: the plan's, the comparison's or the chat's; null (and said so) when it's gone. */
    private fun turnBase(
        conversationId: String,
        conversation: dev.locus.core.model.Conversation,
        current: dev.locus.core.model.AppSettings,
        planRun: PlanRunning?,
        compare: dev.locus.core.model.ModelRef?,
    ): dev.locus.core.model.ProviderConfig? {
        val base = if (planRun != null) dev.locus.core.model.PlanRun.available(current, planRun.ref) else current.provider(compare?.providerId ?: conversation.providerId)
        if (base == null) {
            val note = if (planRun != null) RunNote.PlanRunUnavailable(planRun.label, PLAN_PROVIDER_GONE.english, PLAN_PROVIDER_GONE.text) else RunNote.NoProvider
            taskEnds[conversationId] = TaskEnd(dev.locus.core.model.TaskOutcome.FAILED, note.english)
            update(conversationId) { it.withError(note) }
        }
        return base
    }

    /** [base] with the turn's model and the chat's effort, shown on the chat; null (and said so) when it isn't ready. */
    private suspend fun readyProvider(
        conversationId: String,
        conversation: dev.locus.core.model.Conversation,
        base: dev.locus.core.model.ProviderConfig,
        planRun: PlanRunning?,
        compare: dev.locus.core.model.ModelRef?,
    ): dev.locus.core.model.ProviderConfig? {
        // The comparison's or the plan's model, with the chat's own effort mapped to its format.
        val provider = chatProvider(
            base,
            when {
                compare != null -> conversation.copy(modelOverride = compare.model)
                planRun != null -> conversation.copy(modelOverride = planRun.ref.model)
                else -> conversation
            },
        )
        if (compare != null) update(conversationId) { it.copy(comparing = FallbackChain.label(provider, provider.model)) }
        if (planRun != null) update(conversationId) { it.copy(planRun = planRun.label) }
        val problem = access.problem(provider) ?: return provider
        taskEnds[conversationId] = TaskEnd(dev.locus.core.model.TaskOutcome.FAILED, problem.english)
        update(conversationId) { it.withError(RunNote.ProviderNotReady(problem)) }
        return null
    }

    /** Approvals a chat's turn asks for, on its chat. [park]: the run may park ([ApprovalParked]); not a background run's. */
    private inner class ChatGate(private val conversationId: String, private val park: Boolean) : ApprovalGate {
        override suspend fun request(request: ApprovalRequest) = reply(request).answer.allowed
        override suspend fun answer(request: ApprovalRequest) = reply(request).answer
        override suspend fun reply(request: ApprovalRequest) = awaitReply(conversationId, request, park = park && request.origin == null)
    }

    /** The model that actually got a turn's latest request, after any fallback: what "What was sent" shows. */
    private class Served(var model: dev.locus.core.llm.ChatModel, var provider: dev.locus.core.model.ProviderConfig)

    /** What [turnLoop] works out before it configures the loop ([turnConfig]). */
    private class LoopInputs(
        val chatScope: dev.locus.core.model.ChatScopeSpec?,
        val workflowPlan: dev.locus.core.agent.workflow.WorkflowPlan?,
        val reviewer: dev.locus.core.agent.ReviewerSetup?,
        val fallbacks: List<dev.locus.core.agent.FallbackModel>,
        val served: Served,
    )

    /** The agent loop for [turn]: the chat's project, workflow, reviewer, model and backups, and its [AgentConfig]. */
    private suspend fun turnLoop(conversationId: String, turn: Turn, history: List<Message>): AgentLoop {
        val conversation = turn.conversation
        val provider = turn.provider
        val gate = ChatGate(conversationId, park = !turn.background)
        val chatScope = projects.scopeOf(conversation)
        // A saved workflow's run: its declared tools and approval points add approvals (docs/design/workflows.md).
        val workflowPlan = dev.locus.core.agent.workflow.WorkflowRender.active(history)
        folders[conversationId] = chatScope?.folder.orEmpty()
        // A new turn: the per-turn helper limits start over.
        subagents.engine.beginTurn(conversationId)
        val model = if (provider.format == ApiFormat.ON_DEVICE) onDevice.chatModel(provider.model) else access.chatModel(provider, conversationId = conversationId)
        val served = Served(model, provider)
        val reviewer = if (turn.readOnly) null else turnReviewer(conversationId, served, turn.current, history)
        val fallbacks = turnFallbacks(turn, served)
        // The global policy with the chat's project's overlay (docs/design/projects.md).
        val permissions = RunPolicy(tools, turn.current, conversation.projectId, settings::current)
        return AgentLoop(
            model = model,
            // Fixed when the chat was created (see ToolCatalog.forChat), so the cached prefix holds.
            tools = tools.forChat(conversation),
            policyFor = permissions::policy,
            gate = gate,
            store = conversations,
            config = turnConfig(conversationId, turn, LoopInputs(chatScope, workflowPlan, reviewer, fallbacks, served)),
            ids = { UUID.randomUUID().toString() },
            denialFor = permissions::denial,
            askedByChoice = permissions::askedByChoice,
        )
    }

    /** The reviewer from now on, when the user turned Auto on or off since the run took up mode [was]; null: no change. */
    private suspend fun autoChanged(
        conversationId: String,
        served: Served,
        was: dev.locus.core.model.ReviewerMode,
    ): dev.locus.core.agent.ReviewerChange? {
        val auto = dev.locus.core.model.ReviewerMode.AUTO
        val current = settings.current()
        return if ((was == auto) == (current.reviewerMode == auto)) {
            null
        } else {
            dev.locus.core.agent.ReviewerChange(turnReviewer(conversationId, served, current, conversations.history(conversationId)))
        }
    }

    /**
     * The safety reviewer by [current]: never for read-only background runs. Without a model it may use (an on-device chat, or none
     * set up), or while the saved keys it must not be sent can't be read, what it would check comes to the user
     * ([ReviewerModel.reviewerOrAsk]), never runs unchecked.
     */
    private suspend fun turnReviewer(
        conversationId: String,
        served: Served,
        current: dev.locus.core.model.AppSettings,
        history: List<Message>,
    ): dev.locus.core.agent.ReviewerSetup? =
        if (current.reviewerMode == dev.locus.core.model.ReviewerMode.OFF) {
            null
        } else {
            val auto = current.reviewerMode == dev.locus.core.model.ReviewerMode.AUTO
            val known = reviewerModel.scrubber()
            val scrubber = known ?: dev.locus.core.agent.SecretScrubber()
            reviewerModel.reviewerOrAsk(conversationId) { served.provider }.let {
                dev.locus.core.agent.ReviewerSetup(
                    reviewer = if (known != null || it is dev.locus.core.agent.NoReviewer) it else dev.locus.core.agent.NoReviewer(onDevice = false),
                    mode = current.reviewerMode,
                    allowOutward = current.reviewerApprovesOutward,
                    // From the full history: what the user typed before a compaction still counts, the summary never does.
                    // What they left out of the context asks for nothing any more.
                    trustedMessages = dev.locus.core.agent.trustedUserMessages(dev.locus.core.agent.LeftOut.standing(history, current.leftOut[conversationId]), if (auto) ReviewContext.AUTO_USER_MESSAGES else ReviewContext.USER_MESSAGES, scrubber::scrub),
                    // Nobody is asked instead, so a slow model gets longer.
                    timeoutMs = if (auto) dev.locus.core.agent.ReviewerSetup.AUTO_TIMEOUT_MS else REVIEW_TIMEOUT_MS,
                    scrubber = scrubber,
                )
            }
        }

    /**
     * The fallback chain (Settings → Models → Backup models): the same request, on the next model. Each
     * backup carries what's known of it, so one that can't serve this chat (no vision with images in it, a
     * window smaller than the context so far) is skipped (docs/design/model-capabilities.md). A comparison
     * is that model or nothing: no backups. A backup that opens becomes [served].
     */
    private suspend fun turnFallbacks(turn: Turn, served: Served): List<dev.locus.core.agent.FallbackModel> =
        if (turn.compare != null) {
            emptyList()
        } else {
            turn.backups.chain.map { (backup, backupModel) ->
                val config = chatProvider(backup, turn.conversation.copy(modelOverride = backupModel))
                dev.locus.core.agent.FallbackModel(
                    config.id, config.model, FallbackChain.label(config, config.model), directory.capabilities(backup, config.model),
                    window = { backupWindow(config, turn.current) },
                ) {
                    access.missing(config)?.let { throw dev.locus.core.llm.LlmException(it) }
                    if (!turn.backups.allowsNow(backup)) throw dev.locus.core.llm.LlmException("Backup models were limited for this chat while it ran.")
                    access.chatModel(config, conversationId = turn.conversation.id).also { served.model = it; served.provider = config }
                }
            }
        }

    /**
     * A backup's own window once it serves a run (#765), by #757's rule: its compaction from [compactionWindow] (with its
     * own server-side compaction and price step), and the window the chat's meter shows from [reportedWindow].
     */
    private suspend fun backupWindow(config: dev.locus.core.model.ProviderConfig, current: dev.locus.core.model.AppSettings) =
        dev.locus.core.agent.FallbackWindow(
            compaction = compactionSetup(config, current, directory.price(config), modelWindow = directory.compactionWindow(config, current)),
            window = directory.reportedWindow(config, current),
        )

    /** Records a request of [conversationId] that was billed without a reply to show it, one a Stop cut off included. */
    private suspend fun recordAttempt(conversationId: String, event: AgentEvent.AttemptBilled) {
        val source = if (event.summary) dev.locus.core.model.UsageSource.COMPACTION else dev.locus.core.model.UsageSource.CHAT
        usage.record(source, conversationId, event.providerId, event.model, event.usage, null)
    }

    /** How the loop runs [turn]: its limits, checks, approvals, budget, compaction and project, each read as the turn starts. */
    private suspend fun turnConfig(conversationId: String, turn: Turn, inputs: LoopInputs): AgentConfig {
        val readOnly = turn.readOnly
        val background = turn.background
        val compare = turn.compare
        val provider = turn.provider
        val current = turn.current
        val chatScope = inputs.chatScope
        val workflowPlan = inputs.workflowPlan
        val known = directory.sees(provider)
        return AgentConfig(
            // A chat runs until it's done, the user stops it or its task budget says so. A scheduled
            // run has no one watching, so it keeps a backstop the user picks.
            maxSteps = backstop(turn),
            readOnly = readOnly,
            // A scheduled or triggered task: when it stops, it says so in words that fit (no tools menu to point at).
            unattended = background,
            // What the user queued while this step ran (steer and queue); background runs have no one typing.
            atStepBoundary = stepBoundary(conversationId, background, compare),
            // The user took a scheduled run's chat over: it stops at the next step boundary, nothing cut off mid-call.
            stopAtBoundary = takeoverStop(conversationId, background),
            // Read fresh for every call, so flipping plan mode or a tool off mid-run applies to the next call.
            restrict = turnRestriction(conversationId, compare),
            chatReadOnly = turnReadOnly(conversationId, compare),
            escalate = workflowPlan?.let { plan -> { tool, args -> dev.locus.core.agent.workflow.WorkflowScope.escalation(plan, tool, args) } },
            reviewer = inputs.reviewer,
            reviewerChanged = { was -> if (readOnly) null else autoChanged(conversationId, inputs.served, was) },
            onStopped = { recordAttempt(conversationId, it) },
            // "What was sent": keeps a reference to the request (no copy, no serialising), in memory only.
            onRequest = { request, replyId -> sent.record(conversationId, inputs.served.model, inputs.served.provider, request, replyId) },
            onToolProgress = { callId, p -> update(conversationId) { it.copy(toolProgress = if (p == null) it.toolProgress - callId else it.toolProgress + (callId to p)) } },
            // Stored with each reply, so Insights knows exactly which model answered.
            providerId = provider.id,
            model = provider.model,
            fallbacks = inputs.fallbacks,
            modelLabel = FallbackChain.label(provider, provider.model),
            // view_image says so instead of showing images to a model that can't see them (docs/design/view-image.md).
            vision = known.vision,
            audio = known.audio,
            budget = budgets[conversationId],
            // A workflow that asks for it (the research report) finishes from what it has when the budget stops it.
            budgetWrapUp = workflowPlan?.wrapUp?.ifBlank { null },
            // Hosts the user set up, and hosts they typed in this chat's browser address bar, count as named
            // by them once the run is tainted (docs/design/taint.md).
            trustedHosts = { tools.userHosts(settings.current()) + tools.addressBarHosts(conversationId) },
            // A loaded skill with a manifest holds the run to it (docs/design/skill-manifests.md).
            skillManifests = dev.locus.core.agent.SkillManifests { library.skillManifest(it) },
            // A background run has nobody to ask: reaching the budget stops it.
            budgetGate = if (readOnly) BudgetGate { _, _ -> false } else BudgetGate { b, limit -> budgets.ask(conversationId, b, limit).also { goOn -> if (!goOn) synchronized(slotLock) { stoppedChats += conversationId } } },
            // Long tasks summarise themselves at a step boundary before the window fills, and recover from an overflow.
            compaction = compactionSetup(
                provider, current, directory.price(provider),
                modelWindow = directory.compactionWindow(provider, current),
            ),
            // A long tool result keeps its start and end inline; all of it is saved under .locus/out/.
            spill = tools.outputSpill,
            // A project chat's tools work in the project's folder and memory.
            scope = chatScope,
            // "Allow for this chat" and "Always allow …" (docs/design/remembered-approvals.md); a background run asks nobody.
            approvals = if (readOnly) null else ChatApprovalMemory(settings, conversationId, chatScope?.projectId),
            // Ending with open todos, a failed command or unchecked edits gets one nudge (never in scheduled runs).
            completionCheck = !readOnly && compare == null,
            // What it counts beside the transcript: the task's tracked changes, a helper's and a command's included.
            trackedChanges = { turns -> dev.locus.core.data.repository.CodeChanges.of(changes.observe(conversationId).first().filter { it.turnId in turns }) },
            // The user pauses between turns (reading, approving, answering): keep the conversation cached
            // for an hour (docs/design/cost.md). A scheduled or triggered run has nobody pausing it.
            longCache = !background,
            think = dev.locus.core.model.EffortDefaults.picked(current, provider, turn.conversation.effort),
            // Old tool results leave what's sent after a day's gap, never on Anthropic (docs/design/cold-cache-clearing.md).
            coldClearing = current.clearColdToolResults,
            leftOut = current.leftOut[conversationId],
            // A scheduled or triggered task's outward calls wait in Needs you instead of being refused (docs/design/needs-you.md).
            proposals = if (background) proposers[conversationId]?.let(proposals::sink) else null,
            // The project's rules (docs/design/rules.md): blocks, after-edit and before-finishing commands; helpers inherit them.
            rules = chatScope?.let { ProjectRuleRunner(it.projectId, settings::current, tools.linux) },
        )
    }

    /** What the user queued while a step ran (steer and queue); background runs and comparisons have no one typing. */
    private fun stepBoundary(conversationId: String, background: Boolean, compare: dev.locus.core.model.ModelRef?): (suspend () -> List<Message>)? =
        if (background || compare != null) null else ({ boundaryMessages(conversationId) })

    /** For a scheduled run: whether the user took its chat over, so it stops at the next step boundary. */
    private fun takeoverStop(conversationId: String, background: Boolean): (() -> Boolean)? =
        if (background) ({ takeovers[conversationId]?.requested == true }) else null

    /** The chat's own limits on each call, read fresh: plan mode, tools turned off, its project's policy, a comparison. */
    private fun turnRestriction(conversationId: String, compare: dev.locus.core.model.ModelRef?): suspend (dev.locus.core.agent.Tool, kotlinx.serialization.json.JsonObject) -> String? =
        { tool, args ->
            val c = conversations.get(conversationId)
            // A temporary chat refuses memory tools here; its helpers inherit this restriction.
            // The project's connectors first: the chat's mode may ask a connector what the call does.
            ChatPolicy.projectDenial(tool, args, c?.projectId?.let { settings.current().projectPolicies[it] })
                ?: ChatPolicy.denial(tool, args, planMode = c?.planMode == true, disabled = c?.disabledTools.orEmpty(), temporary = c?.temporary == true)
                // A comparison's second answer only reads (docs/design/compare-models.md).
                ?: if (compare != null) ChatPolicy.compareDenial(tool, args) else null
        }

    /** Whether the chat only reads right now: a comparison always, otherwise its mode, read fresh. */
    private fun turnReadOnly(conversationId: String, compare: dev.locus.core.model.ModelRef?): suspend () -> Boolean =
        { compare != null || ChatMode.of(conversations.get(conversationId)?.disabledTools.orEmpty()) == ChatMode.READ_ONLY }

    /** Runs [loop] on [conversation]'s [context], its events reaching the chat through [events]. */
    private suspend fun streamTurn(
        conversation: dev.locus.core.model.Conversation,
        loop: AgentLoop,
        events: TurnEvents,
        context: List<Message>,
        resume: dev.locus.core.agent.ParkedAnswer? = null,
    ) = coroutineScope {
        // Publishes the tail of a burst that's followed by a pause, so the last tokens never wait for the next one.
        // It sleeps until there is text held back: a tool run or an approval wait doesn't wake it.
        val ticker = launch { flushHeld(events.held) { events.publish(events.stream::flush) } }
        // Saves the text so far now and then, the same way.
        val saver = launch { flushHeld(events.half.waiting, HalfReplies.SAVE_EVERY_MS, events.half::save) }
        try {
            loop.run(conversation, context, resume).collect { event -> events.on(event) }
        } finally {
            ticker.cancel()
            saver.cancel()
            // However the turn ends (Stop, an error, its chat deleted), what no message holds stays on the screen.
            events.attemptOver(again = false)
            if (events.half.half != null) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { dropStoredHalf(conversation.id) }
        }
    }

    /** Drops the half reply when its place is gone: stopped just as its message was stored, or the old branch shows again. */
    private suspend fun dropStoredHalf(conversationId: String) {
        val half = _states.value[conversationId]?.half ?: return
        // A database that can't be read now changes nothing: the screen and the next start look at the place too.
        val places = runCatching { HalfReply.places(conversations.history(conversationId)) }.getOrNull() ?: return
        if (half.after !in places) dropHalf(conversationId)
    }

    /**
     * How one turn's events show on its chat ([run]): streamed text and reasoning, the live thinking time,
     * the tool running, notes and notices, and how the turn ended. Also counts the tools it used and
     * whether it completed, for the side jobs after it.
     */
    private inner class TurnEvents(
        private val conversationId: String,
        private val provider: dev.locus.core.model.ProviderConfig,
        private val backups: TurnBackups,
        val half: HalfTurn,
    ) {
        var toolsUsed = 0
            private set
        var completed = false
            private set

        // Token deltas are coalesced: every state update fans out to every screen observing [states]
        // (home, chat) and the notification, so one update per token made the whole app stutter.
        val stream = StreamCoalescer()

        // The turn's checklist ([RunState.todos]): a `todo_write` call's list, once its result says it ran.
        private val checklist = TurnChecklist()

        // Thinking time for the live block: from where the step's thinking began to its first answer text or tool call.
        private val thought = LiveThought()

        // Taking a snapshot and applying it happen under one lock, so the ticker can never apply stale
        // text after the collector has cleared it. Text held back for the next interval wakes the ticker ([held]).
        fun publish(take: () -> StreamCoalescer.Snapshot?) = synchronized(stream) {
            val snapshot = take() ?: run {
                if (stream.pending) held.trySend(Unit)
                return@synchronized
            }
            update(conversationId) { it.copy(streamingText = snapshot.text ?: it.streamingText, reasoning = snapshot.reasoning ?: it.reasoning) }
            snapshot.text?.let(half::streamed)
        }

        /** The turn is over, or with [again] its reply starts over: text that never became a reply stays as [RunState.half]. */
        fun attemptOver(again: Boolean) = synchronized(stream) {
            publish(stream::flush)
            val text = _states.value[conversationId]?.streamingText.orEmpty()
            if (again) half.startedOver(text) else half.ended(text)
            stream.clearText()
            if (half.half != null) update(conversationId) { it.copy(streamingText = "", half = half.half) }
        }

        /** Signalled when streamed text or reasoning waits to be published; the stream ticker flushes it an interval later. */
        val held = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

        private fun endThinking() {
            if (thought.end()) update(conversationId) { it.copy(thinkingSince = thought.since, thoughtMs = thought.ms) }
        }

        suspend fun on(event: AgentEvent) {
            when (event) {
                is AgentEvent.TextDelta -> {
                    endThinking()
                    publish { stream.text(event.text) }
                }
                is AgentEvent.ReasoningDelta -> reasoning(event)
                is AgentEvent.StepStarted -> stepStarted(event)
                is AgentEvent.Retrying, is AgentEvent.WaitingForNetwork, is AgentEvent.FellBack, is AgentEvent.Compacting -> restarting(event)
                is AgentEvent.MessageAppended -> appended(event)
                else -> {
                    // Everything else is rare; show the text streamed so far before it.
                    publish(stream::flush)
                    rare(event)
                }
            }
        }

        private fun reasoning(event: AgentEvent.ReasoningDelta) {
            // First thinking of the step, or thinking resumed after the answer began.
            if (thought.go(event.text)) update(conversationId) { it.copy(thinkingSince = thought.since, thoughtMs = null) }
            if (event.text.isNotEmpty()) publish { stream.reasoning(event.text) }
        }

        private fun stepStarted(event: AgentEvent.StepStarted) {
            thought.reset()
            synchronized(stream) {
                stream.reset()
                update(conversationId) { it.copy(streamingText = "", progress = "", reasoning = "", thinkingSince = null, thoughtMs = null, activeTool = null, step = event.step) }
            }
        }

        /** A retry, a backup model or a summary: the step starts over, with a note saying why. */
        private fun restarting(event: AgentEvent) {
            val progress = when (event) {
                is AgentEvent.Retrying -> retryNote(event)
                is AgentEvent.WaitingForNetwork -> if (event.waiting) RunNote.WaitingForNetwork else null
                is AgentEvent.FellBack -> fallbackNote(event)
                is AgentEvent.Compacting -> RunNote.Compacting(event.overflow)
                else -> null
            }
            thought.reset()
            synchronized(stream) {
                attemptOver(again = true)
                stream.reset()
                // A retry also drops a tool call that had started streaming, so its name goes too.
                update(conversationId) {
                    it.copy(streamingText = "", reasoning = "", thinkingSince = null, thoughtMs = null, activeTool = null).withProgress(progress)
                        // On a backup now: the meter measures against its window (#765).
                        .let { s -> if (event is AgentEvent.FellBack) s.copy(servedWindow = event.window, fellBack = true) else s }
                }
            }
        }

        private fun appended(event: AgentEvent.MessageAppended) {
            // A queued message is in the chat now: it no longer needs keeping. Nor does a helper's report a tool result holds.
            if (event.message.role == Role.USER) queue.delivered(conversationId, event.message.id)
            helperReports.storedIn(event.message)
            // This run's latest reply: what it answers with if it ends here.
            if (event.message.role == Role.ASSISTANT) runRecords[conversationId]?.reply = event.message.text.ifBlank { dev.locus.core.model.ReplyPictures.inWords(event.message.replyPictures) }
            checklist.ran(event.message)?.let { todos -> update(conversationId) { it.copy(todos = todos.ifEmpty { null }) } }
            synchronized(stream) {
                publish(stream::flush)
                stream.clearText()
                // An empty answer keeps only its reasoning: what an earlier attempt said still has no reply.
                val replied = event.message.role != Role.ASSISTANT || event.message.hasReply
                if (replied) half.stored(event.message.id) else half.movedAfter(event.message.id)
                if (event.message.role == Role.ASSISTANT) {
                    // The saved turn now carries its reasoning ("Thought for Ns"); drop the live block.
                    stream.reset()
                    thought.reset()
                    update(conversationId) { it.copy(streamingText = "", reasoning = "", thinkingSince = null, thoughtMs = null, half = half.half) }
                } else {
                    update(conversationId) { it.copy(streamingText = "", half = null) }
                }
            }
        }

        private suspend fun rare(event: AgentEvent) {
            when (event) {
                is AgentEvent.ToolCallStarted -> {
                    endThinking()
                    update(conversationId) { it.copy(activeTool = event.name) }
                }
                is AgentEvent.ReviewerBlocked -> {
                    val r = event.request
                    val block = ReviewerBlock(r.callId, r.toolName, r.summary.lineSequence().first(), r.argumentsJson, event.reason, summaryText = r.summaryText)
                    update(conversationId) { it.copy(reviewerBlocks = it.reviewerBlocks.filterNot { b -> b.callId == r.callId } + block) }
                }
                is AgentEvent.ToolFinished -> {
                    toolsUsed++
                    update(conversationId) { it.copy(activeTool = null) }
                }
                // A project rule's command (docs/design/rules.md): shown as running like a tool.
                is AgentEvent.RuleRunning -> update(conversationId) { it.copy(activeTool = event.name?.let { dev.locus.core.model.ProjectRules.ENTRY }) }
                is AgentEvent.Compacted -> {
                    usage.record(dev.locus.core.model.UsageSource.COMPACTION, conversationId, event.providerId, event.model, event.usage, event.durationMs)
                    update(conversationId) { it.withProgress(null).withNotice(RunNote.Compacted(event.replaced)) }
                }
                is AgentEvent.CompactionFailed -> update(conversationId) { it.withProgress(null).withNotice(RunNote.CompactionFailed(event.reason)) }
                // A summary started in the background that wasn't used was billed: it counts like any other.
                is AgentEvent.SummaryUnused -> usage.record(dev.locus.core.model.UsageSource.COMPACTION, conversationId, event.providerId, event.model, event.usage, event.durationMs)
                // A failed attempt the provider billed (#529): recorded as the chat's, with no reply to show it.
                is AgentEvent.AttemptBilled -> recordAttempt(conversationId, event)
                is AgentEvent.Finished -> finished(event.outcome)
                else -> Unit
            }
        }

        private suspend fun finished(reported: Outcome) {
            // A failure a left-out backup might have saved says so (docs/design/fallbacks.md, "Per project and chat").
            val limit = (reported as? Outcome.Failed)?.let { backups.limitFor(it.error) }
            val outcome = TurnBackups.explain(reported, limit)
            // A model failure gets its details and what to try next (docs/design/provider-failures.md).
            val failure = (outcome as? Outcome.Failed)?.let { runFailure(conversationId, it, provider, limit) }
            if (outcome == Outcome.Completed) lastFailures.remove(conversationId)
            // Parked: saved before anything else, so a process that dies from here on still finds it.
            val parked = (outcome as? Outcome.Parked)?.let { park(conversationId, it.step) }
            update(conversationId) {
                taskEnds[conversationId] = taskEnd(outcome)
                endState(it, outcome, failure).let { s -> if (parked != null) s.copy(parked = parked) else s }
            }
        }

        private fun endState(state: RunState, outcome: Outcome, failure: dev.locus.core.agent.RunFailure?): RunState = when (outcome) {
            Outcome.Completed -> state.also { completed = true }
            is Outcome.Failed -> state.copy(
                error = listOfNotNull(
                    outcome.message,
                    dev.locus.core.data.device.LocalNetworkAccess.blockedHint(context, provider.baseUrl, provider.name),
                ).joinToString("\n\n"),
                failure = failure,
            )
            is Outcome.Refused -> state.withNotice(RunNote.Refused(outcome.detail))
            is Outcome.StepLimitReached -> state.withNotice(RunNote.StepLimit(outcome.steps))
            is Outcome.BudgetStopped -> outcome.reached?.takeIf { r -> r.english == outcome.message }
                ?.let { r -> state.withNotice(RunNote.BudgetStopped(r)) }
                ?: state.copy(notice = "${outcome.message} Send a message to go on.")
            is Outcome.ToolLoopStopped -> state.withNotice(RunNote.ToolLoopStopped(outcome.loop))
            // Its reply stays in the chat: the title and the other after-turn jobs run for it, as for a finished one.
            is Outcome.CutOff -> state.withNotice(RunNote.CutOff(outcome.paused)).also { completed = true }
            Outcome.Interrupted -> state.withProgress(null).withNotice(RunNote.TookOver(message = queue.has(conversationId)))
            is Outcome.Parked -> state.withProgress(null)
        }
    }

    /** Runs [conversationId]'s side jobs held for heat or battery saver now ("Run anyway"). */
    fun runDeferredNow(conversationId: String) = deferred.runAnyway(conversationId)

    private companion object {
        /** How long a review may take before the user decides instead; in Auto it gets longer ([dev.locus.core.agent.ReviewerSetup.AUTO_TIMEOUT_MS]). */
        const val REVIEW_TIMEOUT_MS = 8_000L

        /** Why an approved plan can't start on the model picked for it: the English the notice keeps, and its words. */
        val PLAN_PROVIDER_GONE = dev.locus.core.data.auth.ProviderProblem("its provider is no longer set up", EngineText.Res(R.string.data_plan_run_provider_gone))
        val PLAN_NO_TOOLS = dev.locus.core.data.auth.ProviderProblem("it can't call tools, and this chat uses them", EngineText.Res(R.string.data_plan_run_no_tools))
        val PLAN_ANOTHER_TASK = dev.locus.core.data.auth.ProviderProblem("another task started in this chat", EngineText.Res(R.string.data_plan_run_another_task))

        /**
         * The steps [turn] may take: a scheduled (unwatched) run's as set in Settings → Agent, the default for the
         * Telegram chat under its default rules; null (no limit) for chats the user watches.
         */
        fun backstop(turn: Turn): Int? = when {
            turn.background -> dev.locus.core.model.ScheduledStepLimit.normalized(turn.current.scheduledMaxSteps)
            turn.readOnly -> dev.locus.core.model.ScheduledStepLimit.DEFAULT_STEPS
            else -> null
        }

        /** How long deleting a chat waits for its cancelled run to finish its cleanup. */
        const val FORGET_WAIT_MS = 5_000L

        /** A scheduled run's end when its chat was deleted under it ([deletable]). */
        const val CHAT_DELETED = "its chat was deleted"

        /**
         * How long an approval card holds its run (the service, the chat's slot) before the run parks
         * (docs/design/approvals-waiting.md, "Parked approvals"): long enough to read the card, short enough that a
         * phone left alone doesn't keep a foreground service up for nothing.
         */
        val PARK_AFTER: kotlin.time.Duration = 2.minutes

        /** Ends that post no "finished" notification: Stop (the user is there), and a park (its card's notification says it waits). */
        private val SILENT_ENDS = setOf(dev.locus.core.model.TaskOutcome.STOPPED, dev.locus.core.model.TaskOutcome.PARKED)

        /** The [TaskEnd.detail]s of a run whose reply stayed cut off ([Outcome.CutOff]). */
        private val CUT_OFF_DETAILS = setOf(RunNote.CutOff(paused = false).detail, RunNote.CutOff(paused = true).detail)

        /** A parked call whose run was stopped or whose chat went before it was answered. */
        const val STOPPED_WHILE_PARKED = "Not run: the task stopped before this approval was answered."

        /** Finished runs kept for [awaitRun]; a caller asks right after starting one. */
        const val RECENT_RUNS = 64
    }

    private fun update(conversationId: String, transform: (RunState) -> RunState) {
        _states.update { all -> all + (conversationId to transform(all[conversationId] ?: RunState())) }
    }

    /**
     * As [update], but only while no run holds the chat: for a run's last state change after it freed
     * its slot. A newer run takes the slot and sets its state under the same [slotLock], so this never
     * overwrites it.
     *
     * The check can't live inside `_states.update`'s lambda alone: MutableStateFlow's compare-and-set
     * compares by equals, so a newer run whose state had come back to a value equal to the one read here
     * (running again, step 1, nothing streamed yet) would let a stale "not running" through.
     */
    private fun updateIfIdle(conversationId: String, transform: (RunState) -> RunState) = synchronized(slotLock) {
        val holder = jobs[conversationId]
        if (holder == null || holder in quietJobs) update(conversationId, transform)
    }
}

/**
 * The compaction request: the chat's own system prompt, history and tools, exactly as a normal turn
 * sends them so the request reuses the chat's prompt cache, then one user message asking for the
 * summary. The user's edited compaction prompt only changes that last message.
 */
internal fun compactionRequest(
    conversation: dev.locus.core.model.Conversation,
    history: List<Message>,
    tools: List<dev.locus.core.model.ToolSpec>,
    settings: dev.locus.core.model.AppSettings,
    id: String = UUID.randomUUID().toString(),
    now: Long = System.currentTimeMillis(),
    /** The chat's [dev.locus.core.agent.ColdClearing] policy for the model that summarises, as its turns use it. */
    clearing: dev.locus.core.agent.ColdClearing.Policy? = null,
    /** The question; Summarise from here adds where its part starts and the user's instructions. */
    prompt: String = dev.locus.core.model.HelperPrompts.compaction(settings),
): dev.locus.core.llm.ChatRequest = dev.locus.core.agent.Compaction.request(
    conversation.systemPrompt, history, tools, dev.locus.core.llm.PromptCacheKey.forChat(conversation.id), taskBudget = null,
    prompt = prompt, ask = Message(id, conversation.id, Role.USER, emptyList(), now),
    clearing = clearing,
)

/**
 * What the model sees of a chat: everything after the latest compaction checkpoint, with the
 * checkpoint itself shown as its summary view ([dev.locus.core.agent.Compaction.view]). Earlier
 * messages stay in the chat for the user.
 */
internal fun modelContext(all: List<Message>): List<Message> = dev.locus.core.agent.Compaction.modelContext(all)

/**
 * How [provider]'s runs compact (see docs/design/compaction.md). On-device models never compact at a
 * threshold (a summary on the phone takes minutes), but a request that no longer fits their context is
 * summarised and sent again like any other (#586). A window and a ceiling are only given where Locus compacts at a threshold itself: not an
 * Anthropic model that compacts on the server (whose request carries the same ceiling as its `trigger`);
 * the rest still recover from an overflow error. The ceiling sits below the model's long-context price
 * step, from the catalogue's [price] when it has one, else the documented table ([dev.locus.core.model.PriceSteps]).
 */
internal fun compactionSetup(
    provider: dev.locus.core.model.ProviderConfig,
    settings: dev.locus.core.model.AppSettings,
    price: dev.locus.core.model.ModelPrice? = null,
    /**
     * The chat model's own window when known ([compactionWindow]): an on-device model's context, not its provider's saved
     * default's; on any other provider the window of the model the chat runs ([chatModelWindow]).
     */
    modelWindow: Int? = null,
): dev.locus.core.agent.CompactionSetup {
    if (provider.format == ApiFormat.ON_DEVICE) {
        // The real window, so a summary keeps a share of the user's words that fits it (Compaction.keptTokens), but an
        // unreachable threshold: only an overflow starts a summary. Not in the background: one engine.
        return dev.locus.core.agent.CompactionSetup(
            contextWindow = modelWindow ?: provider.contextWindow ?: dev.locus.core.ondevice.ON_DEVICE_CONTEXT_TOKENS,
            prompt = dev.locus.core.model.HelperPrompts.compaction(settings),
            threshold = Double.POSITIVE_INFINITY,
        )
    }
    val serverCompacts = provider.format == ApiFormat.ANTHROPIC_MESSAGES && dev.locus.core.llm.AnthropicChatModel.compactsOnServer(provider.model, provider.baseUrl)
    // The window of the model the chat runs ([chatModelWindow]). With none passed, the same rule without the model list
    // and the catalogue: the saved window only on the provider's default model, else the platform's for the model on
    // Bedrock, Vertex and Azure OpenAI, else none (#671, #717). Never the default's saved window for another model.
    val window = modelWindow ?: dev.locus.core.model.PlatformContextWindow.forModel(settings.savedProvider(provider), provider.model)
    return dev.locus.core.agent.CompactionSetup(
        contextWindow = window.takeUnless { serverCompacts },
        prompt = dev.locus.core.model.HelperPrompts.compaction(settings),
        // By the Claude API id on Bedrock and Vertex too (PriceSteps.documented): `us.anthropic.claude-haiku-5-5` steps as Haiku 5.5.
        ceiling = dev.locus.core.model.PriceSteps.ceiling(provider.model, price).takeUnless { serverCompacts },
        // Started early, beside the run, where the format allows it (docs/design/compaction.md, "Starting the summary early").
        background = true,
    )
}

/**
 * The chat's provider with its per-chat choices applied: a different model, and the effort level
 * mapped to the provider's wire format. Formats without an effort setting keep the provider's.
 */
internal fun chatProvider(base: dev.locus.core.model.ProviderConfig, conversation: dev.locus.core.model.Conversation): dev.locus.core.model.ProviderConfig {
    val model = base.effectiveModel(conversation.modelOverride)
    val effort = conversation.effort?.wireValue(base.format) ?: base.effort
    return if (model == base.model && effort == base.effort) base else base.copy(model = model, effort = effort)
}

/**
 * The notice after a summary of earlier messages failed: what went wrong, and what the user can do
 * before the chat outgrows the model's window.
 */
internal fun compactionFailedNotice(reason: String?): String =
    "Couldn't summarise earlier messages (${reason?.lineSequence()?.firstOrNull()?.take(200)?.ifBlank { null } ?: "unknown error"}). " +
        "If the chat no longer fits the model, the next reply may fail: try “Summarise the conversation” again, or start a new chat."

/** The progress line while a step waits to retry: why, and how long when the provider asked for a wait. */
internal fun retryProgress(event: AgentEvent.Retrying): String = retryNote(event).english

internal fun retryNote(event: AgentEvent.Retrying): RunNote.Retrying = RunNote.Retrying(
    dropped = event.reason.startsWith(dev.locus.core.agent.AgentLoop.CONNECTION_DROPPED),
    waitSeconds = if (event.waitMs >= 5_000) (event.waitMs + 999) / 1000 else null,
    attempt = event.attempt,
)

/**
 * The progress line while a step moves to a backup model: who couldn't answer, who's next, the backups
 * passed over because they can't serve this chat, and what couldn't be confirmed about the new one.
 */
internal fun fallbackProgress(event: AgentEvent.FellBack): String = fallbackNote(event).english

internal fun fallbackNote(event: AgentEvent.FellBack): RunNote.FellBack = RunNote.FellBack(event.from, event.to, event.skipped, event.unconfirmed)
