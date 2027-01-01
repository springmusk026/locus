package dev.locus.core.agent

import dev.locus.core.agent.home.MemoryAuthor
import dev.locus.core.agent.workflow.WorkflowScope
import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.ContextOverflow
import dev.locus.core.llm.Failover
import dev.locus.core.llm.INVALID_INPUT_KEY
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.LlmJson
import dev.locus.core.llm.ModelCapabilities
import dev.locus.core.llm.ModelRequirements
import dev.locus.core.llm.PromptCacheKey
import dev.locus.core.llm.StopReason
import dev.locus.core.llm.fitted
import dev.locus.core.llm.llmFailure
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.DiscoveryTools
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.NotShownReason
import dev.locus.core.model.Part
import dev.locus.core.model.RemoteRouting
import dev.locus.core.model.ReplyInfo
import dev.locus.core.model.ReviewAudit
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.Role
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.ToolExtra
import dev.locus.core.model.ToolGroup
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import dev.locus.core.model.startsTurn
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Where the loop writes what happened. Implementations persist; the loop never edits history. */
interface TranscriptStore {
    suspend fun append(message: Message)
    suspend fun record(entry: AuditEntry)

    /** The provider refused the chat's strict tool schemas ([ChatEvent.StrictOff]): record that the chat sends none from now on. */
    suspend fun strictOff(conversationId: String) = Unit

    /**
     * Checks picture [n] of a reply in chat [conversationId], its data as the provider sent it, and keeps a copy:
     * a [ToolExtra.Picture], or a [ToolExtra.PictureNotShown] saying why not. Never throws for what the data holds.
     */
    suspend fun keepPicture(conversationId: String, base64: String, n: Int): ToolExtra = ToolExtra.PictureNotShown(NotShownReason.STORAGE_FULL)

    /** Whether chat [conversationId] was deleted: its run stops ([ChatDeleted]); what it still writes is dropped. */
    suspend fun gone(conversationId: String): Boolean = false
}

/**
 * Chat [conversationId] was deleted while its run went on: the run ends as if cancelled, before any more of its tool
 * calls runs or an approval is asked for it.
 */
class ChatDeleted(val conversationId: String) : CancellationException("The chat was deleted.")

data class ApprovalRequest(
    val conversationId: String,
    val callId: String,
    val toolName: String,
    val risk: ToolRisk,
    val summary: String,
    val argumentsJson: String,
    /** What the AI safety reviewer said, shown as one line on the approval card; null when it wasn't asked. */
    val reviewerNote: String? = null,
    /** When the reviewer couldn't give a verdict, the Settings page that would fix it ([ReviewerTrouble]); null otherwise. */
    val reviewerFix: ReviewerFix? = null,
    /** Set when a helper (sub-agent) asks: shown as "Researcher #2 wants to…". Null for the chat's own agent. */
    val origin: ApprovalOrigin? = null,
    /**
     * The "don't ask again" choices the card may offer ("Allow for this chat", "Always allow …"); null
     * when this call may only be allowed once (docs/design/remembered-approvals.md).
     */
    val remember: RememberOffer? = null,
    /** Why a plain Ask card offers no "Don't ask again" ([remember] is null), in one line; null when that needs no word. */
    val rememberNote: String? = null,
    /**
     * Why this call needs a person beyond its tool's Ask setting ([ApprovalFlag]); empty when it is a
     * plain Ask. Null when unknown (a request built outside [AgentLoop]): treat that like the strictest
     * case. Voice mode answers by voice only an empty set with no [reviewerNote] (docs/design/voice-mode.md).
     */
    val flags: Set<ApprovalFlag>? = null,
    /**
     * The site the card may offer to allow for the rest of this task ("Allow images.unsplash.com for the
     * rest of this task"), when only the address gates asked ([ApprovalFlag.TAINTED], [ApprovalFlag.PRIVATE_DATA]).
     * Answered with [ApprovalAnswer.ALLOW_SITE_FOR_TASK]; null: not offered. Never remembered beyond the run
     * (docs/design/taint.md, "Allowing a site for the rest of a task").
     */
    val siteForTask: String? = null,
    /** What the call writes or deletes, field by field ([Tool.preview]); shown on the card only. */
    val preview: ApprovalPreview? = null,
    /**
     * [summary]'s first part, the tool's line ([Tool.describe]), as data ([Tool.describeText]), for the card and
     * voice mode to say in the user's language; its English is where [summary] starts. Null: shown as [summary] is.
     */
    val summaryText: dev.locus.core.model.ApprovalLineText? = null,
    /**
     * Why it asks, the lines after the tool's line in [summary] that Locus words as data (taint, a tool's own
     * reason, [Tool.mustConfirmText]): the card says each in the user's language where [summary] has its English.
     */
    val reasonTexts: List<dev.locus.core.model.ApprovalLineText> = emptyList(),
    /**
     * Why it asks, word for word as [summary] ends with it after the tool's own words, so the card can show it as
     * its own text and never lets it pass for the call's; null when it gives none (or was stored without it).
     */
    val why: String? = null,
    /**
     * [summary]'s first part says the whole call ([CardContent.lineSaysAll]). False when that isn't known: a card kept from
     * before Locus noted it, or a request built elsewhere. No surface without the card offers to allow it then.
     */
    val lineSaysAll: Boolean = false,
    /**
     * Where the call belongs, for the card's words; null where it isn't known (a card kept from before a restart, or a
     * request built elsewhere).
     */
    val place: CallPlace? = null,
) {
    /**
     * Why only a tap in Locus may answer this, never a remote button (docs/design/telegram-remote.md); null
     * for a plain Ask. The same rule as voice mode: any [flags], unknown flags, or a [reviewerNote].
     */
    val inAppOnly: String? get() = inAppOnlyReason(flags, reviewerNote)

    /**
     * What an answer names this card by: the asking chat and its call ([ApprovalKeys]). A call id alone isn't
     * enough: two chats (or two helpers of one chat) can wait on calls with the same id (#521).
     */
    val key: String get() = ApprovalKeys.of(conversationId, callId)
}

/** The [project]'s folder name, null outside projects, and the [machine] the call runs on; null where that isn't known, so no card claims one. */
data class CallPlace(val project: String?, val machine: CallMachine?)

/** What a call runs on ([Tool.runsOn]). */
sealed interface CallMachine {
    data object Phone : CallMachine

    /** The user's own machine: told apart by its [id] and [folder] there, since two may share a [name]. */
    data class Remote(val id: String, val name: String, val folder: String) : CallMachine
}

/**
 * Keys for answers to approval cards and `ask_user` questions: `<chat id>/<call id>`. The chat's own agent and each
 * helper are separate chats, so a key names one waiting call however the provider numbered it (#521).
 */
object ApprovalKeys {
    fun of(conversationId: String, callId: String): String = "$conversationId$SEPARATOR$callId"

    /** The call id of [key]; a bare call id (a notification or Telegram button from before keys) is its own. */
    fun callId(key: String): String = key.substringAfter(SEPARATOR)

    /** Whether [key] is a bare call id from before keys, which names a call in no particular chat. */
    fun isBare(key: String): Boolean = SEPARATOR !in key

    /** Chat ids are UUIDs (or `sub-…` for helpers) and never contain it. */
    private const val SEPARATOR = '/'
}

/** [ApprovalRequest.inAppOnly]: the reviewer flagged it, its flags are unknown, or it has any. */
fun inAppOnlyReason(flags: Set<ApprovalFlag>?, reviewerNote: String?): String? = when {
    reviewerNote != null -> "The safety reviewer flagged it."
    flags == null -> "Locus can't tell why it asks."
    flags.isEmpty() -> null
    else -> "It has to be confirmed in Locus (" + flags.sorted().joinToString { it.label } + ")."
}

/**
 * The line the model reads under a result whose call needed approval: who gave it. Without it a model that saw
 * an asking call run told the user "after you approved it" when the safety reviewer had. Null for calls that
 * ran without asking anyone (set to Allow) and for calls that didn't run, whose results already say why.
 */
fun approvalLine(decision: ApprovalDecision?): String? = when (decision) {
    ApprovalDecision.USER_APPROVED -> "[Locus: the user approved this call.]"
    ApprovalDecision.REVIEWER_ALLOWED ->
        "[Locus: approved by the safety reviewer, not by the user; the user wasn't asked. Don't say the user approved it.]"
    ApprovalDecision.REMEMBERED_ALLOWED ->
        "[Locus: allowed by a rule the user saved earlier (\"Always\", \"This chat\" or \"Allow site\"); the user wasn't asked this time.]"
    else -> null
}

/** Why a call asks beyond its tool's own Ask setting. Each one means the user must tap, never answer by voice. */
enum class ApprovalFlag(val label: String) {
    /** The run read outside content and this call could carry data out or persist instructions ([Taint]). */
    TAINTED("the task read outside content"),

    /** The run read private data and this call opens a new address that could carry it ([Taint.disclosureReason]). */
    PRIVATE_DATA("the task read your private data"),

    /** The tool itself wants confirmation for these arguments: a payment-like click, a large upload ([Tool.mustConfirm]). */
    MUST_CONFIRM("this action always needs a confirmation"),

    /** Outside the manifest of a skill the run loaded ([SkillScope]). */
    SKILL_SCOPE("outside a loaded skill's scope"),

    /** Outside the run's own scope: a workflow's approval point or a helper's parent limits. */
    ESCALATED("a workflow or helper limit"),
}

/** How [AgentLoop.runApproved] went: [decision] (USER_APPROVED when it ran), and its result as the model would read it. */
data class ApprovedCall(
    val decision: ApprovalDecision,
    val content: String,
    val isError: Boolean,
    /** The result's pictures, as the call's [Part.ToolResult] would hold them. */
    val images: List<Part.Attachment> = emptyList(),
    val extras: List<dev.locus.core.model.ToolExtra> = emptyList(),
) {
    val ran: Boolean get() = decision == ApprovalDecision.USER_APPROVED || decision == ApprovalDecision.AUTO_ALLOWED

    /** [content] as a note passes it on, saying the pictures it names didn't come with it ([passedOnText]). */
    fun passedOn(limit: Int): String = passedOnText(content.take(limit), images, extras)
}

/**
 * A result passed on as a note's text only (Run anyway, an approved proposal from Needs you): a note is a user message
 * and can't carry a result's pictures, so when the result names any, a line in Locus's voice says they were left out.
 * [content] as it is otherwise.
 */
fun passedOnText(content: String, images: List<Part.Attachment>, extras: List<dev.locus.core.model.ToolExtra>): String {
    val n = images.size + extras.count { it is dev.locus.core.model.ToolExtra.Picture }
    if (n == 0) return content
    val what = if (n == 1) "the picture this result names wasn't" else "the $n pictures this result names weren't"
    return "$content\n(Passed on as text only: $what kept with it, so neither you nor the user can see ${if (n == 1) "it" else "them"} here.)"
}

/** Which helper an approval request came from. */
data class ApprovalOrigin(val agentId: String, val label: String)

/**
 * The tool call being run, available to tools through the coroutine context. Sub-agent tools need it:
 * which chat and call started them, and the limits of the run they belong to (which helpers inherit).
 */
class ToolCallContext(
    val conversationId: String,
    val callId: String,
    /** 0 for the user's chat; 1 inside a helper. */
    val depth: Int,
    /** The run's reviewer, with what the user typed in that chat (a helper's task is not the user's words). */
    val reviewer: ReviewerSetup?,
    /** The task's budget, which helpers started from this call count toward; null when there's none. */
    val budget: RunBudget? = null,
    /** Who is acting, for provenance: [MemoryAuthor.AGENT], or [MemoryAuthor.REFLECTION] for the after-task pass. */
    val author: String = MemoryAuthor.AGENT,
    /** Whose turn workspace changes from this call belong to (see [dev.locus.core.agent.tools.ChangeRecorder]); null: not tracked. */
    val changeOwner: dev.locus.core.agent.tools.ChangeOwner? = null,
    /**
     * The run's limits when this call started (see [RunScope]): read-only, the chat's and project's
     * limits, the workflow's scope, its taint and loaded skills. Helpers started from it inherit all of it.
     */
    val run: RunScope = RunScope(),
    /**
     * Whether the model serving the run can see images in tool results ([AgentConfig.vision], then the
     * backup's after a fallback). view_image refuses without preparing anything when it's NO.
     */
    val vision: dev.locus.core.llm.Support = dev.locus.core.llm.Support.UNKNOWN,
    /**
     * How many more MCP servers' pictures the model's context may take (docs/design/mcp-connectors.md, "Pictures in
     * replies"); null outside a run, where a call starts from an empty context.
     */
    val pictures: ConnectorPictureBudget? = null,
    /** Takes how far this call is, for the chat's live line, and null when it's over ([ToolProgress]); null when nobody watches. */
    val progress: ((ToolProgress?) -> Unit)? = null,
) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<ToolCallContext>

    /** Nobody can be asked: a scheduled run, or a chat in Read-only mode. */
    val readOnly: Boolean get() = run.readOnly

    /**
     * What outside content the run had read, and the hosts its user named (see [Taint]). memory_save
     * records it with what it saves.
     */
    val taint: TaintSeed get() = run.taint ?: TaintSeed(emptySet(), emptySet())

    /** The project the call runs for (see [ChatScope]). Null outside projects. */
    val scope: dev.locus.core.model.ChatScopeSpec? get() = run.project

    /** The same run's context for another call: how a call run at a step boundary (Run anyway) joins the run. */
    fun forCall(callId: String) = ToolCallContext(conversationId, callId, depth, reviewer, budget, author, changeOwner, run, vision, pictures, progress)
}

/** Asks the user. Suspends until they answer; returning false (or timing out) means deny. */
fun interface ApprovalGate {
    suspend fun request(request: ApprovalRequest): Boolean

    /**
     * The user's full answer, with a "don't ask again" choice where [ApprovalRequest.remember] offers
     * one. Gates that only allow or deny keep the default.
     */
    suspend fun answer(request: ApprovalRequest): ApprovalAnswer = if (request(request)) ApprovalAnswer.ALLOW else ApprovalAnswer.DENY

    /**
     * [answer] with, for a denial, the reason the user typed on the in-app card ("Don't email them, use
     * Slack"); the model reads it in the call's result ([DenyReason.result]). Gates without a reason
     * (notifications, Telegram, voice) keep the default.
     */
    suspend fun reply(request: ApprovalRequest): ApprovalReply = ApprovalReply(answer(request))
}

sealed interface AgentEvent {
    data class StepStarted(val step: Int) : AgentEvent

    /**
     * A transient error interrupted the step; any partial streamed output should be discarded. The
     * retry goes out after [waitMs] (the provider's `retry-after`, or the backoff).
     */
    data class Retrying(val attempt: Int, val reason: String, val waitMs: Long = 0) : AgentEvent

    /**
     * The connection failed and the phone has no network: the request goes again when it's back ([NetworkWait]), and any
     * partial output streamed so far should be discarded. Not [waiting] any more: the request is on its way.
     */
    data class WaitingForNetwork(val waiting: Boolean) : AgentEvent

    /**
     * The model [from] couldn't answer ([reason]), so the step starts over on the next model of the
     * fallback chain, [to]. Like [Retrying], any partial output streamed so far should be discarded:
     * the new model gets the same request and never sees it.
     */
    data class FellBack(
        val from: String,
        val to: String,
        val reason: String,
        /** Backups passed over because they're known not to serve this request: "gpt-3.5 (OpenAI): no vision". */
        val skipped: List<String> = emptyList(),
        /** What couldn't be confirmed about [to] ("vision"): it was tried anyway, since unknown isn't "no". */
        val unconfirmed: String? = null,
        /** [to]'s context window in tokens ([FallbackWindow.window]), for the chat's meter while it serves; null when unknown. */
        val window: Int? = null,
    ) : AgentEvent
    data class TextDelta(val text: String) : AgentEvent
    data class ReasoningDelta(val text: String) : AgentEvent
    data class ToolCallStarted(val callId: String, val name: String) : AgentEvent
    data class AwaitingApproval(val request: ApprovalRequest) : AgentEvent
    /**
     * The safety reviewer stopped a call (it was not run). The chat offers "Run anyway", which re-runs
     * exactly [request]'s call.
     */
    data class ReviewerBlocked(val request: ApprovalRequest, val reason: String) : AgentEvent
    data class ToolFinished(val callId: String, val name: String, val result: ToolResult, val decision: ApprovalDecision) : AgentEvent
    data class MessageAppended(val message: Message) : AgentEvent

    /** A project rule's command started ([name]) or ended (null); see docs/design/rules.md. Its note follows as [MessageAppended]. */
    data class RuleRunning(val name: String?) : AgentEvent

    /**
     * The run is summarising its transcript before the next request ([AgentConfig.compaction]):
     * because the last request filled the window, or because the provider said it no longer fits
     * ([overflow]). Any partial output streamed so far should be discarded, as for [Retrying].
     */
    data class Compacting(val overflow: Boolean) : AgentEvent

    /**
     * The summary is stored as [checkpoint] (also sent as [MessageAppended]) and now stands in for the
     * [replaced] messages before it. [usage] is the summary request's, for usage records, and [durationMs] how long
     * ago the attempt that answered was sent: its price is that time's ([dev.locus.core.model.RequestCost.sentAt]).
     */
    data class Compacted(
        val checkpoint: Message,
        val replaced: Int,
        val usage: dev.locus.core.model.TokenUsage?,
        val providerId: String?,
        val model: String?,
        val durationMs: Long,
    ) : AgentEvent

    /** Summarising failed; the run carries on (or, after an overflow, fails). */
    data class CompactionFailed(val reason: String) : AgentEvent

    /**
     * A summary came back but wasn't used: one started in the background ([CompactionSetup.background]) when the run
     * ended before it was due or too much came after it, or any that was cut off or otherwise no summary. It was
     * billed all the same: [usage] and [durationMs] are for usage records and
     * receipts, as [Compacted]'s are. Nothing is stored.
     */
    data class SummaryUnused(
        val usage: dev.locus.core.model.TokenUsage?,
        val providerId: String?,
        val model: String?,
        val durationMs: Long,
    ) : AgentEvent
    /**
     * An attempt at a step failed after the provider started answering it, and was billed though no reply came of it
     * (#529): the usage the provider reported before it broke, else an estimate of the request and what streamed.
     * Already counted in the task budget; for usage records (Insights, receipts) and a helper's own limit.
     */
    data class AttemptBilled(
        /** Its estimated part, if any, is marked ([dev.locus.core.model.TokenUsage.estimated]). */
        val usage: dev.locus.core.model.TokenUsage,
        val providerId: String?,
        val model: String?,
        /** An attempt at a summary rather than at a step. */
        val summary: Boolean = false,
    ) : AgentEvent

    /**
     * A request completed without the provider reporting its usage (#858), and [usage] is Locus's estimate of it
     * ([UsageEstimate.reply]): the request sent and the reply's text, reasoning and calls. Already counted in the task
     * budget; for a helper's own limits only. Usage records (Insights, receipts) and the stored reply keep only what the
     * provider reported, so they don't take it.
     */
    data class UsageEstimated(val usage: dev.locus.core.model.TokenUsage, val providerId: String?, val model: String?) : AgentEvent

    data class Finished(val outcome: Outcome) : AgentEvent
}

sealed interface Outcome {
    data object Completed : Outcome
    data class Refused(val detail: String?) : Outcome
    data class StepLimitReached(val steps: Int) : Outcome

    /**
     * The model kept calling tools that couldn't run (switched off, denied, not in this chat) or repeated
     * the same failing call, so the run stopped rather than spin ([ToolLoopGuard]). Every call has its result.
     */
    data class ToolLoopStopped(val loop: ToolLoop) : Outcome

    /**
     * The last reply isn't complete ([OutputLimit]): still cut off by the output limit after Locus asked the model to
     * go on, or [paused] by the provider more often than Locus sends a paused turn back. The reply is kept.
     */
    data class CutOff(val paused: Boolean) : Outcome

    /**
     * Stopped at a step boundary because [AgentConfig.stopAtBoundary] said so (the user took over a
     * scheduled run's chat, docs/design/scheduled-runs.md): every call made so far has its result.
     */
    data object Interrupted : Outcome

    /**
     * Nobody answered an approval in time ([ApprovalParked]): the run ends waiting for the user, with the call
     * unanswered and [step] holding what's needed to go on from there ([AgentLoop.run]'s resume). Nothing ran.
     */
    data class Parked(val step: ParkedStep) : Outcome

    /** The task reached [limit] of its budget and the user (or, for a helper, the rule) said stop. */
    data class BudgetStopped(val limit: BudgetLimit, val message: String, val reached: BudgetReached? = null) : Outcome
    /**
     * The run stopped on an error: [message] for the chat, and the provider failure behind it when it was
     * one ([error], with its code, ids and scrubbed body for the details sheet), from [providerId]'s [model].
     */
    data class Failed(
        val message: String,
        val error: dev.locus.core.llm.LlmException? = null,
        val providerId: String? = null,
        val model: String? = null,
        /** When the chat no longer fit the model: [message] as data, for the chat to word in the user's language. */
        val overflow: ContextOverflowText? = null,
    ) : Outcome
}

class AgentConfig(
    /**
     * Steps before the run stops with [Outcome.StepLimitReached], or null for no limit. Chats the user
     * watches have none (Stop and the task budget are theirs to use); helpers, scheduled runs and side
     * passes set one.
     */
    val maxSteps: Int? = null,
    val maxRetries: Int = 3,
    /**
     * Background runs: only calls that observe run, and nothing waits for the user. Anything else, and
     * anything that would ask (set to Ask, or a forced confirmation), is denied without asking.
     */
    val readOnly: Boolean = false,
    /**
     * Nobody is in the chat to read or change it as it runs: a scheduled or event-triggered task. Only
     * the wording of what's said when the run stops changes ([ToolLoop.message]): there is no tools menu
     * to reach for, only the task and its model. A Read-only chat someone is in is not unattended.
     */
    val unattended: Boolean = false,
    /**
     * The most of one result that ever goes into the transcript: for tools that page their own output
     * ([Tool.pagesOwnOutput]) and when a long result couldn't be saved to a file.
     */
    val maxResultChars: Int = 60_000,
    /**
     * How much of a long result the model sees inline (its start and end) once the whole of it is
     * saved through [spill]; see [LongOutput]. Helpers use [LongOutput.HELPER_INLINE_CHARS].
     */
    val inlineResultChars: Int = LongOutput.CHAT_INLINE_CHARS,
    /**
     * Saves a long result's full text to a workspace file the shortened result names. Null: long
     * results are cut to [maxResultChars] with nothing saved.
     */
    val spill: OutputSpill? = null,
    /**
     * Whether consecutive calls of a turn that only look and run without asking may run at the same
     * time (see [AgentLoop]'s executeAll). Results always stay in the order the model made the calls.
     */
    val parallelReads: Boolean = true,
    /**
     * Per-chat limits (plan mode, tools switched off in the composer): a reason to refuse this call,
     * or null to let the normal policy decide. See [ChatPolicy].
     */
    val restrict: (suspend (Tool, JsonObject) -> String?)? = null,
    /**
     * Why this call must ask the user even where the policy allows it (a workflow's declared tools, see
     * [dev.locus.core.agent.workflow.WorkflowScope]), or null to leave the decision to the policy. Only
     * ever adds an approval: Deny and read-only still win, and a background run refuses instead of asking.
     * Part of the run's [RunScope], so helpers started from the run are held to it too.
     */
    val escalate: (suspend (Tool, JsonObject) -> String?)? = null,
    /**
     * Whether the chat is in Read-only mode right now (checked for every call, since the user can switch
     * mid-run). Its calls then run with [ToolCallContext.readOnly], so a page opened in the browser
     * can't download into the workspace. Refusing calls is [restrict]'s job.
     */
    val chatReadOnly: (suspend () -> Boolean)? = null,
    /** The AI safety reviewer, or null for none. Ignored in [readOnly] runs. */
    val reviewer: ReviewerSetup? = null,
    /**
     * Asked before each step's calls with the mode the run goes by: the reviewer from then on when the user turned Auto
     * on or off since, null while nothing changed. So Auto reaches a task that is already running (docs/design/auto-mode.md).
     */
    val reviewerChanged: (suspend (ReviewerMode) -> ReviewerChange?)? = null,
    /** How deep in sub-agents this run is: 0 for the user's chat, 1 for a helper. Helpers can't start helpers. */
    val depth: Int = 0,
    /**
     * Told about each request once its step ends: the exact [ChatRequest] given to the model, and the id
     * of the reply it produced (null if it failed). For the "What was sent" viewer; it must stay cheap.
     */
    val onRequest: ((request: ChatRequest, replyId: String?) -> Unit)? = null,
    /** Told how far a running call is, by its id, and null when it's over ([ToolProgress]). Called from any thread. */
    val onToolProgress: ((callId: String, progress: ToolProgress?) -> Unit)? = null,
    /**
     * Told of each request the run's stop cut off after the provider started answering it (the user's Stop, a helper
     * out of time), for the usage records: it was billed, and a cancelled run can't emit events any more. Already
     * counted in [budget]. Called before the cancellation goes on, and not cancelled itself.
     */
    val onStopped: (suspend (AgentEvent.AttemptBilled) -> Unit)? = null,
    /**
     * The prompt-cache key sent with every request ([PromptCacheKey]); null means the chat's own,
     * [PromptCacheKey.forChat]. Helpers pass their profile's key.
     */
    val cacheKey: String? = null,
    /**
     * The provider config and model this run's [ChatModel] talks to, stored with each reply for Insights.
     * When both are null the conversation's own are used: exact for helper chats, which store the
     * resolved model as their override. Never sent to the model.
     */
    val providerId: String? = null,
    val model: String? = null,
    /**
     * Messages to add at a step boundary: after a step's tool results, before the next request. The
     * user's queued messages (and a helper's steer) arrive this way. They're appended at the end of the
     * transcript, never inserted, and the system prompt and tool list stay as they are, so the
     * provider's cached prefix stays valid. Not called once the run is ending (no tool calls, a
     * refusal, a proposed plan, or the last allowed step): the caller starts the next turn with them.
     * Called with the run's [ToolCallContext] (call id [AgentLoop.STEP_BOUNDARY_CALL]) and project
     * scope, so a call it runs for the user ([ToolCallContext.forCall]) counts as part of this turn.
     */
    val atStepBoundary: (suspend () -> List<Message>)? = null,
    /**
     * Asked at each step boundary, before the next request, and after a reply before its tool calls run:
     * true ends the run there with [Outcome.Interrupted], with every call answered (calls not yet run get
     * a "not run" result), so nothing is cut off mid-call. A scheduled run passes "the user took over"
     * (docs/design/scheduled-runs.md). Null: never.
     */
    val stopAtBoundary: (() -> Boolean)? = null,
    /**
     * Asked after each step, once all its calls have their results: true ends the run before the next
     * request with [Outcome.Interrupted] (the caller knows why). Unlike [stopAtBoundary] it is never asked
     * between a reply and its tool calls, so the step that crossed the line still runs every call. Nothing
     * is added at that boundary (no summary, no [atStepBoundary] notes). A helper passes "its own token
     * budget is used up" (docs/design/subagents.md). Null: never.
     */
    val endAfterStep: (() -> Boolean)? = null,
    /**
     * The task's budget: every request of this run is recorded in it, and between steps a reached limit
     * goes to [budgetGate]. Shared with the helpers this run starts. Null: no budget.
     */
    val budget: RunBudget? = null,
    /** Asked when a limit is reached between steps; null (or false) stops the run. */
    val budgetGate: BudgetGate? = null,
    /**
     * One last chance when the budget stops the run (the gate said stop): this note is appended as a hidden
     * message and the run gets a few more steps, without the budget checked, to finish from
     * what it has ([AgentLoop.BUDGET_WRAP_UP_STEPS]), then stops as it would have. New helpers stay refused (the budget is still reached).
     * Set by a workflow whose plan asks for it, such as the research workflow's report
     * (docs/design/deep-research.md). Null: the budget stops the run outright. Only the user's own chat
     * (depth 0) uses it.
     */
    val budgetWrapUp: String? = null,
    /**
     * Whose turn this run's workspace changes belong to. Null (the user's own chat): this chat and its
     * current turn. A helper passes its parent's, so its edits show under the parent's turn.
     */
    val changeOwner: dev.locus.core.agent.tools.ChangeOwner? = null,
    /**
     * The fallback chain: models to switch to, in order, when this run's model can't answer (see
     * [Failover] and docs/design/fallbacks.md). The request stays exactly the same (system prompt,
     * tools, messages), so it's valid for any of them; only the provider's cache is lost. Empty: none.
     */
    val fallbacks: List<FallbackModel> = emptyList(),
    /** How notes name this run's own model, e.g. "claude-opus-5-5 (Anthropic)"; null uses [model]. */
    val modelLabel: String? = null,
    /**
     * Whether this run's own model can see images in a tool's result (view_image): its vision, and NO for
     * on-device models, which get tool results as text. After a fallback the backup's vision applies.
     */
    val vision: dev.locus.core.llm.Support = dev.locus.core.llm.Support.UNKNOWN,
    /** Whether this run's own model listens to recordings (docs/design/audio-files.md); the backup's after a fallback. */
    val audio: dev.locus.core.llm.Support = dev.locus.core.llm.Support.UNKNOWN,
    /**
     * Compaction inside the run: at a step boundary once the last request used
     * [CompactionSetup.threshold] of the window, and when the provider rejects a request as too long
     * for its context window (the step is then sent once more). Null: neither, and an overflow fails
     * the run. See docs/design/compaction.md.
     */
    val compaction: CompactionSetup? = null,
    /**
     * Hosts the user set up in Locus (model providers, MCP servers, connectors), trusted like hosts they
     * typed once the run is tainted (see [Taint]). Read for every gated call. Null: none.
     */
    val trustedHosts: (suspend () -> Set<String>)? = null,
    /**
     * Manifests of the skills this run loads with `skill_use`: once a declared skill is active, calls
     * outside its manifest ask first (see [SkillScope]). Null: skills aren't checked.
     */
    val skillManifests: SkillManifests? = null,
    /**
     * A helper's parent run's limits (the spawning call's [ToolCallContext.run]): its read-only state,
     * chat and project limits, workflow scope, taint and loaded skills. This run is held to them as well
     * as to its own ([RunScope.and]), so a helper is never less restricted than its parent. Null for a
     * run of its own: it starts from what its history holds, with the hosts its user typed.
     */
    val inherited: RunScope? = null,
    /** Who is acting, passed to tools for provenance (see [ToolCallContext.author]). */
    val author: String = MemoryAuthor.AGENT,
    /**
     * The project this run is for: its tool calls (and saved long output) resolve the workspace in the
     * project's folder, Linux mounts that folder, and memory tools use the project's memory. Null:
     * the whole workspace and global memory. See [ChatScope] and docs/design/projects.md.
     */
    val scope: dev.locus.core.model.ChatScopeSpec? = null,
    /**
     * The chat's remembered approvals ("Allow for this chat", "Always allow …"), bound to its chat and
     * project. Null: none apply and none are offered (helpers, background runs). They only turn an Ask
     * into an Allow; see [ApprovalScopes] and docs/design/remembered-approvals.md.
     */
    val approvals: ApprovalMemory? = null,
    /**
     * The evidence-based completion check ([CompletionCheck]): when the model ends a turn with
     * something concrete still open, one hidden note asks it to finish, verify, or say what's
     * unverified, and the run goes on once more. At most once per task. Only the user's own chat turns
     * it on; it's skipped in read-only runs, in Read-only and plan mode, and for helpers.
     */
    val completionCheck: Boolean = false,
    /**
     * The task's tracked changes ([CodeChange]), given the ids of its turns: what the completion check counts beside
     * the transcript's own edits (a helper's, a command's under snapshots, a linked machine's). Asked only when the
     * check runs; a failure is ignored. Null: the transcript alone.
     */
    val trackedChanges: (suspend (turnIds: Set<String>) -> List<CodeChange>?)? = null,
    /**
     * Keep the conversation's prompt-cache entry for an hour where the provider lets the request choose
     * ([ChatRequest.longCache]): the user's own interactive chats, which pause between turns. Helpers,
     * reflection and background runs work in short bursts and keep the default.
     */
    val longCache: Boolean = false,
    /** Whether the user picked a thinking level for this chat ([ChatRequest.think]). Null for helpers. */
    val think: Boolean? = null,
    /**
     * Clear old tool results from what's sent once the provider's cache has surely expired ([ColdClearing];
     * Settings → Agent). Applied per request with the serving model's format, so never on Anthropic, and
     * after a fallback with the backup's. The store is never touched.
     */
    val coldClearing: Boolean = false,
    /** What the user left out of the chat's context ([LeftOut], docs/design/leave-out.md); null for nothing. */
    val leftOut: dev.locus.core.model.LeftOutMessages? = null,
    /**
     * Where a [readOnly], [unattended] run's calls to [Proposals.TOOLS] go instead of being refused: recorded as
     * proposals the user approves later in Needs you, with a result telling the model so (docs/design/needs-you.md).
     * Only the run's own agent proposes ([depth] 0); its helpers still refuse. Null: refused, as before.
     */
    val proposals: ProposalSink? = null,
    /**
     * The project's rules (docs/design/rules.md): block matching commands, run commands after edits and before
     * the task finishes. Helpers inherit them through [inherited]. Null: no rules (outside projects).
     */
    val rules: ProjectRuleHooks? = null,
) {
    /**
     * Whether requests name their chat for on-device state kept between sessions ([ChatRequest.chatId]): the user's own
     * chat only. A helper's run is its own short transcript, and a scheduled run's saved state would push the chats the
     * user reopens out of the cache.
     */
    val keepsChatState: Boolean get() = depth == 0 && !unattended
}

/**
 * One model of the fallback chain. [open] builds it when it's needed (and may fail, e.g. no key).
 * [capabilities] is what's known of it (docs/design/model-capabilities.md): a backup known not to
 * serve the request (no tool calling, no vision, too small a window) is skipped.
 */
class FallbackModel(
    val providerId: String,
    val model: String,
    val label: String,
    val capabilities: ModelCapabilities = ModelCapabilities.UNKNOWN,
    /**
     * The backup's own window, read once it serves the run (#765): most runs never fall back, and a backup's window
     * may need its provider's model list fetched. Null: the run's own [AgentConfig.compaction] and no window to show.
     */
    val window: (suspend () -> FallbackWindow)? = null,
    val open: suspend () -> ChatModel,
)

/**
 * What changes with the model once a backup serves a run (#765): how the run compacts ([compaction], built from the
 * backup's window, server-side compaction and price step as [AgentConfig.compaction] is from the run's own), and the
 * window the chat measures it against ([window], told in [AgentEvent.FellBack]); each null when unknown.
 */
class FallbackWindow(val compaction: CompactionSetup?, val window: Int?)

class AgentLoop(
    private val model: ChatModel,
    private val tools: ToolRegistry,
    /** The user's policy for a tool, asked for every call, so a setting changed while the run works counts from the next one. */
    private val policyFor: suspend (Tool) -> ToolPolicy,
    private val gate: ApprovalGate,
    private val store: TranscriptStore,
    private val config: AgentConfig = AgentConfig(),
    private val ids: () -> String,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Why [policyFor] refuses a tool when the setting that refuses it is another tool's (a linked project's
     * run_command follows ssh_exec), in English for the model; null: the tool's own setting.
     */
    private val denialFor: suspend (Tool) -> String? = { null },
    /**
     * In Auto: whether a tool's Ask is the user's own choice, which still asks, rather than the tool's default, which Auto
     * decides. Asked for every call, like [policyFor].
     */
    private val askedByChoice: suspend (Tool) -> Boolean = { true },
    /** Times the waits for the network ([NetworkOutage]); not [clock], which the phone may set when it's back online. */
    private val time: kotlin.time.TimeSource = kotlin.time.TimeSource.Monotonic,
) {

    /**
     * The run's limits: its own (from [config]) held together with its parent's, for a helper. Every
     * call is checked against this, and the calls it runs publish it to the helpers they start.
     */
    private val limits: RunScope = RunScope(
        readOnly = config.readOnly,
        restrict = config.restrict,
        escalate = config.escalate,
        skills = config.skillManifests?.let { SkillSeed(emptySet(), it) },
        project = config.scope,
        trustedHosts = config.trustedHosts,
        rules = config.rules,
        policy = policyFor,
    ) and config.inherited

    /** Proposals this run has recorded ([AgentConfig.proposals]); at most [Proposals.MAX_PER_RUN]. */
    private val proposed = java.util.concurrent.atomic.AtomicInteger()

    /** The answer a resumed call parked on, for its card ([answerParked]); taken by the first card that matches. */
    private val parkedReply = java.util.concurrent.atomic.AtomicReference<ParkedAnswer?>(null)

    /** A call parked ([ApprovalParked]) inside [executeAll]: the step's results so far, for [Outcome.Parked]. */
    private class Parking(val done: List<Part.ToolResult>, val request: ApprovalRequest, cause: ApprovalParked) : Exception(cause)

    /**
     * Runs the model ↔ tools loop for [conversation] until the model stops calling tools.
     * [history] must already include the user's latest message.
     *
     * With [resume], the run goes on from where an earlier one parked ([Outcome.Parked]): [history] still ends on
     * the parked step's assistant message, the parked call is answered with the user's reply (a denial runs nothing;
     * an approval runs it once, through today's checks, asking again only if they now ask for more than the card
     * showed), the calls after it run as they would have, and the step's results are stored together.
     */
    fun run(conversation: Conversation, history: List<Message>, resume: ParkedAnswer? = null): Flow<AgentEvent> = flow {
        // A summary started in the background runs beside the steps, as a child of this run: it ends with it.
        val context = currentCoroutineContext()
        val scope = CoroutineScope(context + SupervisorJob(context[Job]))
        val early = EarlySummary(scope)
        try {
            steps(conversation, history, early, resume).collect { event ->
                // One that came back unused was billed: it's counted before the run ends ([AgentEvent.SummaryUnused]).
                if (event is AgentEvent.Finished) unused(early.leftover())
                emit(event)
            }
        } catch (e: CancellationException) {
            early.stopped()
            throw e
        } finally {
            scope.cancel()
        }
    }

    private fun steps(conversation: Conversation, history: List<Message>, early: EarlySummary, resume: ParkedAnswer?): Flow<AgentEvent> = flow {
        val s = StepRun(conversation, history, early, resume?.step)
        if (resume != null) {
            s.step++
            resumed(s, resume)?.let { outcome ->
                emit(AgentEvent.Finished(outcome))
                return@flow
            }
        }
        while (true) {
            s.step++
            val outcome = stopBeforeStep(s) ?: step(s) ?: continue
            emit(AgentEvent.Finished(outcome))
            return@flow
        }
    }

    /**
     * One run of [steps]: what it fixes when it starts, and what it carries from one step to the next (the step
     * number, when it last summarised, whether it sent the completion note, the budget's wrap-up). Its phases
     * read and change it in the order the steps run them.
     */
    private inner class StepRun(val conversation: Conversation, history: List<Message>, val early: EarlySummary, parked: ParkedStep? = null) {
        val transcript = history.toMutableList()
        val serving = Serving(
            model,
            if (config.providerId == null && config.model == null) conversation.providerId to conversation.modelOverride else config.providerId to config.model,
        )
        var review = reviewOf(config.reviewer, history)
            private set

        /** Auto turned on or off since the last step counts from this one's calls. */
        suspend fun refreshReview() {
            config.reviewerChanged?.invoke(review?.setup?.mode ?: ReviewerMode.OFF)?.let { review = reviewOf(it.setup, transcript) }
        }

        private fun reviewOf(setup: ReviewerSetup?, messages: List<Message>): RunReview? =
            setup?.takeIf { !limits.readOnly && it.mode != ReviewerMode.OFF }?.let { RunReview(it, it.trustedMessages ?: trusted(messages, scrub = it.scrubber::scrub)) }

        val cacheKey = config.cacheKey ?: PromptCacheKey.forChat(conversation.id)
        // A resumed run's step already had results before it parked: they tainted it then, and do again.
        val taint = newTaint(history + listOfNotNull(parked?.let { Message("parked", conversation.id, Role.TOOL, it.done, 0) })) { serving.vision }
        val budget = config.budget?.takeIf { it.active }
        // The model paces itself against the token budget where the provider supports it. Only the chat's
        // own agent is told: a helper gets a part of the task, not all of it. The value never changes
        // within a chat (Continue doesn't resend a bigger one), so the prompt cache stays valid.
        val serverBudget = budget?.budget?.tokens?.takeIf { config.depth == 0 }
        var step = 0
        // The step after which the transcript was last summarised at the threshold.
        var compactedAtStep = Int.MIN_VALUE / 2
        // Whether this run already sent its completion-check note (the transcript is checked too, for the task).
        var completionAsked = false
        // That note's id, when this run sent it: an empty reply right after it is the model having nothing to add.
        var completionNote: String? = null
        // Whether the last step's reply had no answer and was asked once more (EmptyReply); cleared by a real reply.
        var emptyRetried = false
        // Answers cut off by the output limit, and turns the provider paused, in a row (OutputLimit).
        var continues = 0
        var pauses = 0
        // The stored reply's calls while they have no stored result: a run that ends meanwhile answers them (#522).
        var dangling: List<Part.ToolCall> = emptyList()

        /** The results of [dangling]'s calls while they are being stored: what they really did, should that fail. */
        var unstored: Message? = null
        // Whether the MCP servers' tools were fetched for provider-native search before the first request (DiscoverableTools.warm).
        var warmed = false
        // Stops a model that keeps calling tools it can't use, whatever the model (ToolLoopGuard).
        val loopGuard = ToolLoopGuard(unattended = config.unattended)
        // Set once the budget stopped the run and it's finishing from what it has ([AgentConfig.budgetWrapUp]):
        // the limit it reached, and the steps it has left.
        var wrapUp: Pair<BudgetLimit, Int>? = null
        // This step's request as last sent (rebuilt after a fallback), and its reply.
        lateinit var sent: ChatRequest
        lateinit var streamed: Streamed
    }

    /** How the run ends before this step starts, or null: a stop asked at the boundary, the step limit, the budget. */
    private suspend fun FlowCollector<AgentEvent>.stopBeforeStep(s: StepRun): Outcome? = when {
        // A step boundary: everything before it is answered, so stopping here leaves a valid transcript.
        config.stopAtBoundary?.invoke() == true -> Outcome.Interrupted
        config.maxSteps != null && s.step > config.maxSteps -> Outcome.StepLimitReached(config.maxSteps)
        // The only place a budget stops a run: between steps, after every call of the last step has
        // its result, so nothing is cut off mid-tool and the transcript stays valid to continue.
        else -> s.budget?.let { b -> budgetStop(s, b) }
    }

    private suspend fun FlowCollector<AgentEvent>.budgetStop(s: StepRun, b: RunBudget): Outcome? {
        val finishing = s.wrapUp
        return if (finishing != null) wrapUpStop(s, b, finishing) else limitStop(s, b)
    }

    /** Finishing after the budget: no more checks, only the steps it was given. */
    private fun wrapUpStop(s: StepRun, b: RunBudget, finishing: Pair<BudgetLimit, Int>): Outcome? {
        val (limit, left) = finishing
        if (left <= 0) return Outcome.BudgetStopped(limit, b.stopMessage(limit), b.reached(limit, paused = false))
        s.wrapUp = limit to left - 1
        return null
    }

    /** Asks [AgentConfig.budgetGate] about each limit the budget reached; a no stops the run, or starts its wrap-up. */
    private suspend fun FlowCollector<AgentEvent>.limitStop(s: StepRun, b: RunBudget): Outcome? = with(s) {
        while (true) {
            val limit = b.exceeded() ?: break
            val goOn = config.budgetGate?.onLimit(b, limit) == true
            if (!goOn) {
                val note = config.budgetWrapUp?.takeIf { it.isNotBlank() && config.depth == 0 }
                if (note != null) {
                    wrapUp = limit to BUDGET_WRAP_UP_STEPS - 1
                    // The completion check would spend a step on the open checklist; the note already says what's left.
                    completionAsked = true
                    appendAndEmit(Message(ids(), conversation.id, Role.USER, listOf(Part.Text(ModeNote.wrap(note))), clock()), transcript)
                    break
                }
                return Outcome.BudgetStopped(limit, b.stopMessage(limit), b.reached(limit, paused = false))
            }
            b.extend(limit)
        }
        null
    }

    /** One step: its request, the reply, then the end of the task or the reply's calls and the step boundary. Null: another step. */
    private suspend fun FlowCollector<AgentEvent>.step(s: StepRun): Outcome? = with(s) {
        emit(AgentEvent.StepStarted(step))
        warmDiscovery(s)
        send(s)?.let { return it }
        val turn = streamed.turn
        if (EmptyReply.of(turn, pictures = streamed.pictures != null)) return if (turn.callCutOff) callCutOff(s) else unanswered(s)
        emptyRetried = false
        // A finished reply ends both streaks; one that alternates between the two kinds keeps counting both.
        if (turn.stopReason != StopReason.PAUSE_TURN && turn.stopReason != StopReason.MAX_TOKENS) {
            pauses = 0
            continues = 0
        }
        try {
            val replied = storeReply(s)
            // Everything after the reply is what the next request adds beyond its reported usage (the compaction check).
            val tailFrom = transcript.size

            if (turn.toolCalls.isEmpty()) return answered(s, turn, replied)
            val stop = runCalls(s, turn)
            // The step boundary: what the user added while this step ran goes to the end of the
            // transcript, and the next request sees it.
            if (stop == null && (config.maxSteps == null || step < config.maxSteps)) atBoundary(s, turn, tailFrom)
            stop
        } catch (e: Throwable) {
            answerDangling(s, e)
            throw e
        }
    }

    /** Ends the run as cancelled when chat [conversationId] was deleted ([TranscriptStore.gone]). */
    private suspend fun stopIfGone(conversationId: String) {
        if (store.gone(conversationId)) throw ChatDeleted(conversationId)
    }

    /**
     * The run ended (Stop, an error) after the reply with calls was stored and before their results were: each gets
     * one now, so the chat's next request isn't refused for a call without a result (#522). When storing the results is
     * what failed, they're tried once more as they are: the calls ran, and "not run" would have the agent do them again (#873).
     */
    private suspend fun answerDangling(s: StepRun, e: Throwable) {
        val calls = s.dangling.takeIf { it.isNotEmpty() } ?: return
        s.dangling = emptyList()
        withContext(NonCancellable) {
            val text = if (e is CancellationException) CANCELLED else NOT_RUN_AFTER_ERROR
            store.append(s.unstored ?: Message(ids(), s.conversation.id, Role.TOOL, calls.map { skipped(it, text) }, clock()))
        }
    }

    /** Before the run's first request: remote MCP servers not listed yet are listed (briefly), so native tool search offers their typed tools. */
    private suspend fun warmDiscovery(s: StepRun) {
        if (s.warmed) return
        s.warmed = true
        if (tools.discovers) runCatching { tools.discoverable?.warm() }.onFailure { if (it is CancellationException) throw it }
    }

    /**
     * Sends this step's request, summarising once and sending it again if it's too long for the window. Null when
     * [StepRun.streamed] has the reply; else the failure the run ends with.
     */
    private suspend fun FlowCollector<AgentEvent>.send(s: StepRun): Outcome? = with(s) {
        lateinit var request: ChatRequest
        var compactedForOverflow = false
        var summarised = false
        while (true) {
            // Display-only parts (kept reasoning) never go back to the provider. Old tool results are
            // cleared only past a cold-cache boundary, for the model serving it (rebuilt after a fallback).
            val build = {
                ChatRequest(
                    conversation.systemPrompt, ColdClearing.view(sendable(transcript.map { it.forModel() }, serving), clearingFor(serving)), specsFor(conversation.id), cacheKey,
                    taskBudget = serverBudget, deferredTools = deferredFor(conversation.id), longCache = config.longCache,
                    chatId = conversation.id.takeIf { config.keepsChatState }, think = config.think,
                ).also { request = it }
            }
            val e = attemptServing(s, build) { request } ?: break
            val overflow = ContextOverflow.isOverflow(e)
            // Too long for the window: summarise, then send the step once more.
            // The serving model's setup: a backup that took over summarises for its own window (#765).
            val setup = serving.compaction
            if (overflow && !compactedForOverflow && setup != null) {
                compactedForOverflow = true
                // A background summary keeps the turns after it, and the request didn't fit: summarise all of it.
                unused(early.leftover())
                early.tried = false
                if (compact(conversation, transcript, serving, cacheKey, serverBudget, budget, setup, taint, overflow = true)) {
                    summarised = true
                    continue
                }
            }
            val overflowText = if (overflow) overflowText(e, serving.label, summarised) else null
            val message = overflowText?.english ?: e.message ?: e.toString()
            return Outcome.Failed(message, e.llmFailure(), serving.servedBy.first, serving.servedBy.second, overflowText)
        }
        null
    }

    /** [attempt], then what a move to a backup during it changes for a background summary ([dropStaleEarly]). */
    private suspend fun FlowCollector<AgentEvent>.attemptServing(s: StepRun, build: () -> ChatRequest, last: () -> ChatRequest): Exception? {
        val model = s.serving.model
        val setup = s.serving.compaction
        val failure = attempt(s, build, last)
        if (s.serving.model !== model) dropStaleEarly(s, setup)
        return failure
    }

    /**
     * Sends [build]'s request once (with [streamWithRetry]'s retries and fallbacks); [last] is the request as last built.
     * Null when [StepRun.streamed] has the reply; else why it failed, after telling [AgentConfig.onRequest].
     */
    private suspend fun FlowCollector<AgentEvent>.attempt(s: StepRun, build: () -> ChatRequest, last: () -> ChatRequest): Exception? = with(s) {
        val pictures = ReplyPictureKeeper(store, conversation.id)
        try {
            streamed = streamWithRetry(build(), serving, rebuild = build, pictures = pictures, budget = budget)
            sent = last()
            null
        } catch (e: CancellationException) {
            storePictures(pictures, serving)
            throw e
        } catch (e: Exception) {
            val shown = storePictures(pictures, serving)
            config.onRequest?.invoke(last(), shown?.id)
            shown?.let { emit(AgentEvent.MessageAppended(it)) }
            e
        }
    }

    /** Stores what an unfinished reply with a picture had, stored whole even if Stop comes now; null without a picture. */
    private suspend fun storePictures(pictures: ReplyPictureKeeper, serving: Serving): Message? =
        pictures.unfinished(ids(), clock(), serving.servedBy)?.also { withContext(NonCancellable) { store.append(it) } }

    /**
     * A reply with no answer and no calls ([EmptyReply], #494). It is kept for its reasoning only, as a turn no
     * provider is sent ([storeReply]), and never counts as the task's answer: the request goes once more, and a
     * second empty reply ends the run with a failure that says so (Try again, or another model). One cut off by
     * the output limit isn't asked again (the same request would hit it again): it fails at once and says so.
     * After the completion check's note it is the model saying it has nothing to add, so the task is done with
     * the answer before the note.
     */
    private suspend fun FlowCollector<AgentEvent>.unanswered(s: StepRun): Outcome? = with(s) {
        val afterNote = completionNote != null && transcript.lastOrNull()?.id == completionNote
        val reasoned = streamed.reasoning != null
        val cutOff = streamed.turn.stopReason == StopReason.MAX_TOKENS
        storeReply(s, unanswered = true)
        when {
            afterNote -> Outcome.Completed
            cutOff -> EmptyReply.cutOff(serving.label, serving.servedBy)
            !emptyRetried -> null.also { emptyRetried = true }
            else -> EmptyReply.failed(reasoned, serving.label, serving.servedBy)
        }
    }

    /**
     * Bills the reply and stores it, when there is one. Returns whether the model replied. An [unanswered] reply
     * keeps only its reasoning, with no format and no payload, so no adapter sends it (core/llm `EmptyContent`):
     * the next request is the one this step sent.
     */
    private suspend fun FlowCollector<AgentEvent>.storeReply(s: StepRun, unanswered: Boolean = false): Boolean = with(s) {
        val (turn, reasoning, timing) = streamed
        val pictures = streamed.pictures
        val servedBy = serving.servedBy
        // The provider may have answered with another model (Anthropic's server-side fallback): each
        // attempt is priced as the model that ran it, and the reply records the model that answered.
        val answeredBy = turn.servedModel ?: servedBy.second
        recordReply(budget, turn, streamed.estimate, servedBy.first, answeredBy, timing.totalMs)

        val assistant = Message(
            id = ids(),
            conversationId = conversation.id,
            role = Role.ASSISTANT,
            parts = buildList {
                reasoning?.let(::add)
                if (turn.text.isNotEmpty() && !unanswered) add(Part.Text(turn.text))
                pictures?.let(::add)
                addAll(turn.toolCalls)
            },
            createdAt = clock(),
            format = turn.format.takeUnless { unanswered },
            rawPayload = turn.rawPayload.takeUnless { unanswered },
            usage = turn.usage,
            reply = ReplyInfo(
                servedBy.first, answeredBy, timing.firstTokenMs, timing.totalMs,
                serving.fellBackFrom ?: servedBy.second?.takeIf { turn.servedModel != null && turn.servedModel != it },
            ),
        )
        val replied = assistant.parts.isNotEmpty() || assistant.rawPayload != null
        val records = TurnRecords.of(turn, unanswered)
        val stored = if (replied && records.isNotEmpty()) assistant.copy(parts = assistant.parts + records) else assistant
        config.onRequest?.invoke(sent, assistant.id.takeIf { replied })
        if (replied) {
            // Stored whole even if Stop comes now; from here until their results are stored, its calls are answered
            // if the run ends ([answerDangling], #522).
            withContext(NonCancellable) {
                store.append(stored)
                // Deleted meanwhile: the reply wasn't kept, and none of its calls may run. In here, so a Stop can't
                // end the run between the stored reply and [StepRun.dangling], leaving its calls unanswered (#873).
                stopIfGone(conversation.id)
            }
            if (!unanswered) dangling = turn.toolCalls
            transcript += stored
            emit(AgentEvent.MessageAppended(stored))
        }
        replied
    }

    /** A reply without calls: the before-finishing rules or the completion check may send the agent back (null), else the run ends. */
    private suspend fun FlowCollector<AgentEvent>.answered(s: StepRun, turn: AssistantTurn, replied: Boolean): Outcome? = with(s) {
        // Not finished ([OutputLimit]): a paused turn goes back as it is; a cut-off answer is asked to go on.
        if (OutputLimit.unfinished(turn)) return if (OutputLimit.pictureOnly(turn, streamed.pictures)) Outcome.CutOff(paused = false) else unfinished(s, turn)
        // The project's before-finishing rules first (docs/design/rules.md): a failing one sends the agent back, a bounded number of times.
        if (replied && turn.stopReason != StopReason.REFUSAL && beforeFinishApplies(step, transcript)) {
            if (runBeforeFinish(conversation.id, transcript, taint)) return null
        }
        // The completion check: open items in the transcript get one hidden note, then one more step.
        if (replied && turn.stopReason != StopReason.REFUSAL && !completionAsked && completionCheckApplies(step, transcript)) {
            val open = CompletionCheck.open(transcript, CompletionEdits.tracked(config.trackedChanges, transcript), config.scope?.folder)
            if (!open.isEmpty) {
                completionAsked = true
                val note = Message(ids(), conversation.id, Role.USER, listOf(Part.Text(ModeNote.wrap(CompletionCheck.note(open)))), clock())
                completionNote = note.id
                appendAndEmit(note, transcript)
                return null
            }
        }
        if (turn.stopReason == StopReason.REFUSAL) Outcome.Refused(turn.refusalDetail) else Outcome.Completed
    }

    /** Nothing but half a call before the output limit: its reasoning is kept as an [unanswered] reply's is, and the call is asked for again. */
    private suspend fun FlowCollector<AgentEvent>.callCutOff(s: StepRun): Outcome? = with(s) {
        storeReply(s, unanswered = true)
        unfinished(s, streamed.turn)
    }

    /** A reply without calls that didn't finish ([OutputLimit]): another step, or [Outcome.CutOff] past the limit. */
    private suspend fun FlowCollector<AgentEvent>.unfinished(s: StepRun, turn: AssistantTurn): Outcome? = with(s) {
        if (turn.stopReason == StopReason.PAUSE_TURN) return if (++pauses > OutputLimit.PAUSE_ROUNDS) Outcome.CutOff(paused = true) else null
        if (++continues > OutputLimit.CONTINUES) return Outcome.CutOff(paused = false)
        appendAndEmit(Message(ids(), conversation.id, Role.USER, listOf(Part.Text(ModeNote.wrap(if (turn.callCutOff) OutputLimit.CALL_NOTE else OutputLimit.NOTE))), clock()), transcript)
        null
    }

    /**
     * Answers every call of the reply (running them, or not) and stores the results. How the run ends after them, or
     * null. [resume]: the reply is the one an earlier run parked on, answered now. A call nobody answered in time
     * parks the run ([Outcome.Parked]): nothing of the step is stored, so it can go on from exactly there.
     */
    private suspend fun FlowCollector<AgentEvent>.runCalls(s: StepRun, turn: AssistantTurn, resume: ParkedAnswer? = null): Outcome? = with(s) {
        taint.repaired.clear()
        taint.repaired += turn.repairedCallIds
        // Asked to stop while the reply streamed: none of its calls runs, but each is answered.
        val interrupted = config.stopAtBoundary?.invoke() == true
        val results = try {
            when {
                interrupted -> turn.toolCalls.map { skipped(it, "Not run: the user took over this chat, so the run stopped here.") }
                else -> when (turn.stopReason) {
                // A refusal or truncation can cut a tool call off mid-input: never run that turn's tools,
                // but still answer every call so the transcript stays valid for the next request.
                StopReason.REFUSAL -> turn.toolCalls.map { skipped(it, "Not run: the response was declined.") }
                StopReason.MAX_TOKENS -> turn.toolCalls.map { skipped(it, "Not run: your output hit the token limit mid-call. Retry with smaller arguments, e.g. write the file in parts.") }
                else -> executeStep(s, turn, resume)
                }
            }.let { if (interrupted) it else loopGuard.hint(turn.toolCalls, it) }
        } catch (p: Parking) {
            // Left unanswered on purpose: the parked approval answers it later (ParkedApprovals).
            dangling = emptyList()
            val assistant = transcript.last { it.role == Role.ASSISTANT }
            return Outcome.Parked(ParkedStep(assistant.id, p.request, p.done, turn.repairedCallIds))
        }
        val answers = Message(ids(), conversation.id, Role.TOOL, results, clock())
        unstored = answers
        withContext(NonCancellable) { store.append(answers) }
        unstored = null
        dangling = emptyList()
        transcript += answers
        emit(AgentEvent.MessageAppended(answers))
        if (interrupted) return Outcome.Interrupted
        // The project's after-edit rules (docs/design/rules.md): their notes follow this step's results.
        if (turn.stopReason != StopReason.REFUSAL) runAfterEdits(conversation.id, turn.toolCalls, results, transcript, taint)
        stopAfterCalls(s, turn, results)
    }

    /** The step's calls run, or for a [resume], the parked call answered and the ones after it run. */
    private suspend fun FlowCollector<AgentEvent>.executeStep(s: StepRun, turn: AssistantTurn, resume: ParkedAnswer?): List<Part.ToolResult> = with(s) {
        val notes = DiscoveryTools.notes(conversation.toolDiscovery)
        refreshReview()
        if (resume == null) return executeAll(conversation.id, turn.toolCalls, transcript, review, taint, notes, onStored = { dangling = emptyList() })
        val at = turn.toolCalls.indexOfFirst { it.id == resume.step.callId }
        val done = resume.step.done
        // The results it had are those of the calls before the parked one, in order; anything else can't be trusted.
        check(at >= 0 && done.map { it.callId } == turn.toolCalls.take(at).map { it.id }) { "The parked step doesn't match its message." }
        taint.pictures.resume(done)
        return done + executeAll(conversation.id, turn.toolCalls.drop(at), transcript, review, taint, notes, prior = done, parked = resume, onStored = { dangling = emptyList() })
    }

    /**
     * The step an earlier run parked on, answered now ([run]'s resume): the assistant message is the transcript's
     * last, its calls are run from the parked one on, and the run goes on from the step boundary as it would have.
     */
    private suspend fun FlowCollector<AgentEvent>.resumed(s: StepRun, resume: ParkedAnswer): Outcome? = with(s) {
        emit(AgentEvent.StepStarted(step))
        val assistant = transcript.lastOrNull { it.id == resume.step.assistantId }?.takeIf { ParkedApprovals.stillParked(resume.step, transcript) }
            ?: return Outcome.Failed("The call waiting for your approval is no longer the last thing in this chat, so the task can't go on from it.")
        val turn = AssistantTurn(assistant.text, assistant.toolCalls, StopReason.TOOL_USE, model.format, null, repairedCallIds = resume.step.repaired)
        val tailFrom = transcript.size
        val stop = runCalls(s, turn, resume)
        if (stop == null && (config.maxSteps == null || step < config.maxSteps)) atBoundary(s, turn, tailFrom)
        stop
    }

    /** How the run ends once every call of the step has its result, or null: a refusal, a turn-ending tool, a loop, the caller's limit. */
    private fun stopAfterCalls(s: StepRun, turn: AssistantTurn, results: List<Part.ToolResult>): Outcome? = when {
        turn.stopReason == StopReason.REFUSAL -> Outcome.Refused(turn.refusalDetail)
        endsTurn(turn, results) -> Outcome.Completed
        // Every call of this step has its result, so stopping here leaves a transcript the next turn continues.
        // A reply cut off mid-call counts only toward the output-limit rule (#523).
        else -> s.loopGuard.afterStep(turn.toolCalls, results, cutOff = turn.stopReason == StopReason.MAX_TOKENS)?.let { loop -> Outcome.ToolLoopStopped(loop) }
            // The caller's own limit (a helper's token budget): every call of this step has its result, so end here.
            ?: Outcome.Interrupted.takeIf { config.endAfterStep?.invoke() == true }
    }

    /** A proposed plan waits for the user: stop without asking the model for more. A call_tool counts as the tool it ran. */
    private fun endsTurn(turn: AssistantTurn, results: List<Part.ToolResult>): Boolean {
        val ran = turn.toolCalls.associate { c -> c.id to tools.resolve(c).call.name }
        return results.any { r -> !r.isError && tools[ran[r.callId] ?: r.toolName]?.endsTurn == true }
    }

    /** The step boundary, while the run can take another step: compaction, then what the user added meanwhile. */
    private suspend fun FlowCollector<AgentEvent>.atBoundary(s: StepRun, turn: AssistantTurn, tailFrom: Int): Unit = with(s) {
        // Compaction comes first, with every call of this step answered, so no call is cut off
        // from its result; the user's messages then follow the summary, mid-task notes and all.
        // By the serving model's window: a backup's own after a fallback (#765).
        serving.compaction?.let { setup -> compactAtBoundary(s, turn, tailFrom, setup) }
        // It runs with this step's tool-call context, so a call the user runs here (Run anyway)
        // belongs to this turn: its workspace changes, budget, project and taint.
        config.atStepBoundary?.let { boundary ->
            withContext(callContext(conversation.id, STEP_BOUNDARY_CALL, transcript, review, taint) + ChatScope.element(limits.project)) { boundary() }
        }?.forEach { added ->
            appendAndEmit(added, transcript)
            review?.trust(added)
            // A call result Locus added (Run anyway) counts for the rest of this run as it would for the next one.
            taint.read(listOf(added))
            // A helper's notes come from the agent that started it, not from the user.
            if (limits.taint == null) {
                val typed = trustedUserMessages(listOf(added))
                taint.userHosts += Taint.hostsIn(typed)
                taint.userText += typed
            }
        }
    }

    /** Summarises at the threshold (with the summary started in the background, when there is one), or starts that summary early. */
    private suspend fun FlowCollector<AgentEvent>.compactAtBoundary(s: StepRun, turn: AssistantTurn, tailFrom: Int, setup: CompactionSetup): Unit = with(s) {
        // This step's results, and what came after them: the after-edit rules' output, images.
        val pending = Compaction.estimateTokens(sendable(transcript.drop(tailFrom), serving))
        // A server that reports no usage (#528): estimated from what the step sent and got back, or the threshold never
        // comes. From the transcript, not the request, which a step resumed after a parked approval never sent.
        val used = turn.usage ?: UsageEstimate.of(
            ChatRequest(conversation.systemPrompt, sendable(transcript.take(tailFrom).map { it.forModel() }, serving), specsFor(conversation.id)),
            outputChars = 0,
        )
        val context = used.context + pending
        // Not again right after one: if the summary alone is that big, another won't help.
        if (step > compactedAtStep + 1 && Compaction.due(used, setup, pending)) {
            // The summary started in the background when there is one (waiting for it if it's still out),
            // else the ordinary one.
            val compacted = useEarly(conversation, transcript, serving, budget, setup, taint, context, early) ||
                compact(conversation, transcript, serving, cacheKey, serverBudget, budget, setup, taint, overflow = false)
            if (compacted) compactedAtStep = step
            early.tried = false
        } else if (setup.background && startsEarly(s) && Compaction.due(used, setup, pending, early = true)) {
            startEarly(s, turn, setup, context)
        }
    }

    /**
     * The run just moved from a model that compacted by [before] to a backup (#765). A background summary still out is
     * dropped: it would be waited for on the model that just failed. So is one that came back when the backup compacts
     * later: by then too much would follow it, and it would keep the backup's own from starting. So is one that failed,
     * for the same reason. One that came back for a backup that compacts no later is kept for the threshold.
     */
    private suspend fun FlowCollector<AgentEvent>.dropStaleEarly(s: StepRun, before: CompactionSetup?): Unit = with(s) {
        val now = serving.compaction?.limit ?: Int.MAX_VALUE
        if (early.succeeded && now <= (before?.limit ?: 0)) return
        unused(early.leftover())
        early.tried = false
    }

    /** Whether a summary may start in the background now: not right after one, with enough to summarise, on a model that keeps turns. */
    private fun startsEarly(s: StepRun): Boolean = with(s) {
        !early.tried && step > compactedAtStep + 1 && transcript.size >= MIN_COMPACT_MESSAGES && Compaction.keepsTurnsAfterSummary(serving.model.format)
    }

    /**
     * About 70% of the window: start the summary now, beside the run, so it's ready by the threshold.
     * It's exactly the summary request the threshold would send here (the next turn's prefix plus
     * the question), so it reads the same cache; the run's own requests don't change.
     */
    private fun startEarly(s: StepRun, turn: AssistantTurn, setup: CompactionSetup, context: Int): Unit = with(s) {
        early.tried = true
        val covered = transcript.toList()
        val ask = Message(ids(), conversation.id, Role.USER, emptyList(), clock())
        val request = Compaction.request(conversation.systemPrompt, sendable(covered, serving), specsFor(conversation.id), cacheKey, serverBudget, setup.prompt, ask, clearingFor(serving))
            .copy(deferredTools = deferredFor(conversation.id))
        // If it's cancelled before it comes back, its prompt is counted from this: the context plus the
        // question, the part the last request read or wrote in the provider's cache read from it again.
        val cached = turn.usage?.takeIf { it.cacheRead > 0 || it.cacheWrite > 0 }?.input ?: 0
        val estimate = TokenUsage(input = context + Compaction.estimateTokens(setup.prompt), output = 0, cacheRead = cached)
        early.start(request, serving, covered, context, estimate)
    }

    /**
     * Whether the completion check may run now: the user's own chat turned it on, the run can still
     * take another step, it isn't read-only (the run, or the chat's mode right now) or in plan mode,
     * nobody stopped it, and the task hasn't had its note yet.
     */
    private suspend fun completionCheckApplies(step: Int, transcript: List<Message>): Boolean {
        if (!config.completionCheck || config.depth > 0 || limits.readOnly) return false
        if (config.maxSteps != null && step >= config.maxSteps) return false
        if (!currentCoroutineContext().isActive) return false
        if (config.chatReadOnly?.invoke() == true) return false
        if (CompletionCheck.taskStart(transcript)?.let(ModeNote::isPlanMode) == true) return false
        return !CompletionCheck.alreadyAsked(transcript)
    }

    /**
     * Whether before-finishing rules may run now: the user's own chat has rules, the run can still take another
     * step, it isn't read-only (the run, or the chat's mode now) or in plan mode, nobody stopped it, and the task
     * did something they should check ([RuleHooks.taskDidWork]).
     */
    private suspend fun beforeFinishApplies(step: Int, transcript: List<Message>): Boolean {
        if (limits.rules == null || config.depth > 0 || limits.readOnly) return false
        if (config.maxSteps != null && step >= config.maxSteps) return false
        if (!currentCoroutineContext().isActive) return false
        if (config.chatReadOnly?.invoke() == true) return false
        if (CompletionCheck.taskStart(transcript)?.let(ModeNote::isPlanMode) == true) return false
        return RuleHooks.taskDidWork(CompletionCheck.task(transcript))
    }

    /**
     * Runs the active before-finishing rules. When one fails and the task has rounds left, appends their note and
     * returns true (the run takes another step). On the last round the note says so and the turn ends; a rule that
     * failed earlier in the task and passes now gets a short note.
     */
    private suspend fun FlowCollector<AgentEvent>.runBeforeFinish(conversationId: String, transcript: MutableList<Message>, taint: RunTaint): Boolean {
        val hooks = limits.rules ?: return false
        val rules = RuleHooks.beforeFinish(hooks.rules())
        if (rules.isEmpty() || !hooks.canRun()) return false
        val task = CompletionCheck.task(transcript)
        val used = dev.locus.core.model.RuleNote.finishRounds(task)
        // Out of rounds already (an earlier run of this task ended on the last failure): nothing more to say.
        if (used > dev.locus.core.model.ProjectRules.MAX_FINISH_ROUNDS) return false
        val failedBefore = dev.locus.core.model.RuleNote.failedBeforeFinish(task)
        val outcomes = rules.map { rule -> rule to runRule(conversationId, hooks, rule, emptyList()) }
        val failed = outcomes.any { !it.second.passed }
        val round = used + 1
        // The first failure and each of the extra rounds after it send the agent back; a failure after the last extra round doesn't.
        val final = failed && round > dev.locus.core.model.ProjectRules.MAX_FINISH_ROUNDS
        val parts = outcomes.flatMap { (rule, outcome) ->
            when {
                !outcome.passed -> RuleRun(rule, emptyList(), outcome, dev.locus.core.model.RuleNote.header(rule, outcome.exitCode, outcome.durationMs, emptyList(), round, final)).also { addRuleTaint(it, taint) }.parts
                rule.name in failedBefore -> listOf(Part.Text(ModeNote.wrap(dev.locus.core.model.RuleNote.nowPasses(rule, outcome.durationMs))))
                else -> emptyList()
            }
        }
        if (parts.isNotEmpty()) appendAndEmit(Message(ids(), conversationId, Role.USER, parts, clock()), transcript)
        return failed && !final
    }

    /** Runs the after-edit rules that cover this step's successful edits, and appends their note. */
    private suspend fun FlowCollector<AgentEvent>.runAfterEdits(
        conversationId: String,
        calls: List<Part.ToolCall>,
        results: List<Part.ToolResult>,
        transcript: MutableList<Message>,
        taint: RunTaint,
    ) {
        val hooks = limits.rules ?: return
        if (limits.readOnly) return
        val paths = RuleHooks.editedPaths(calls, results) { it.decision in RAN }
        if (paths.isEmpty()) return
        val due = RuleHooks.afterEdit(hooks.rules(), paths)
        if (due.isEmpty() || !hooks.canRun()) return
        val parts = due.flatMap { (rule, files) ->
            val outcome = runRule(conversationId, hooks, rule, files)
            RuleRun(rule, files, outcome, dev.locus.core.model.RuleNote.header(rule, outcome.exitCode, outcome.durationMs, files)).also { addRuleTaint(it, taint) }.parts
        }
        appendAndEmit(Message(ids(), conversationId, Role.USER, parts, clock()), transcript)
    }

    /** Runs one rule in the project's scope and records it in Activity. A failure to start counts as a failed run. */
    private suspend fun FlowCollector<AgentEvent>.runRule(conversationId: String, hooks: ProjectRuleHooks, rule: dev.locus.core.model.ProjectRule, files: List<String>): RuleOutcome {
        val startedAt = clock()
        emit(AgentEvent.RuleRunning(rule.name))
        val outcome = try {
            withContext(ChatScope.element(limits.project)) { hooks.run(rule, files) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RuleOutcome(-1, "The rule's command couldn't start: ${e.message ?: e::class.simpleName}", clock() - startedAt)
        }
        emit(AgentEvent.RuleRunning(null))
        store.record(
            AuditEntry(
                id = ids(),
                conversationId = conversationId,
                callId = RULE_CALL_PREFIX + rule.id,
                toolName = dev.locus.core.model.ProjectRules.ENTRY,
                argumentsJson = RuleHooks.entryArgs(rule, files),
                decision = ApprovalDecision.AUTO_ALLOWED,
                resultPreview = RuleHooks.entryResult(outcome).take(500),
                isError = !outcome.passed,
                startedAt = startedAt,
                finishedAt = clock(),
            ),
        )
        return outcome
    }

    /** A rule's output taints the rest of the run like a run_command result (docs/design/rules.md, "Taint"). */
    private fun addRuleTaint(run: RuleRun, taint: RunTaint) {
        taint.sources += run.taintLabel
        if (!run.local) taint.outside += run.taintLabel
        if (!run.local) taint.fromOutside += run.taintLabel
    }

    companion object {
        /** The call id prefix of a rule run's Activity entry and progress event. */
        const val RULE_CALL_PREFIX = "rule:"

        private const val MAX_CONSECUTIVE_DENIALS = 3

        /** How many outside sources the card's line on why a call can't be remembered names. */
        private const val NOTE_SOURCES = 3

        /** What a call reads whose machine is another one than its approved card named. */
        const val MOVED = "Not run: the user approved this call, but where the project's commands run has changed since their card was shown. " +
            "Call it again if it's still needed, so the user sees where it would run now."

        /** What a call reads that a rule for exactly its values let through, when its tool changed before it ran. */
        const val EXACT_CHANGED = "Not run: the connector's tool changed after the remembered approval was checked. Call it again if it's still " +
            "needed, so the user is asked."

        /** Shown on the approval card of a call the on-device adapter rebuilt from unparsed text (AssistantTurn.repairedCallIds). */
        const val REPAIRED_CALL_REASON =
            "Rebuilt call: the on-device model's tool call was malformed and Locus reconstructed it from the text, " +
                "which may include text copied from a page. Check the arguments before allowing it."

        /** The call id of the context [AgentConfig.atStepBoundary] runs with; see [ToolCallContext.forCall]. */
        const val STEP_BOUNDARY_CALL = "step-boundary"

        /** Steps a run gets after its budget stops it, when it has an [AgentConfig.budgetWrapUp]: enough to write, send and answer. */
        const val BUDGET_WRAP_UP_STEPS = 4

        /** A call the run was cancelled before it finished (or reached). */
        private const val CANCELLED = "Cancelled by the user before it finished."

        /** A call after the one that was being handled when Locus itself failed. */
        internal const val NOT_RUN_AFTER_ERROR = "Not run: an internal error stopped the run before this ran."

        /** Decisions under which a call actually ran. */
        internal val RAN = setOf(ApprovalDecision.AUTO_ALLOWED, ApprovalDecision.USER_APPROVED, ApprovalDecision.REVIEWER_ALLOWED, ApprovalDecision.REMEMBERED_ALLOWED)
        private const val MAX_RUN_DENIALS = 15

        /** Fewer messages than this aren't worth summarising (a task, a call and its result is the least). */
        private const val MIN_COMPACT_MESSAGES = 3

        /** A summary request that overflows itself is sent again with less of the transcript, this many tries in all. */
        private const val MAX_COMPACTION_TRIES = 4

        /** A tool's failure that came with no message: what the model reads instead of an empty error. */
        internal const val TOOL_FAILED_SILENTLY = "The tool failed without saying why."

        /** How a [AgentEvent.Retrying] reason starts when the stream broke rather than the provider refused. */
        const val CONNECTION_DROPPED = "The connection dropped"

        /**
         * What a failed run's error says after the provider's words when backups were passed over: this, then
         * "model: why" for each, joined by "; ", then a full stop. The chat words it from its strings.
         */
        const val BACKUPS_SKIPPED = "Backup models skipped: "
    }

    /**
     * Which model a run is on. It starts on the run's own model; after a fallback the rest of the run
     * stays on the backup (the next run starts over on the chat's own model).
     */
    private inner class Serving(var model: ChatModel, var servedBy: Pair<String?, String?>) {
        private var next = 0

        /** What the serving model sees in tool results (see [ToolCallContext.vision]). */
        @Volatile var vision: dev.locus.core.llm.Support = config.vision

        /** Whether the serving model gets the chat's recordings as sound ([sendable]). */
        var audio: dev.locus.core.llm.Support = config.audio
            private set
        val label: String get() = fellBackTo ?: config.modelLabel ?: servedBy.second ?: "the chat's model"
        private var fellBackTo: String? = null

        /** How long the run has been without a connection, over all its requests. */
        val outage = NetworkOutage(time)

        /** The label of the run's own model once a backup answers for it; null while it's still on its own. */
        var fellBackFrom: String? = null
            private set

        /**
         * How the run compacts on the model serving it: [AgentConfig.compaction] on its own model, a backup's own
         * ([FallbackWindow.compaction]) once it serves (#765), so the threshold and an overflow's summary follow its window.
         */
        var compaction: CompactionSetup? = config.compaction
            private set

        val canSwitch: Boolean get() = next < config.fallbacks.size

        /** Backups passed over so far because they can't serve the request, with why. */
        val skipped = mutableListOf<String>()

        /** [e], with the backups that were passed over named, when there were any. */
        fun explain(e: LlmException): LlmException =
            if (skipped.isEmpty()) e else e.withMessage("${e.message}\n$BACKUPS_SKIPPED${skipped.joinToString("; ")}.", cause = e)

        /**
         * Moves to the next backup that can serve [request] and opens, telling the UI with
         * [AgentEvent.FellBack]. Returns false when none is left. Backups known not to meet the request's
         * needs ([ModelRequirements.of]: tools, images, the context so far plus room for a reply) are
         * skipped, and so are those that fail to open (no key). Unknown abilities don't disqualify.
         */
        suspend fun FlowCollector<AgentEvent>.switch(reason: LlmException, request: ChatRequest): Boolean {
            val needs = ModelRequirements.of(request)
            val passedOver = mutableListOf<String>()
            while (next < config.fallbacks.size) {
                val candidate = config.fallbacks[next++]
                val fit = candidate.capabilities.fit(needs)
                if (!fit.usable) {
                    passedOver += "${candidate.label}: ${fit.reason}"
                    skipped += passedOver.last()
                    continue
                }
                val opened = try {
                    candidate.open()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                } ?: continue
                val from = label
                if (fellBackFrom == null) fellBackFrom = config.modelLabel ?: servedBy.second ?: from
                model = opened
                servedBy = candidate.providerId to candidate.model
                fellBackTo = candidate.label
                vision = candidate.capabilities.vision
                audio = candidate.capabilities.audio
                val own = ownWindow(candidate)
                // A run without compaction stays without; else the backup's setup, or the run's own when it has none.
                if (config.compaction != null) compaction = own?.compaction ?: config.compaction
                emit(AgentEvent.FellBack(from, candidate.label, reason.message.orEmpty(), passedOver.toList(), fit.unconfirmedLabel, own?.window))
                return true
            }
            return false
        }
    }

    /**
     * [candidate]'s own window ([FallbackModel.window]), or null when it has none or reading it failed: the backup
     * still serves, on the run's own setup. Never fails the run; a cancelled run still stops.
     */
    private suspend fun ownWindow(candidate: FallbackModel): FallbackWindow? = try {
        candidate.window?.invoke()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /**
     * Summarises [transcript] with the run's current model into a stored [Part.Checkpoint] and swaps
     * the in-memory transcript for its view ([Compaction.view]); the store only grows. The request is
     * the next turn's prefix plus one question, so it reads the provider's cache. When that request
     * overflows as well, the oldest messages are left out of it until it fits. False when no summary came.
     */
    private suspend fun FlowCollector<AgentEvent>.compact(
        conversation: Conversation,
        transcript: MutableList<Message>,
        serving: Serving,
        cacheKey: String,
        taskBudget: Long?,
        budget: RunBudget?,
        setup: CompactionSetup,
        /** What the run has read from outside ([Taint]); the checkpoint keeps it, so a later run starts tainted. */
        taint: RunTaint,
        overflow: Boolean,
    ): Boolean {
        if (transcript.size < MIN_COMPACT_MESSAGES) {
            emit(AgentEvent.CompactionFailed("too little to summarise"))
            return false
        }
        emit(AgentEvent.Compacting(overflow))
        var source: List<Message> = transcript.toList()
        var summary: BilledReply? = null
        val failed = BillTray(clock())
        var failure: Exception? = null
        for (attempt in 1..MAX_COMPACTION_TRIES) {
            val ask = Message(ids(), conversation.id, Role.USER, emptyList(), clock())
            try {
                val summaryRequest = Compaction.request(conversation.systemPrompt, sendable(source, serving), specsFor(conversation.id), cacheKey, taskBudget, setup.prompt, ask, clearingFor(serving))
                summary = summarise(summaryRequest.copy(deferredTools = deferredFor(conversation.id)), serving.model, failed, serving.outage, countCancelled = true) { waiting ->
                    emit(AgentEvent.WaitingForNetwork(waiting))
                    if (!waiting) emit(AgentEvent.Compacting(overflow))
                }
                break
            } catch (e: CancellationException) {
                billStopped(failed.drain(), serving.servedBy, budget, summary = true)
                throw e
            } catch (e: Exception) {
                failure = e
                if (!ContextOverflow.isOverflow(e)) break
                source = Compaction.dropOldest(source, ids()) ?: break
            }
        }
        summaryAttempts(failed, budget, serving.servedBy)
        if (summary == null) {
            emit(AgentEvent.CompactionFailed(failure?.message ?: "no summary"))
            return false
        }
        val turn = summary.turn
        recordReply(budget, turn, summary.estimate, serving.servedBy.first, turn.servedModel ?: serving.servedBy.second, clock() - failed.sentAt)
        Compaction.summaryProblem(turn)?.let { problem ->
            // Billed though it's no summary: the usage records and a helper's limits count it as one not used.
            emit(AgentEvent.SummaryUnused(turn.usage, serving.servedBy.first, turn.servedModel ?: serving.servedBy.second, clock() - failed.sentAt))
            emit(AgentEvent.CompactionFailed(problem))
            return false
        }
        val text = turn.text.trim()
        val checkpoint = Message(ids(), conversation.id, Role.USER, listOf(Compaction.checkpoint(text, transcript, setup.contextWindow, taint.sources, taint.fromOutside, config.leftOut)), clock())
        val replaced = transcript.size
        store.append(checkpoint)
        emit(AgentEvent.MessageAppended(checkpoint))
        transcript.clear()
        transcript += Compaction.view(checkpoint)
        emit(AgentEvent.Compacted(checkpoint, replaced, turn.usage, serving.servedBy.first, turn.servedModel ?: serving.servedBy.second, clock() - failed.sentAt))
        return true
    }

    /**
     * A summary started in the background at [CompactionSetup.earlyLimit] (docs/design/compaction.md, "Starting the
     * summary early"). The request goes out from [scope], a child of the run; only the run's own coroutine reads the
     * result, stores the checkpoint and records the cost, so the transcript, budget and events stay single-threaded.
     */
    private inner class EarlySummary(private val scope: CoroutineScope) {
        /** One per stretch between compactions, so one that failed isn't sent again at every step. */
        var tried = false
        private var pending: Started? = null

        /** Whether one is out, or came back and hasn't been taken. */
        val started: Boolean get() = pending != null

        /** Whether it came back (or failed) already. */
        val done: Boolean get() = pending?.job?.isCompleted == true

        /** Whether it came back with a reply; one that failed has nothing to keep. */
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        val succeeded: Boolean get() = pending?.job?.let { it.isCompleted && it.getCompleted().isSuccess } == true

        /**
         * [estimate] is what the request costs if it's cancelled before its usage comes back: the provider read the
         * prompt all the same.
         */
        fun start(request: ChatRequest, serving: Serving, covered: List<Message>, context: Int, estimate: TokenUsage) {
            val failed = BillTray(clock())
            val model = serving.model
            val outage = serving.outage
            val waiting = MutableStateFlow<Boolean?>(false)
            val job = scope.async {
                try {
                    Result.success(summarise(request, model, failed, outage) { waiting.value = it })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            job.invokeOnCompletion { waiting.value = null }
            pending = Started(job, serving.servedBy, covered, context, estimate, model.format, failed, waiting)
        }

        /** Until it's back (or failed), [tell]s when it begins (true) and stops (false) waiting for the network; a wait already on is told at once. */
        suspend fun followWaits(tell: suspend (Boolean) -> Unit) {
            var told = false
            pending?.waiting?.takeWhile { it != null }?.collect { waiting ->
                if (waiting != told) {
                    told = !told
                    tell(told)
                }
            }
            if (told) tell(false)
        }

        /** The run was stopped: what a summary still held here was billed is counted, one still out from its estimate. */
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        suspend fun stopped() {
            val started = pending ?: return
            pending = null
            val own = when {
                !started.job.isCompleted || started.job.isCancelled -> listOf(Billed(started.estimate, reported = null))
                // One that failed has only its attempts.
                else -> started.job.getCompleted().getOrNull()?.bills.orEmpty()
            }
            billStopped(started.failed.drain() + own, started.servedBy, config.budget?.takeIf { it.active }, summary = true)
        }

        /** Its result, waiting for it if it's still out; null when none was started. */
        suspend fun take(): Taken? {
            val started = pending ?: return null
            // Held until it's here: a stop while the run waits still counts it ([stopped]).
            val result = started.job.await()
            pending = null
            return Taken(started, result)
        }

        /**
         * Its result if it already came back. One still out is cancelled, and its prompt is counted from its estimate:
         * nothing comes back to say what the provider billed, but it was billed for reading the prompt.
         */
        suspend fun leftover(): Taken? {
            val started = pending ?: return null
            if (!started.job.isCompleted) {
                started.job.cancel()
                pending = null
                val turn = AssistantTurn("", emptyList(), StopReason.OTHER, started.format, null, usage = started.estimate)
                return Taken(started, Result.success(BilledReply(turn, estimate = null)), cancelled = true)
            }
            return take()
        }
    }

    private class Started(
        val job: Deferred<Result<BilledReply>>,
        val servedBy: Pair<String?, String?>,
        /** The transcript it summarises: a prefix of the run's. */
        val covered: List<Message>,
        /** How full the context was when it started, in tokens. */
        val context: Int,
        /** What it costs if it's cancelled before its usage comes back ([EarlySummary.start]). */
        val estimate: TokenUsage,
        val format: dev.locus.core.model.ApiFormat,
        /** Its attempts that failed after the provider billed them, until they're counted ([summaryAttempts]), and when the last one was sent. */
        val failed: BillTray,
        /** Whether it waits for the network now ([NetworkWait]); null once it's back or failed. */
        val waiting: StateFlow<Boolean?>,
    )

    /** [cancelled]: it was still out and was dropped, and its usage is [Started.estimate], Locus's estimate. */
    private class Taken(val started: Started, val result: Result<BilledReply>, val cancelled: Boolean = false)

    /**
     * Counts a background summary that came back but isn't used: in the run's budget, and as
     * [AgentEvent.SummaryUnused] for usage records and receipts. Nothing is stored.
     */
    private suspend fun FlowCollector<AgentEvent>.unused(taken: Taken?) {
        val budget = config.budget?.takeIf { it.active }
        taken?.let { summaryAttempts(it.started.failed, budget, it.started.servedBy) }
        val summary = taken?.result?.getOrNull() ?: return
        val durationMs = clock() - taken.started.failed.sentAt
        val turn = summary.turn
        val servedBy = taken.started.servedBy
        // One dropped while still out is counted from its estimate, already in its usage (and its usage records).
        if (taken.cancelled) budget?.record(turn.usage, servedBy.first, servedBy.second, reported = null, durationMs)
        else recordReply(budget, turn, summary.estimate, servedBy.first, turn.servedModel ?: servedBy.second, durationMs)
        val logged = if (taken.cancelled) turn.usage?.let { Billed(it, reported = null).logged } else turn.usage
        emit(AgentEvent.SummaryUnused(logged, servedBy.first, turn.servedModel ?: servedBy.second, durationMs))
    }

    /**
     * Compaction is due: uses the summary started in the background, waiting for it if it's still out. It's stored
     * as a checkpoint that names the last message it covers ([Part.Checkpoint.coversUpTo]), and the transcript
     * becomes its view followed by everything the run added meanwhile ([Compaction.place], as
     * [Compaction.modelContext] rebuilds it). False when there's none, it failed, or it can't be used (then it's
     * counted as unused); the caller then summarises as before.
     */
    private suspend fun FlowCollector<AgentEvent>.useEarly(
        conversation: Conversation,
        transcript: MutableList<Message>,
        serving: Serving,
        budget: RunBudget?,
        setup: CompactionSetup,
        taint: RunTaint,
        /** How full the context is now, in tokens. */
        context: Int,
        early: EarlySummary,
    ): Boolean {
        if (!early.started) return false
        // Still out: the threshold waits for it, as it would for the ordinary summary, which would start later.
        if (!early.done) emit(AgentEvent.Compacting(overflow = false))
        early.followWaits { waiting ->
            emit(AgentEvent.WaitingForNetwork(waiting))
            if (!waiting) emit(AgentEvent.Compacting(overflow = false))
        }
        val taken = early.take() ?: return false
        summaryAttempts(taken.started.failed, budget, taken.started.servedBy)
        val summary = taken.result.getOrNull() ?: return false
        // It may have come back long before it's used here.
        val durationMs = clock() - taken.started.failed.sentAt
        val turn = summary.turn
        val covered = taken.started.covered
        val servedBy = taken.started.servedBy
        val text = turn.text.trim()
        val last = covered.lastOrNull()
        val kept = transcript.drop(covered.size)
        // The serving model's limit: one started before a fallback is judged by the backup's window (#765).
        val limit = setup.limit
        // Checked as the ordinary summary is: one cut off, calling a tool or too short is never stored.
        val usable = last != null && Compaction.summaryProblem(turn) == null && limit != null &&
            // The run's transcript still starts with what it summarised.
            transcript.size >= covered.size && transcript[covered.size - 1].id == last.id &&
            // The turns kept after it must not depend on the exact transcript before them (preserved thinking,
            // encrypted reasoning): neither the model serving now nor any kept reply.
            Compaction.keepsTurnsAfterSummary(serving.model.format) &&
            kept.all(Compaction::keptAfterSummary) &&
            // What came after it, plus its view, leaves a context well under the threshold.
            context - taken.started.context + Compaction.estimateTokens(Compaction.render(conversation.id, Compaction.checkpoint(text, covered, setup.contextWindow, leftOut = config.leftOut))) <=
            limit * Compaction.KEPT_AFTER_SHARE
        if (!usable || last == null) {
            unused(taken)
            return false
        }
        recordReply(budget, turn, summary.estimate, servedBy.first, turn.servedModel ?: servedBy.second, durationMs)
        // It covers what it read: the run's taint so far, and whatever the summarised part read.
        val part = Compaction.checkpoint(text, covered, setup.contextWindow, taint.sources, taint.fromOutside, config.leftOut).copy(coversUpTo = last.id)
        val checkpoint = Message(ids(), conversation.id, Role.USER, listOf(part), clock())
        store.append(checkpoint)
        emit(AgentEvent.MessageAppended(checkpoint))
        Compaction.place(transcript, checkpoint)
        emit(AgentEvent.Compacted(checkpoint, covered.size, turn.usage, servedBy.first, turn.servedModel ?: servedBy.second, durationMs))
        return true
    }

    /** How the request about to go to [serving]'s model clears old tool results ([ColdClearing]); null: it doesn't. */
    private fun clearingFor(serving: Serving): ColdClearing.Policy? = ColdClearing.policyFor(serving.model.format, config.coldClearing)

    /**
     * A summary's reply, not streamed to the UI, retrying transient failures as a step does. Attempts that failed after
     * the provider billed them go to [failed]; the run's own coroutine counts them ([summaryAttempts]). So does one cut
     * short by the run's stop, with [countCancelled]; a background one's is counted from its estimate ([EarlySummary]).
     * Without a network it waits as a step does ([NetworkWait], which [onWait] follows), within the run's [outage].
     * [BillTray.sentAt] tells when the attempt that answered was sent.
     */
    private suspend fun summarise(
        request: ChatRequest,
        model: ChatModel,
        failed: BillTray,
        outage: NetworkOutage,
        countCancelled: Boolean = false,
        onWait: suspend (Boolean) -> Unit,
    ): BilledReply {
        val network = NetworkWait(outage, onWait)
        var attempt = 0
        while (true) {
            var billed = false
            failed.sentAt = clock()
            try {
                return BilledReply.read(model, request, countCancelled) {
                    billed = true
                    failed.add(it)
                }.also { network.answered() }
            } catch (e: LlmException) {
                network.answered()
                if (!e.retryable || attempt >= Failover.retriesFor(e, config.maxRetries)) throw e
                attempt++
                delay(Failover.backoffMs(attempt, e))
            } catch (e: IOException) {
                // As in [streamWithRetry]: only a try that was billed counts while there's no network.
                if (billed) network.answered()
                if (!(billed && attempt >= config.maxRetries) && network.goesAgain(model)) {
                    if (billed) attempt++
                    continue
                }
                if (attempt >= config.maxRetries) throw LlmException(droppedConnection(e), cause = e)
                attempt++
                delay(Failover.backoffMs(attempt, null))
            }
        }
    }

    /** Counts a summary's [failed] attempts, each once, in [budget] and for the usage records. */
    private suspend fun FlowCollector<AgentEvent>.summaryAttempts(failed: BillTray, budget: RunBudget?, servedBy: Pair<String?, String?>) {
        failed.drain().forEach { bill(it, servedBy, budget, summary = true) }
    }

    /** Why a run ended on a context-overflow error, and what the user can do about it. */
    private fun overflowText(e: Exception, model: String, summarised: Boolean) = ContextOverflowText(model, summarised, e.message.orEmpty().take(500))

    /**
     * Chats whose provider refused their strict tool schemas in this loop ([ChatEvent.StrictOff]); recorded on the chat
     * too ([TranscriptStore.strictOff]), so its later runs start strict-off from [ToolRegistry.strict].
     */
    private val looseChats: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private suspend fun strictRefused(conversationId: String) {
        if (looseChats.add(conversationId)) store.strictOff(conversationId)
    }

    /** The declared tools for [conversationId]'s requests: strict as the chat was made, until the provider refuses strict. */
    private fun specsFor(conversationId: String): List<ToolSpec> =
        if (conversationId in looseChats) tools.specs.map { if (it.strict) it.copy(strict = false) else it } else tools.specs

    private fun deferredFor(conversationId: String): List<ToolSpec> =
        tools.requestDeferred().let { d -> if (conversationId in looseChats) d.map { if (it.strict) it.copy(strict = false) else it } else d }

    /** How long a model turn took, on the attempt that succeeded (see [ReplyInfo]). */
    private class Timing(val firstTokenMs: Long?, val totalMs: Long)

    /** [estimate]: what the budget counts for [turn] when the provider reported no usage for it ([UsageEstimate.reply]). */
    private data class Streamed(val turn: AssistantTurn, val reasoning: Part.Reasoning?, val timing: Timing, val estimate: TokenUsage? = null, val pictures: Part.ReplyPictures? = null)

    /**
     * Streams one model turn, retrying transient failures. Also returns what the model showed of its
     * reasoning, timed from where the thinking began (the first reasoning delta) until the answer or a tool call began, and how
     * long the turn took to start streaming and to finish.
     *
     * A connection that drops mid-stream (an [IOException]: reset, unexpected EOF, timeout) is retried
     * with the same bounded backoff as 429/5xx, the partial output discarded through
     * [AgentEvent.Retrying], also when the attempt had started streaming a tool call (a long
     * `write_file` cut off halfway on mobile data). Tools never run during streaming (only after a
     * completed turn), so a retry can't repeat one; the half-streamed call is dropped with the rest.
     * When it dropped because the phone has no network, the retry waits for one ([NetworkWait]) and is counted
     * only if the provider had billed the attempt: a step is never billed for more attempts than its retries allow.
     *
     * When the model can't answer (out of quota, key refused, a `retry-after` too long to wait, or
     * retries spent on rate limits and overload), the same request goes to the next model of the
     * fallback chain ([Serving.switch]), at the same clean point a retry would use: the partial output
     * is discarded, never sent on, so a reply is never stitched from two models. Each model gets its
     * own retries. A dropped connection doesn't switch: it's the phone's network, not the model.
     *
     * [pictures] has those of the last attempt when this ends, however it does.
     */
    private suspend fun FlowCollector<AgentEvent>.streamWithRetry(
        first: ChatRequest,
        serving: Serving,
        pictures: ReplyPictureKeeper,
        rebuild: () -> ChatRequest = { first },
        budget: RunBudget? = null,
    ): Streamed {
        var request = first
        val network = NetworkWait(serving.outage) { emit(AgentEvent.WaitingForNetwork(it)) }
        var attempt = 0
        while (true) {
            val spend = AttemptSpend()
            pictures.startOver()
            var completed: AssistantTurn? = null
            try {
                val sentAt = clock()
                var firstAt: Long? = null
                val reasoning = StringBuilder()
                var thinkingFrom: Long? = null
                var thinkingUntil: Long? = null
                fun stopThinking() {
                    if (thinkingFrom != null && thinkingUntil == null) thinkingUntil = clock()
                }
                serving.model.stream(request).collect { event ->
                    network.answered()
                    if (firstAt == null && event !is ChatEvent.Completed && event !is ChatEvent.UsageSoFar) firstAt = clock()
                    spend.seen(event)
                    pictures.seen(event)
                    when (event) {
                        is ChatEvent.TextDelta -> {
                            stopThinking()
                            emit(AgentEvent.TextDelta(event.text))
                        }
                        is ChatEvent.UsageSoFar -> Unit
                        is ChatEvent.Picture -> stopThinking()
                        is ChatEvent.ReasoningDelta -> {
                            if (thinkingFrom == null) thinkingFrom = clock()
                            // Thinking can resume after a pause (interleaved); time it to the last delta then.
                            thinkingUntil = null
                            reasoning.appendReasoning(event.text)
                            emit(AgentEvent.ReasoningDelta(event.text))
                        }
                        is ChatEvent.ToolCallStarted -> {
                            stopThinking()
                            emit(AgentEvent.ToolCallStarted(event.id, event.name))
                        }
                        is ChatEvent.Completed -> completed = event.turn
                        ChatEvent.StrictOff -> strictRefused(pictures.conversationId)
                    }
                }
                stopThinking()
                val turn = completed ?: throw LlmException("The stream ended without a response.", retryable = true)
                // Requests that failed on one key before another answered (KeyPool) were billed too.
                spend.abandoned(request).forEach { bill(it, serving.servedBy, budget) }
                val doneAt = clock()
                val kept = reasoning.toString().trim().takeIf { it.isNotEmpty() }
                    ?.let { Part.Reasoning(it, (thinkingUntil ?: clock()) - (thinkingFrom ?: clock())) }
                // A turn that arrives in one piece (no deltas) has its first token when it completes.
                val timing = Timing((firstAt ?: doneAt) - sentAt, doneAt - sentAt)
                return Streamed(turn, kept, timing, UsageEstimate.reply(request, turn, reasoning.length, pictures.part != null), pictures.part)
            } catch (e: CancellationException) {
                // A stop just after the reply ended: its own usage, since the requests before it were counted already.
                val cutOff = completed?.let { BilledReply(it, UsageEstimate.reply(request, it, pictures = pictures.part != null)).bills } ?: spend.billed(request)
                billStopped(cutOff, serving.servedBy, budget)
                throw e
            } catch (failure: LlmException) {
                val e = pictures.failed(failure)
                network.answered()
                billFailed(spend, request, serving, budget)
                val spent = !e.retryable || attempt >= Failover.retriesFor(e, config.maxRetries)
                if (serving.canSwitch && (Failover.switchesNow(e) || (spent && Failover.switchesAfterRetries(e)))) {
                    if (with(serving) { switch(e, request) }) {
                        attempt = 0
                        // The backup's own view: its format decides whether old results are cleared.
                        request = rebuild()
                        continue
                    }
                }
                if (spent) throw serving.explain(e)
                val asked = e.retryAfterMs
                if (asked != null && asked > Failover.MAX_WAIT_MS) {
                    throw e.withMessage("${serving.explain(e).message}\nThe provider asked to wait ${waitLabel(asked)} before trying again.", cause = e, retryAfterMs = asked)
                }
                attempt++
                val wait = Failover.backoffMs(attempt, e)
                emit(AgentEvent.Retrying(attempt, e.message.orEmpty(), wait))
                delay(wait)
            } catch (e: IOException) {
                val billed = billFailed(spend, request, serving, budget)
                if (!(billed && attempt >= config.maxRetries) && network.goesAgain(serving.model)) {
                    if (billed) attempt++
                    continue
                }
                val reason = droppedConnection(e)
                if (attempt >= config.maxRetries) throw LlmException(reason, cause = e)
                attempt++
                val wait = Failover.backoffMs(attempt, null)
                emit(AgentEvent.Retrying(attempt, reason, wait))
                delay(wait)
            }
        }
    }

    /**
     * Counts a failed attempt the provider billed (#529): one it had started answering ([AttemptSpend.billed]). In the
     * task budget, priced as the model it went to, and as an [AgentEvent.AttemptBilled] for the usage records. True if it was billed.
     */
    private suspend fun FlowCollector<AgentEvent>.billFailed(spend: AttemptSpend, request: ChatRequest, serving: Serving, budget: RunBudget?): Boolean {
        val bills = spend.billed(request)
        bills.forEach { bill(it, serving.servedBy, budget) }
        return bills.isNotEmpty()
    }

    /**
     * Counts [billed], a request to [servedBy] that didn't become a reply, priced as the model that ran it when that was
     * another one (a server-side fallback). Its estimated part stays marked in both places.
     */
    private suspend fun FlowCollector<AgentEvent>.bill(billed: Billed, servedBy: Pair<String?, String?>, budget: RunBudget?, summary: Boolean = false) {
        val model = billed.model ?: servedBy.second
        budget?.record(billed.usage, servedBy.first, model, billed.reported)
        emit(AgentEvent.AttemptBilled(billed.logged, servedBy.first, model, summary))
    }

    /** Counts [bills] of requests the run's stop cut off, as [bill] does; a cancelled run can't emit ([AgentConfig.onStopped]). */
    private suspend fun billStopped(bills: List<Billed>, servedBy: Pair<String?, String?>, budget: RunBudget?, summary: Boolean = false) {
        if (bills.isEmpty()) return
        withContext(NonCancellable) {
            bills.forEach {
                val model = it.model ?: servedBy.second
                budget?.record(it.usage, servedBy.first, model, it.reported)
                config.onStopped?.invoke(AgentEvent.AttemptBilled(it.logged, servedBy.first, model, summary))
            }
        }
    }

    /**
     * Counts a completed reply ([turn], served by [model]) in [budget]: its reported usage and the attempts that declined
     * before it, else Locus's [estimate] when the provider reported none (#858), which a helper's limits take from
     * [AgentEvent.UsageEstimated]. The turn's own usage, for the stored reply and the usage records, stays as reported.
     */
    private suspend fun FlowCollector<AgentEvent>.recordReply(budget: RunBudget?, turn: AssistantTurn, estimate: TokenUsage?, providerId: String?, model: String?, totalMs: Long?) {
        if (estimate != null) budget?.record(estimate, providerId, model, reported = null, totalMs) else budget?.record(turn.usage, providerId, model, totalMs = totalMs)
        turn.declinedAttempts.forEach { budget?.record(it.usage, providerId, it.model, totalMs = totalMs) }
        estimate?.let { emit(AgentEvent.UsageEstimated(it, providerId, model)) }
    }

    /**
     * Runs a turn's calls and returns their results in the order the model made them.
     *
     * Calls that ask, write, or drive something shared run one at a time, so approvals arrive in
     * order and each sees the effects of the ones before it. A run of two or more consecutive calls
     * that only look and would run without asking anyone ([runsTogether]) runs at the same time, as
     * Codex runs its parallel-safe tools (codex-rs/core/src/tools/parallel.rs). Every call of the step
     * still has its result before the step ends, so budgets, compaction and the user's queued messages
     * see the same step boundary as before, and the transcript is the same as a one-at-a-time run.
     *
     * If the run is cancelled midway, the calls without a result are answered as cancelled so the
     * transcript never has an unanswered call. Anything else that fails on the way (storing an audit entry,
     * spilling a long result to disk, a check before the tool runs) ends the run the same way: the call it
     * was handling is answered as stopped by an internal error that may have let it run, the calls after
     * it as not run, and the results are stored before the error goes on.
     */
    private suspend fun FlowCollector<AgentEvent>.executeAll(
        conversationId: String,
        calls: List<Part.ToolCall>,
        transcript: List<Message>,
        review: RunReview?,
        taint: RunTaint,
        /** Whether the chat's prompt knows Locus's conversion notes ([DiscoveryTools.notes]); without, values are converted silently. */
        notes: Boolean = false,
        /** Results of the step's calls before [calls] (a resumed step's): stored with these if the run stops or parks. */
        prior: List<Part.ToolResult> = emptyList(),
        /** A resumed step: [calls]' first is the parked call, answered with the user's reply ([answerParked]). */
        parked: ParkedAnswer? = null,
        /** Told when the step's results were stored here, because the run stopped or failed midway. */
        onStored: () -> Unit = {},
    ): List<Part.ToolResult> {
        val results = mutableListOf<Part.ToolResult>()
        // How many calls were started: the one being handled when something fails may have run.
        var started = 0
        // A resumed step's parked call runs on its own, never batched.
        val solo = if (parked != null) 0 else -1
        try {
            // A call_tool becomes the call of the tool it names before anything else looks at it (see
            // ToolRegistry.resolve), so it runs exactly as a direct call would. Inside the guard: fixing the
            // arguments suspends, and a Stop then still answers every call (#522).
            val resolved = calls.map { tools.resolve(it) }.map { coerced(conversationId, it, transcript, review, taint) }
                .map { if (notes) it else it.copy(note = null) }
            var i = 0
            while (i < resolved.size) {
                // Decided when the run reaches it, after every call before it has finished (and tainted the run, if it did).
                var end = i
                while (end < resolved.size && end != solo && runsTogether(resolved[end], review, taint)) end++
                if (end - i >= 2) {
                    started = end
                    executeTogether(conversationId, resolved.subList(i, end).map { it.copy(batchedUnder = ToolPolicy.ALLOW) }, transcript, review, taint, into = results)
                    i = end
                } else {
                    started = i + 1
                    results += executeOne(conversationId, resolved[i], transcript, review, taint, parked?.takeIf { i == solo })
                    i++
                }
            }
        } catch (e: ApprovalParked) {
            // Nobody answered in time: nothing of this step is stored, and the run ends waiting for the user.
            throw Parking(prior + results, e.request, e)
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                calls.forEachIndexed { index, call ->
                    if (index < results.size) return@forEachIndexed
                    results += when {
                        e is CancellationException -> skipped(call, CANCELLED)
                        index < started -> skipped(call, internalError(e))
                        else -> skipped(call, NOT_RUN_AFTER_ERROR)
                    }
                }
                store.append(Message(ids(), conversationId, Role.TOOL, prior + results, clock()))
                onStored()
            }
            throw e
        }
        return results
    }

    /** One call, run on its own: [parked] when it's a resumed step's parked call ([answerParked]). */
    private suspend fun FlowCollector<AgentEvent>.executeOne(
        conversationId: String,
        resolved: ResolvedCall,
        transcript: List<Message>,
        review: RunReview?,
        taint: RunTaint,
        parked: ParkedAnswer?,
    ): Part.ToolResult =
        if (parked != null) answerParked(conversationId, resolved, transcript, review, taint, parked) else execute(conversationId, resolved, transcript, review, taint)

    /**
     * The parked call of a resumed step, with the user's reply. A denial runs nothing and checks nothing (a check
     * that now lets it through must not overrule the user's no). An approval runs it through every check against
     * today's settings, without the reviewer (the card the user answered already showed its note); where the checks
     * still ask, the stored answer stands only for a card that asks no more than the one answered
     * ([ParkedApprovals.replyFor]), else the user is asked again.
     */
    private suspend fun FlowCollector<AgentEvent>.answerParked(
        conversationId: String,
        resolved: ResolvedCall,
        transcript: List<Message>,
        review: RunReview?,
        taint: RunTaint,
        parked: ParkedAnswer,
    ): Part.ToolResult {
        if (!parked.reply.answer.allowed) {
            val denied = Ran(
                resolved.original, resolved.call, tools[resolved.call.name], ApprovalDecision.USER_DENIED,
                ToolResult.error(DenyReason.result(parked.reply.reason)), review = null, startedAt = clock(),
            )
            return finish(conversationId, denied, taint)
        }
        parkedReply.set(parked)
        try {
            return execute(conversationId, resolved, transcript, review, taint)
        } finally {
            parkedReply.set(null)
        }
    }

    /**
     * [resolved] with exact, safe type fixes to its arguments ([Tool.coerce]: `"5"` → 5 for an integer), so every
     * check after this, the approval card and the call itself see the fixed values. The model's own call stays as
     * it was in the transcript; its result ends with a note naming what was converted ([ResolvedCall.note]).
     * A call the limits refuse, or whose tool is set to Deny, is left as it is: a tool may ask its server for the schema.
     */
    private suspend fun coerced(conversationId: String, resolved: ResolvedCall, transcript: List<Message>, review: RunReview?, taint: RunTaint): ResolvedCall {
        val tool = tools[resolved.call.name]?.takeIf { resolved.error == null }
        val args = tool?.let { runCatching { LlmJson.parseToJsonElement(resolved.call.argumentsJson) as JsonObject }.getOrNull() }?.takeIf { INVALID_INPUT_KEY !in it }
        val c = if (tool == null || args == null || refusedUnseen(tool, args)) {
            null
        } else {
            withContext(callContext(conversationId, resolved.call.id, transcript, review, taint) + ChatScope.element(limits.project)) {
                runCatching { tool.coerce(args) }.onFailure { if (it is CancellationException) throw it }.getOrNull()
            }
        }
        val value = c?.takeIf { it.changed }?.value as? JsonObject
        return if (value == null) resolved else resolved.copy(call = resolved.call.copy(argumentsJson = value.toString()), note = c?.note())
    }

    /** Whether [tool] is off or the limits refuse the call, so nothing about it needs preparing. */
    private suspend fun refusedUnseen(tool: Tool, args: JsonObject): Boolean = offRefusal(tool, args) != null || limitRefusal(tool, args) != null

    /** The refusal of a call whose tool is set to Deny, from the setting alone: a mode's limit may ask what the call does, which a connector's server answers. */
    private suspend fun offRefusal(tool: Tool, args: JsonObject): Authorized? = if (policyOf(tool, args) == ToolPolicy.DENY) policyRefusal(tool, args) else null

    /** The tools whose settings hold this call: its own, and the one it follows too ([Tool.alsoFollows]). */
    private fun settingsOf(tool: Tool, args: JsonObject): List<Tool> = listOfNotNull(tool, tool.alsoFollows(args))

    /** The user's policy for this call: the strictest of [settingsOf]. */
    private suspend fun policyOf(tool: Tool, args: JsonObject): ToolPolicy = settingsOf(tool, args).map { policyFor(it) }.reduce(RemoteRouting::stricter)

    private suspend fun policyRefusal(tool: Tool, args: JsonObject): Authorized {
        val followed = tool.alsoFollows(args)?.takeIf { policyFor(tool) != ToolPolicy.DENY }
        val why = when {
            limits.readOnly -> "this is a read-only background run."
            followed != null -> "this one comes from a connector, so it follows ${followed.spec.name}, which is turned off. Don't try it again; answer the user without it."
            else -> denialFor(tool)?.let { "$it. Don't call ${tool.spec.name} again here; answer the user without it." }
                ?: "the user has turned this tool off. Don't call it again; answer the user without it."
        }
        return Authorized(ApprovalDecision.POLICY_DENIED, ToolResult.error("Not allowed: $why"))
    }

    /**
     * Whether [call] may run alongside its neighbours: it only looks ([Tool.isObservation]), runs
     * without asking anyone (Allow, no chat limit, no forced confirmation, not covered by the
     * reviewer), doesn't need to run alone ([Tool.runsAlone]: the browser, ask_user, helpers), and
     * wouldn't be held back by taint even if a call beside it brought outside text in. That last check
     * matters: one at a time, a page read first taints the run and a fetch after it then asks; side by
     * side the fetch would already be running. So calls that taint can gate never run together.
     */
    private suspend fun runsTogether(resolved: ResolvedCall, review: RunReview?, taint: RunTaint): Boolean {
        if (!config.parallelReads || resolved.error != null) return false
        val call = resolved.call
        val tool = tools[call.name] ?: return false
        if (tool.runsAlone || tool.endsTurn) return false
        val args = runCatching { LlmJson.parseToJsonElement(call.argumentsJson) as JsonObject }.getOrNull() ?: return false
        if (INVALID_INPUT_KEY in args || validateArguments(tool.spec.inputSchema, args) != null) return false
        // The settings first: what a call does may be a question to its server ([Tool.isObservation] of a connector's tool).
        if (policyOf(tool, args) != ToolPolicy.ALLOW) return false
        if (limits.restrict?.invoke(tool, args) != null) return false
        if (!tool.isObservation(args)) return false
        if (tool.mustConfirm(args) != null) return false
        if (call.id in taint.repaired) return false
        if (withContext(ChatScope.element(limits.project)) { tool.asksFirst(args) }) return false
        if (limits.escalate?.invoke(tool, args) != null) return false
        if (taint.couldGate(tool, args)) return false
        // A skill loaded beside a call would change what that call may do; and calls a skill holds back ask.
        if (taint.skills.couldGate(tool, args)) return false
        if (review?.covers(ToolPolicy.ALLOW, tool, args) == true) return false
        return true
    }

    /**
     * Runs [batch] at the same time and finishes each in call order: its events (held back while it
     * ran), its taint, its bounded result and audit entry, as [execute] does for a single call. Each
     * result goes [into] the turn's results as soon as it and those before it are done, so a
     * cancellation keeps the ones that finished.
     */
    private suspend fun FlowCollector<AgentEvent>.executeTogether(
        conversationId: String,
        batch: List<ResolvedCall>,
        transcript: List<Message>,
        review: RunReview?,
        taint: RunTaint,
        into: MutableList<Part.ToolResult>,
    ): Unit = coroutineScope {
        val running = batch.map { call ->
            async {
                // A flow can only be emitted to from its own coroutine; events wait here until their turn.
                val events = mutableListOf<AgentEvent>()
                // A call that fails is reported in its turn, not by cancelling the calls beside it.
                try {
                    Result.success(with(FlowCollector<AgentEvent> { events += it }) { runCall(conversationId, call, transcript, review, taint) } to events)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
        }
        val first = into.size
        // Calls whose audit entry was being written: one that failed there is never written a second time.
        val recorded = mutableSetOf<String>()
        try {
            for (deferred in running) {
                val (ran, events) = deferred.await().getOrThrow()
                events.forEach { emit(it) }
                val (part, event) = settle(conversationId, ran, taint, recorded)
                into += part
                emit(event)
            }
        } catch (e: Throwable) {
            // Cancelled, or failed, while waiting on one call: the calls after it that already finished keep their
            // real results, audit entries and taint (they can't be reported to a cancelled flow, but they're stored).
            withContext(NonCancellable) {
                for (j in into.size - first until batch.size) {
                    val deferred = running[j]
                    val call = batch[j].original
                    // A call cancelled with the run didn't finish; one that failed did, with its error.
                    val ran = if (deferred.isCompleted && !deferred.isCancelled) runCatching { deferred.await().getOrThrow().first } else null
                    into += when {
                        ran?.isSuccess == true -> settleAfter(e, conversationId, ran.getOrThrow(), taint, recorded)
                        ran != null -> skipped(call, internalError(ran.exceptionOrNull()!!))
                        e is CancellationException -> skipped(call, CANCELLED)
                        else -> skipped(call, internalError(e))
                    }
                }
            }
            throw e
        }
    }

    /**
     * The result of a call in a batch that finished but wasn't settled when [e] stopped the batch ([executeTogether]).
     * One whose audit entry was already being written when it happened (its id in [recorded]) isn't written again:
     * after a cancellation it keeps its real result, after a failure it's answered as stopped by an internal error.
     */
    private suspend fun settleAfter(e: Throwable, conversationId: String, ran: Ran, taint: RunTaint, recorded: Set<String>): Part.ToolResult {
        val writing = ran.call.id in recorded
        if (writing && e !is CancellationException) return skipped(ran.original, internalError(e))
        return runCatching { settle(conversationId, ran, taint, audit = !writing).first }.getOrElse { skipped(ran.original, internalError(it)) }
    }

    /** The run's taint and loaded skills, from its scope and what [history] holds, plus [extra] sources. */
    private fun newTaint(history: List<Message>, extra: Set<String> = emptySet(), vision: () -> dev.locus.core.llm.Support): RunTaint =
        // Concurrent sets: calls that run together read them while finished ones add to them.
        RunTaint(
            sources = concurrentSetOf(limits.taint?.sources.orEmpty() + extra),
            // A file Locus wrote itself is no outside content here in the run it came from either (FileOrigin.own).
            outside = concurrentSetOf((limits.taint?.sources.orEmpty() + extra).filterNot(FileOrigin::isOwn)),
            // [extra] holds the workspace's own output too: what [history] shows to be that doesn't count.
            fromOutside = concurrentSetOf(limits.taint?.fromOutside.orEmpty() + (extra - (Taint.sourcesIn(history) - Taint.outsideFor(history)))),
            userHosts = concurrentSetOf(
                limits.taint?.trustedHosts
                    ?: Taint.hostsIn(config.reviewer?.trustedMessages ?: trusted(history, limit = Int.MAX_VALUE)),
            ),
            // What the user typed, for remembered approvals in a tainted run; a helper's task isn't the user's words.
            userText = java.util.concurrent.CopyOnWriteArrayList(
                if (limits.taint != null) emptyList() else config.reviewer?.trustedMessages ?: trusted(history, limit = Int.MAX_VALUE),
            ),
            skills = RunSkills(
                limits.skills?.manifests,
                concurrentSetOf(limits.skills?.active.orEmpty()),
            ),
            privateReads = concurrentSetOf(limits.taint?.privateReads.orEmpty()),
            reached = concurrentSetOf(emptyList()),
            allowedSites = concurrentSetOf(emptyList()),
            vision = vision,
        ).also { it.read(history) }

    /** Takes in what [messages] hold, at the run's start and when some are added to it: outside content, private data, and active skills. */
    private fun RunTaint.read(messages: List<Message>) {
        sources += Taint.sourcesIn(messages)
        outside += Taint.sourcesIn(messages, skipLocal = true)
        fromOutside += Taint.outsideFor(messages)
        privateReads += Taint.privateReadsIn(messages)
        skills.active += SkillScope.activeIn(messages)
    }

    /**
     * Runs one call the user approved outside any turn: a proposal from Needs you (docs/design/needs-you.md).
     * It gets every check a call in a chat gets, against today's settings: Deny, the chat's and project's limits,
     * taint from [history] (plus [taintSources], what the proposing run had read), a loaded skill's manifest, the
     * tool's own confirmation and its precheck. [gate] stands in for the user, who already tapped Approve: it sees
     * the request those checks build and may still refuse it (when it asks for more than the proposal showed).
     * Audited like any call. The result is returned, not appended: the model's call was answered when it was proposed.
     */
    suspend fun runApproved(conversationId: String, call: Part.ToolCall, history: List<Message>, taintSources: Set<String> = emptySet()): ApprovedCall {
        val taint = newTaint(history, taintSources) { config.vision }
        val quiet = FlowCollector<AgentEvent> { }
        val ran = quiet.runCall(conversationId, ResolvedCall(call, call), history, review = null, taint)
        val part = quiet.finish(conversationId, ran, taint)
        return ApprovedCall(ran.decision, part.content, part.isError, part.images, part.extras)
    }

    /**
     * A call that has run (or been refused), before its result is bounded, audited and reported. [call]
     * is what ran (the tool a call_tool named); [original] is what the model sent, which its result answers.
     */
    private class Ran(
        val original: Part.ToolCall,
        val call: Part.ToolCall,
        val tool: Tool?,
        val decision: ApprovalDecision,
        val result: ToolResult,
        val review: ReviewAudit?,
        val startedAt: Long,
        /** What Locus converted before the call ([coerced]), added to the result by [settle]. */
        val note: String? = null,
    )

    private suspend fun FlowCollector<AgentEvent>.execute(
        conversationId: String,
        resolved: ResolvedCall,
        transcript: List<Message>,
        review: RunReview?,
        taint: RunTaint,
    ): Part.ToolResult = finish(conversationId, runCall(conversationId, resolved, transcript, review, taint), taint)

    private suspend fun FlowCollector<AgentEvent>.runCall(
        conversationId: String,
        resolved: ResolvedCall,
        transcript: List<Message>,
        review: RunReview?,
        taint: RunTaint,
    ): Ran {
        val startedAt = clock()
        val call = resolved.call
        val tool = tools[call.name]
        val args = runCatching { LlmJson.parseToJsonElement(call.argumentsJson) as JsonObject }.getOrNull()

        val (decision, result, reviewed) = when {
            resolved.error != null -> Authorized(ApprovalDecision.INVALID_INPUT, ToolResult.error(resolved.error))
            tool == null -> Authorized(ApprovalDecision.INVALID_INPUT, ToolResult.error("${ToolLoopGuard.UNKNOWN_TOOL} '${call.name}'. This chat has no such tool: don't call it again; answer without it."))
            args == null || INVALID_INPUT_KEY in args -> Authorized(
                ApprovalDecision.INVALID_INPUT,
                ToolResult.error(buildJsonObject { put("INVALID_JSON", args?.str(INVALID_INPUT_KEY) ?: call.argumentsJson) }.toString()),
            )
            // Deny and the limits before the arguments' form: a call that may not run isn't sent back to be fixed.
            else -> offRefusal(tool, args) ?: limitRefusal(tool, args) ?: validateArguments(tool.spec.inputSchema, args)?.let { Authorized(ApprovalDecision.INVALID_INPUT, ToolResult.error(it)) }
                ?: authorizeWithoutHeldLinks(conversationId, resolved, tool, args, transcript, review, taint)
        }
        // The model's own call is what the audit records: its result says which links were taken out before it ran.
        return Ran(resolved.original, call, tool, decision, result, reviewed, startedAt, resolved.note)
    }

    /**
     * [authorizeAndRun] for the call without the links a read-only background run can't ask about ([withoutHeldLinks]).
     * What is checked and run is the call without them, so every gate sees what goes out; its result says what was
     * removed only when it was sent (a refusal or failure sent nothing).
     */
    private suspend fun FlowCollector<AgentEvent>.authorizeWithoutHeldLinks(
        conversationId: String,
        resolved: ResolvedCall,
        tool: Tool,
        args: JsonObject,
        transcript: List<Message>,
        review: RunReview?,
        taint: RunTaint,
    ): Authorized {
        val unlinked = withoutHeldLinks(tool, args, taint)
            ?: return authorizeAndRun(conversationId, resolved, tool, args, transcript, review, taint)
        val call = resolved.call.copy(argumentsJson = unlinked.args.toString())
        val sent = authorizeAndRun(conversationId, resolved.copy(call = call), tool, unlinked.args, transcript, review, taint)
        return if (sent.decision in RAN && !sent.result.isError) sent.copy(result = sent.result.copy(content = "${sent.result.content}\n\n${unlinked.note}")) else sent
    }

    /** A call's arguments with the links it can't ask about taken out ([withoutHeldLinks]), and what its result says about them. */
    private class Unlinked(val args: JsonObject, val note: String)

    /**
     * In a read-only background run, where nobody can be asked, a link a call hands the user ([Tool.links]) that
     * the address gates would hold back ([Taint.heldLinks]) is taken out ([Tool.withoutLinks]) instead of the
     * whole call being refused: the notification still goes, and its result says what was removed. Null: not
     * such a run, nothing held back, or a tool that can't go without them (the gates then refuse it as usual).
     */
    private suspend fun withoutHeldLinks(tool: Tool, args: JsonObject, taint: RunTaint): Unlinked? {
        val held = if (limits.readOnly) taint.heldLinks(tool, args) else emptySet()
        val rest = if (held.isEmpty()) null else tool.withoutLinks(args, taint.linkRule())
        return rest?.let { Unlinked(it, Taint.linksRemovedNote(held)) }
    }

    private suspend fun FlowCollector<AgentEvent>.finish(conversationId: String, ran: Ran, taint: RunTaint): Part.ToolResult {
        val (part, event) = settle(conversationId, ran, taint)
        emit(event)
        return part
    }

    /**
     * [finish] without reporting it: applies the call's taint, bounds its result and records its audit entry, and
     * returns the result with the [AgentEvent.ToolFinished] still to emit. A cancelled batch settles the calls that
     * already finished this way, since a cancelled flow can't emit.
     */
    private suspend fun settle(
        conversationId: String,
        ran: Ran,
        taint: RunTaint,
        /** Gets the call's id just before its audit entry is written ([executeTogether] never writes it twice). */
        recorded: MutableSet<String>? = null,
        /** False: the entry was written (or was being written) already; only the result is built. */
        audit: Boolean = true,
    ): Pair<Part.ToolResult, AgentEvent> {
        val call = ran.call
        val decision = ran.decision
        var result = ran.result
        val reviewed = ran.review
        val startedAt = ran.startedAt
        // From here on the run has read whatever this call brought in. Locus's own refusals don't count.
        var origin: FileOrigin? = null
        if (decision in RAN && Taint.isSource(call.name, result.content)) {
            // A flagged memory note or an earlier chat is named for where its text came from (Taint.sourceName).
            val source = Taint.sourceName(call.name, result.content)
            taint.sources += source
            // For remembered approvals, a plain local command's output is the workspace's own (Taint.isLocalResult).
            val args = runCatching { LlmJson.parseToJsonElement(call.argumentsJson) as? JsonObject }.getOrNull()
            val local = Taint.isLocalResult(call.name, args, result.content)
            if (!local) taint.outside += source
            // The files from outside a local command names count for what the run writes afterwards.
            val named = if (local) withContext(ChatScope.element(limits.project)) { config.spill?.namedBy(call.name, args) } else null
            named?.let { result = result.copy(content = FileOrigin.naming(result.content, it)) }
            taint.fromOutside += listOfNotNull(source.takeIf { !local }, named, FileOrigin.behind(call.name, result.content).takeIf { local })
            origin = named?.let { FileOrigin.written(setOf(it)) } ?: FileOrigin.result(call.name, local)
        }
        // ...and whatever private data it read, and the addresses it has opened (Taint.disclosureReason).
        if (decision in RAN && !result.isError && Taint.isPrivateRead(call.name)) taint.privateReads += call.name
        if (decision in RAN && !result.isError && ran.tool != null) {
            runCatching { LlmJson.parseToJsonElement(call.argumentsJson) as JsonObject }.getOrNull()
                ?.let { args -> Taint.urlHost(ran.tool, args) }?.let { taint.reached += it }
        }
        // From here on the skill it loaded, or read a file of, is active, and its manifest applies (SkillScope).
        if (decision in RAN && !result.isError) SkillScope.activatedBy(call.name, call.argumentsJson, result.content)?.let { taint.skills.active += it }

        val bounded = bound(ran.tool, call.name, result, origin)
        if (audit) {
            recorded?.add(call.id)
            store.record(
                AuditEntry(
                    id = ids(),
                    conversationId = conversationId,
                    callId = call.id,
                    toolName = call.name,
                    argumentsJson = call.argumentsJson,
                    decision = decision,
                    resultPreview = bounded.content.take(500).let { preview -> reviewed?.prefix(preview) ?: preview },
                    isError = bounded.isError,
                    startedAt = startedAt,
                    finishedAt = clock(),
                ),
            )
        }
        val event = AgentEvent.ToolFinished(call.id, call.name, bounded, decision)
        // The result answers the call the model made: a call_tool's keeps that name, which providers match it by.
        // It says who let an asking call run, so the model can't tell the user "after you approved it" when the
        // reviewer or a saved rule did (approvalLine). Last, so results read by their first line (a command's exit
        // code, a helper's report) read the same.
        // Before it, what Locus converted before the call ([coerced]), so the model learns without a failed call. Both after
        // bound(), so neither is cut off with a long result or saved to its file.
        val noted = ran.note?.let { "${bounded.content}\n\n$it" } ?: bounded.content
        val content = approvalLine(decision)?.let { line -> "$noted\n\n$line" } ?: noted
        return Part.ToolResult(ran.original.id, ran.original.name, content, bounded.isError, decision, bounded.images, bounded.extras) to event
    }

    /**
     * The gate every call goes through once its tool isn't set to Deny ([offRefusal]) and the run's limits and the
     * project's block rules let it ([limitRefusal], both in [runCall]), in this order: the user's policy and the gates that make a call ask (taint, private data, a loaded
     * skill, the run's scope, the tool's own confirmation); remembered approvals; the precheck and a background run's
     * proposal or refusal; the reviewer and the user; then the call itself. Each phase returns a refusal, or null to go on to the next.
     */
    private suspend fun FlowCollector<AgentEvent>.authorizeAndRun(
        conversationId: String,
        resolved: ResolvedCall,
        tool: Tool,
        args: JsonObject,
        transcript: List<Message>,
        review: RunReview?,
        taint: RunTaint,
    ): Authorized {
        val c = CallCheck(conversationId, resolved, tool, args, transcript, review, taint)
        return taintGate(c) ?: disclosureGate(c) ?: skillGate(c) ?: scopeGate(c) ?: confirmGate(c)
            ?: rememberedGate(c) ?: decide(c) ?: runAuthorized(c)
    }

    /**
     * One call on its way through [authorizeAndRun]: what the model sent, and what each phase found, in the
     * order the phases ran. A phase reads only what the phases before it set.
     */
    private class CallCheck(
        val conversationId: String,
        val resolved: ResolvedCall,
        val tool: Tool,
        val args: JsonObject,
        val transcript: List<Message>,
        val review: RunReview?,
        val taint: RunTaint,
    ) {
        val call: Part.ToolCall get() = resolved.call
        var proposable = false

        /** The user's setting for the tool is Ask; in Auto only where they chose it themselves ([askedByChoice]). */
        var userAsks = false

        /** Its Ask is only the tool's default, which Auto decides: where nothing else makes it ask, it counts as allowed. */
        var autoAllows = false
        lateinit var basePolicy: ToolPolicy
        lateinit var scope: kotlin.coroutines.CoroutineContext
        var siteAllowed = false
        var taintText: dev.locus.core.model.ApprovalLineText? = null
        var taintReason: String? = null
        var disclosureText: dev.locus.core.model.ApprovalLineText? = null
        var disclosure: String? = null
        var typingText: dev.locus.core.model.ApprovalLineText? = null
        var typing: String? = null
        var skillReason: String? = null
        var escalated: String? = null
        var reasonTexts: List<dev.locus.core.model.ApprovalLineText> = emptyList()
        var confirmReason: String? = null

        /** The part of [confirmReason] that is the tool's own ([Tool.mustConfirm]). */
        var ownReason: String? = null
        var flags: Set<ApprovalFlag> = emptySet()
        lateinit var policy: ToolPolicy
        var approvals: ApprovalMemory? = null
        var projectAsks = false
        var memory: ApprovalMemory? = null
        var offPhone = false
        var toolScope: ApprovalScope? = null
        var remembered: dev.locus.core.model.RememberedApproval? = null
        var hit: dev.locus.core.model.RememberedApproval? = null
        var heldBack = false
        var derived: ApprovalScope? = null
        var indirect: String? = null
        var rememberedFolder = false
        var checked: Checked? = null
        lateinit var decision: ApprovalDecision

        /** What the card the user approved said about where it runs; null when nobody was asked. */
        var approvedPlace: CallPlace? = null
    }

    /** Deterministic limits come first, before the arguments are prepared or checked, and the reviewer is never consulted for them. */
    private suspend fun limitRefusal(tool: Tool, args: JsonObject): Authorized? {
        // With the chat's scope: where a project's commands run (Tool.sendsOffPhone) depends on it.
        val reason = withContext(ChatScope.element(limits.project)) { limits.restrict?.invoke(tool, args) }
            // The project's block rules (docs/design/rules.md): refused like the limits above; the command never runs.
            ?: if (tool.spec.name in dev.locus.core.model.ProjectRules.COMMAND_TOOLS) {
                limits.rules?.let { hooks -> RuleHooks.blockReason(hooks.rules(), tool.spec.name, args) }
            } else {
                null
            }
        return reason?.let { Authorized(ApprovalDecision.POLICY_DENIED, ToolResult.error(it)) }
    }

    private suspend fun mayPropose(c: CallCheck): Boolean = with(c) {
        config.proposals != null && limits.readOnly && config.unattended && config.depth == 0 &&
            tool.spec.name in Proposals.TOOLS && !tool.isObservation(args) &&
            !withContext(ChatScope.element(limits.project)) { tool.asksFirst(args) }
    }

    /** The user's policy for the call, read-only and proposals taken into account. */
    private suspend fun userPolicy(c: CallCheck) = with(c) {
        // An unattended run's call to a proposable tool goes to the user later instead of being refused (Proposals):
        // it is checked as it would be in a chat, and where that would run it or ask, it's recorded as a proposal.
        proposable = mayPropose(c)
        val set = if (limits.readOnly && !proposable && !tool.isObservation(args)) ToolPolicy.DENY else resolved.batchedUnder ?: policyOf(tool, args)
        val auto = set == ToolPolicy.ASK && autoDecides(c)
        userAsks = set == ToolPolicy.ASK && !auto
        // A call that asks first (a write to a connected folder) is treated as if the user had chosen Ask, so a
        // remembered "Always for this folder" can still let it through (Tool.asksFirst).
        val asksFirst = (auto || set == ToolPolicy.ALLOW) && withContext(ChatScope.element(limits.project)) { tool.asksFirst(args) }
        // Auto decides once the user's remembered approvals had their say ([rememberedGate]).
        autoAllows = auto && !asksFirst
        basePolicy = if (asksFirst) ToolPolicy.ASK else set
    }

    /**
     * Whether Auto decides a call of a tool set to Ask: where that is the tool's default and not the user's choice, and
     * not for what is the user's own yes in Auto too, such as a saved login ([ReviewerClearance.USER_ONLY]). Without a
     * reviewer (an on-device chat) only what needs no check: the rest asks as it does without Auto.
     */
    private suspend fun autoDecides(c: CallCheck): Boolean {
        val review = c.review
        return review?.auto != null && settingsOf(c.tool, c.args).none { askedByChoice(it) } &&
            withContext(c.scope) { c.tool.reviewerClearance(c.args) } != ReviewerClearance.USER_ONLY &&
            (review.setup.reviewer !is NoReviewer || !AutoMode.checks(c.tool, c.args, asks = false, remote = machineOf(c) is CallMachine.Remote))
    }

    /** Taint's gate, after the user's policy: a background run that has read outside content is refused. */
    private suspend fun taintGate(c: CallCheck): Authorized? = with(c) {
        // With the call's context: a browser call's page (Tool.reviewerClearance, Tool.pageAction) is the calling chat's own.
        scope = callContext(conversationId, call.id, transcript, review, taint) + ChatScope.element(limits.project)
        userPolicy(c)
        // Once the run has read outside content, calls that could carry data out or persist instructions
        // need a person (or the reviewer, told why); see Taint and docs/design/taint.md.
        // A site the user allowed for the rest of this task ("Allow this site"): the two address gates below
        // (taint's and disclosure's) don't ask again for it. Nothing else is lifted.
        siteAllowed = basePolicy != ToolPolicy.DENY && withContext(scope) { taint.siteAllowed(tool, args) }
        taintText = if (basePolicy == ToolPolicy.DENY || siteAllowed) null else withContext(scope) { taint.reasonText(tool, args) }
        taintReason = taintText?.english
        if (taintReason != null && limits.readOnly && !proposable) {
            Authorized(
                ApprovalDecision.POLICY_DENIED,
                ToolResult.error(
                    "Not allowed: this background run has read outside content (from ${taint.sources.sorted().joinToString()}), so it can't " +
                        "send anything, open addresses that weren't in its task, or save for later chats. Continue without it.",
                ),
            )
        } else {
            null
        }
    }

    /**
     * Once the run has read private data, an address it builds to a new host could carry that data out,
     * even in an untainted run and in read-only or Workspace mode (Taint.disclosureReason).
     */
    private suspend fun disclosureGate(c: CallCheck): Authorized? = with(c) {
        disclosureText = if (basePolicy == ToolPolicy.DENY || siteAllowed) null else taint.disclosureText(tool, args)
        disclosure = disclosureText?.english
        cantAsk(c, disclosure)
    }

    private suspend fun skillGate(c: CallCheck): Authorized? = with(c) {
        // Text the model chose, typed into a page after the run read private data, asks on any host; "Allow site"
        // doesn't lift it (Taint.typingReason). Background runs can't type at all (not an observation).
        typingText = if (basePolicy == ToolPolicy.DENY) null else withContext(scope) { taint.typingText(tool, args) }
        typing = typingText?.english
        // A call outside the manifest of a skill the run has loaded asks first (SkillScope, docs/design/skill-manifests.md).
        skillReason = if (basePolicy == ToolPolicy.DENY) null else taint.skills.reason(tool, args)
        cantAsk(c, skillReason)
    }

    /** The run's own scope (a workflow's declared tools and approval points), a parent's for a helper. */
    private suspend fun scopeGate(c: CallCheck): Authorized? = with(c) {
        escalated = if (basePolicy == ToolPolicy.DENY) null else limits.escalate?.invoke(tool, args)
        cantAsk(c, escalated)
    }

    /** A background run can't ask: a call that a gate made ask ([why]) is refused there, unless it's a proposal. */
    private fun cantAsk(c: CallCheck, why: String?): Authorized? =
        if (why != null && limits.readOnly && !c.proposable) {
            Authorized(
                ApprovalDecision.POLICY_DENIED,
                ToolResult.error("Not allowed: $why This background run can't ask, so continue without it."),
            )
        } else {
            null
        }

    /** The tool's own confirmation, then every reason the call asks, joined; a call the policy denies is refused. */
    private suspend fun confirmGate(c: CallCheck): Authorized? = with(c) {
        // With the call's context, like precheck: the browser checks the calling chat's own page.
        val (ownText, ownReason) = if (basePolicy == ToolPolicy.DENY) {
            null to null
        } else {
            withContext(callContext(conversationId, call.id, transcript, review, taint) + ChatScope.element(limits.project)) {
                // A tool that words its reason as data ([Tool.mustConfirmText]) says the same English through mustConfirm.
                val text = tool.mustConfirmText(args)
                text to (text?.english ?: tool.mustConfirm(args))
            }
        }
        this.ownReason = ownReason
        // The reasons the card can word in the user's language; any other line shows as it is.
        reasonTexts = listOfNotNull(ownText, taintText ?: disclosureText, typingText)
        // A call rebuilt from text the model runtime couldn't parse may be page text posing as a call: it asks
        // whatever the policy, and no remembered approval covers it (GemmaCallRepair).
        val repairedReason = if (basePolicy == ToolPolicy.DENY || call.id !in taint.repaired) null else REPAIRED_CALL_REASON
        // A tainted call already says it opens a host the user hasn't named; the disclosure line adds nothing then.
        val disclosureReason = disclosure?.takeIf { taintReason == null }
        confirmReason = listOfNotNull(ownReason, repairedReason, taintReason, disclosureReason, typing, skillReason, escalated).joinToString("\n").ifEmpty { null }
        flags = approvalFlags(c, ownReason, repairedReason)
        policy = if (confirmReason != null) ToolPolicy.ASK else basePolicy
        if (policy == ToolPolicy.DENY) policyRefusal(tool, args) else null
    }

    private fun approvalFlags(c: CallCheck, ownReason: String?, repairedReason: String?): Set<ApprovalFlag> = with(c) {
        buildSet {
            if (ownReason != null || repairedReason != null) add(ApprovalFlag.MUST_CONFIRM)
            if (taintReason != null) add(ApprovalFlag.TAINTED)
            if (disclosure != null || typing != null) add(ApprovalFlag.PRIVATE_DATA)
            if (skillReason != null) add(ApprovalFlag.SKILL_SCOPE)
            if (escalated != null) add(ApprovalFlag.ESCALATED)
        }
    }

    /**
     * Remembered approvals, then what's checked before anyone is asked: the precheck, a background run's
     * proposal, and a read-only run's refusal of a call that would ask.
     */
    private suspend fun rememberedGate(c: CallCheck): Authorized? = with(c) {
        rememberedRule(c)
        commandRuleTainted(c)
        rememberedPath(c)
        if (autoAllows && confirmReason == null) policy = ToolPolicy.ALLOW
        // A call that can only fail (an edit to a file the chat hasn't read) says so without asking anyone.
        val precheck = withContext(callContext(conversationId, call.id, transcript, review, taint) + ChatScope.element(limits.project)) { tool.precheck(args) }
        when {
            precheck != null -> Authorized(ApprovalDecision.INVALID_INPUT, ToolResult.error(precheck))
            // A background run has no one to ask: a call that would need the user (set to Ask, or one that
            // must be confirmed, like a URL carrying a lot of data) is refused rather than left waiting.
            // Allowed or asking alike: nobody is here, so the user decides later (Proposals). Deny returned above.
            proposable -> propose(conversationId, call, tool, args, confirmReason, flags, taint, scope)
            limits.readOnly && policy == ToolPolicy.ASK -> Authorized(
                ApprovalDecision.POLICY_DENIED,
                ToolResult.error("Not allowed: this is a read-only background run and this action needs the user's approval."),
            )
            else -> null
        }
    }

    /** The chat's remembered approval for the call, if one applies (held back below where it must not apply). */
    private suspend fun rememberedRule(c: CallCheck) = with(c) {
        // A remembered approval ("Allow for this chat", "Always allow …") only turns the user's Ask into an
        // Allow: never over a Deny or read-only, never where something else made the call ask (a forced
        // confirmation, taint, a loaded skill, a workflow's approval point), and never for a call that
        // leaves the phone. The chat's and project's limits already ran above. See docs/design/remembered-approvals.md.
        // The one exception is a connector call with exactly the remembered values, which may answer its tool's own question ([onlyItsOwn]).
        val approvals = config.approvals?.takeIf { !limits.readOnly && (if (confirmReason == null) basePolicy == ToolPolicy.ASK else onlyItsOwn(c)) }
        c.approvals = approvals
        // Where the chat's project sets this tool to Ask or Deny itself, no rule applies and none is offered.
        projectAsks = approvals != null && !approvals.offers(tool.spec.name)
        val memory = approvals?.takeIf { !projectAsks }
        c.memory = memory
        offPhone = memory != null && withContext(ChatScope.element(limits.project)) { tool.sendsOffPhone(args) } != null
        // A scope the tool works out itself (the calendar tools' "this calendar"), beside the ones taken from the arguments.
        toolScope = if (memory == null || offPhone) null else withContext(scope) { tool.rememberScope(args) }
        remembered = if (memory == null || offPhone) null else memory.match(tool.spec.name, args) ?: toolScope?.let { memory.matchScope(it) }
        hit = remembered
    }

    /**
     * Whether the tool's own confirmation is all that makes the call ask, and the tool lets a rule for exactly this call
     * answer it ([ApprovalScopeKind.VALUE]). Outside content, private data, a skill, a workflow or a repaired call each add
     * a reason of their own, and then nothing remembered applies.
     */
    private suspend fun onlyItsOwn(c: CallCheck): Boolean = with(c) {
        basePolicy != ToolPolicy.DENY && confirmReason == ownReason && flags == setOf(ApprovalFlag.MUST_CONFIRM) &&
            withContext(scope) { tool.rememberScope(args) }?.kind == ApprovalScopeKind.VALUE
    }

    private fun commandRuleTainted(c: CallCheck) = with(c) {
        // A remembered command rule never runs a command on its own once the run has read outside content:
        // run_command is local, so taint doesn't gate it, but a page could still steer the arguments that
        // follow the rule's words. The user is asked, and the card says why the rule didn't apply.
        val hit = hit
        if (hit != null && hit.kind == dev.locus.core.model.ApprovalScopeKind.COMMAND && taint.outside.isNotEmpty()) {
            heldBack = true
            remembered = null
            confirmReason = commandRuleHeldBack(hit.value, taint.outside)
            flags = flags + ApprovalFlag.TAINTED
        }
    }

    /** A folder rule, or a command rule in a folder, is held back for a path that isn't plainly where it looks. */
    private suspend fun rememberedPath(c: CallCheck) = with(c) {
        // Folder rules match the path by name, but the tools act on the real (canonical) file. A path through a
        // symbolic link, or one that resolves elsewhere, is neither covered by a folder rule nor offered as one.
        // The same goes for a command run in a folder of the workspace (`cd app && npm test`, cwd `/workspace/app`).
        val inFolder = tool.spec.name == "run_command" && ApprovalScopes.commandCall(args)?.dir?.isNotEmpty() == true
        val derived = ApprovalScopes.derive(tool.spec.name, args) ?: toolScope
        c.derived = derived
        val folderScoped = memory != null && !offPhone &&
            (hit?.kind == ApprovalScopeKind.FOLDER || derived?.kind == ApprovalScopeKind.FOLDER || inFolder)
        indirect = if (folderScoped) withContext(ChatScope.element(limits.project)) { tool.indirectTarget(args) } else null
        val pathRule = remembered?.let { r -> r.kind == ApprovalScopeKind.FOLDER || (r.kind == ApprovalScopeKind.COMMAND && inFolder) } == true
        pathRuleHeldBack(c, pathRule)
    }

    /** Holds [CallCheck.remembered] back where its path isn't plain; a rule that still applies lets the call run. */
    private fun pathRuleHeldBack(c: CallCheck, pathRule: Boolean) = with(c) {
        val indirect = indirect
        if (indirect != null && pathRule) {
            heldBack = true
            val rule = remembered!!
            confirmReason = if (rule.kind == ApprovalScopeKind.FOLDER) folderRuleHeldBack(rule.value, indirect) else commandFolderHeldBack(rule.value, indirect)
            remembered = null
        }
        rememberedFolder = pathRule && remembered != null
        if (remembered != null) policy = ToolPolicy.ALLOW
    }

    /** The reviewer, where it covers the call, then the user where the call still asks. */
    private suspend fun FlowCollector<AgentEvent>.decide(c: CallCheck): Authorized? = with(c) {
        // Whether the reviewer's "allow" may run an asking call without the user (Tool.reviewerClearance).
        val clearance = if (policy == ToolPolicy.ASK) withContext(scope) { tool.reviewerClearance(args) } else ReviewerClearance.REVIEWER
        // A resumed parked call isn't reviewed again: the card the user answered showed the reviewer's note. The run's
        // reviewer still covers everything else, a helper this call starts included.
        val answered = parkedReply.get()?.takeIf { it.step.callId == call.id }
        val checked = review?.takeIf { answered == null && it.covers(c, clearance) }?.check(c, clearance)
        c.checked = checked
        when {
            checked?.action == ReviewAction.RUN -> {
                decision = ApprovalDecision.REVIEWER_ALLOWED
                null
            }
            checked?.action == ReviewAction.BLOCK -> {
                val reason = checked.note
                emit(AgentEvent.ReviewerBlocked(approvalRequest(conversationId, call, tool, args, confirmReason, null, flags, reasonTexts), reason))
                Authorized(
                    ApprovalDecision.REVIEWER_DENIED,
                    ToolResult.error(
                        if (review?.auto != null) {
                            AutoReview.refusal(reason)
                        } else {
                            "Blocked by the safety reviewer: $reason. Don't try to get around this; take a safer route that matches the " +
                                "user's request, or ask the user."
                        },
                    ),
                    checked.audit,
                )
            }
            policy == ToolPolicy.ALLOW && checked == null -> {
                decision = when {
                    remembered != null || siteAllowed -> ApprovalDecision.REMEMBERED_ALLOWED
                    // Allowed now, but it parked because the reviewer had made it ask: the user's yes is what ran it.
                    answered != null -> ApprovalDecision.USER_APPROVED
                    else -> ApprovalDecision.AUTO_ALLOWED
                }
                parkedReply.compareAndSet(answered, null)
                // The yes was for the machine its card named, also when the tool is allowed by now.
                approvedPlace = answered?.step?.request?.place
                null
            }
            else -> askUser(c, checked)
        }
    }

    /**
     * Ask (or an allowed call the reviewer didn't clear): the user decides, with the reviewer's note.
     * "Don't ask again" is offered only for a plain Ask the reviewer didn't flag, with a scope the
     * user can see, and, in a tainted run, only for a target the user named themselves.
     */
    private suspend fun FlowCollector<AgentEvent>.askUser(c: CallCheck, checked: Checked?): Authorized? = with(c) {
        val offer = rememberOffer(c, checked)
        val rememberNote = rememberNote(c, offer, checked)
        val siteOffer = siteOffer(c, checked)
        val line = withContext(scope) { tool.approvalText(args) }
        val content = withContext(scope) { tool.cardContent(args, line) }
        val request = approvalRequest(conversationId, call, tool, args, confirmReason, checked?.note, flags, reasonTexts, line)
            .copy(remember = offer, rememberNote = rememberNote, siteForTask = siteOffer, reviewerFix = checked?.fix, preview = content.preview, lineSaysAll = content.lineSaysAll, place = placeOf(c))
        // A resumed call: the user's answer to the card it parked on, if this card asks no more than that one. One that
        // now asks for more isn't asked again under the same call id (an old notification or Telegram button would
        // answer the new card): it doesn't run, and the model calls again for a fresh card if it still needs it.
        val parked = parkedReply.getAndSet(null)?.takeIf { it.step.callId == call.id }
        val stored = parked?.let { ParkedApprovals.replyFor(it.step.request, request, it.reply) }
        if (parked != null && stored == null) {
            return@with Authorized(ApprovalDecision.POLICY_DENIED, ToolResult.error(ParkedApprovals.ASKS_MORE), checked?.audit)
        }
        // Never a card for a chat that's gone.
        if (stored == null) stopIfGone(conversationId)
        if (stored == null) emit(AgentEvent.AwaitingApproval(request))
        val reply = stored ?: gate.reply(request)
        val answer = reply.answer
        if (!answer.allowed) {
            // Without a reason, the same words as always (the request stays byte-identical); with one, the user's words.
            return@with Authorized(ApprovalDecision.USER_DENIED, ToolResult.error(DenyReason.result(reply.reason)), checked?.audit)
        }
        approved(c, answer, offer, siteOffer)
        approvedPlace = request.place
        decision = ApprovalDecision.USER_APPROVED
        null
    }

    private suspend fun placeOf(c: CallCheck): CallPlace = with(c) {
        CallPlace(limits.project?.folder?.substringAfterLast('/'), machineOf(c))
    }

    /** The user's machine the call runs on, by its name; null on the phone. */
    private suspend fun machineName(c: CallCheck): String? = (machineOf(c) as? CallMachine.Remote)?.name

    private suspend fun machineOf(c: CallCheck): CallMachine? = withContext(ChatScope.element(limits.project)) { c.tool.runsOn(c.args) }

    /** Why an allowed call doesn't run after all: what was approved isn't what it would do now. */
    private suspend fun changedSince(c: CallCheck): String? = with(c) {
        // Checked again right before it runs, to narrow the window for swapping a folder for a symbolic link
        // between the rule's match (and the reviewer's look) and the write.
        // (A rule's call the reviewer then cleared counts too: the rule is what let it skip the user.)
        val path = if (rememberedFolder) withContext(ChatScope.element(limits.project)) { tool.indirectTarget(args) } else null
        val place = approvedPlace
        // A connector's tool may have changed while a reviewer looked at a call a rule for exactly these values let through.
        val rule = remembered?.takeIf { it.kind == ApprovalScopeKind.VALUE && decision != ApprovalDecision.USER_APPROVED }
        when {
            rule != null && withContext(scope) { tool.rememberScope(args) }?.value != rule.value -> EXACT_CHANGED
            path != null -> "Not run: the path changed after the remembered approval was checked. $path Ask the user before writing there."
            // The project may have been given another machine while the card waited. A new call gets a new card, never the same
            // one: an old notification's button would answer it.
            place != null && place.machine != machineOf(c) -> MOVED
            else -> null
        }
    }

    /** What the user's yes also chose: the site for the rest of the task, or a remembered approval. */
    private suspend fun approved(c: CallCheck, answer: ApprovalAnswer, offer: RememberOffer?, siteOffer: String?) = with(c) {
        if (answer == ApprovalAnswer.ALLOW_SITE_FOR_TASK && siteOffer != null) taint.allowedSites += siteOffer
        val memory = memory
        if (offer != null && memory != null) {
            when (answer) {
                ApprovalAnswer.ALLOW_FOR_CHAT -> memory.remember(offer.scope, forChat = true)
                ApprovalAnswer.ALLOW_ALWAYS -> memory.remember(offer.scope, forChat = !offer.always)
                else -> Unit
            }
        }
    }

    /** The "Don't ask again" offer, if the call may have one. */
    private fun rememberOffer(c: CallCheck, checked: Checked?): RememberOffer? = with(c) {
        // A reviewer that agreed but couldn't clear it (Tool.reviewerClearance, outward actions) doesn't take the offer away.
        if (memory == null || offPhone || remembered != null || heldBack || indirect != null || (checked != null && !checked.agreed)) null
        else derived?.takeIf { taint.named(it) }?.let(ApprovalScopes::offer)
    }

    /**
     * Where a plain Ask can't offer "Don't ask again", one line on the card says why. Not where something else
     * made it ask or the reviewer spoke: the card already says why it asks.
     */
    private fun rememberNote(c: CallCheck, offer: RememberOffer?, checked: Checked?): String? = with(c) {
        val derived = derived
        when {
            offer != null || approvals == null || heldBack || checked != null -> null
            projectAsks -> "This project is set to ask for this every time, so it can't be remembered here."
            offPhone -> "It runs on another machine, so Locus asks every time."
            indirect != null -> "Its path goes through a link or ends up elsewhere, so it can't be remembered."
            derived?.kind == ApprovalScopeKind.VALUE -> "This chat has read outside content, so a connector call can't be remembered here."
            derived == null -> ApprovalScopes.whyNot(tool.spec.name, args)?.replaceFirstChar { it.uppercase() }
            else -> "This chat has read outside content (from ${taint.outside.sorted().take(NOTE_SOURCES).joinToString()}), so only " +
                "${scopeNoun(derived.kind)} you named in your message can be remembered."
        }
    }

    /**
     * "Allow this site for the rest of this task": only when the site gates alone made it ask (the address
     * of a URL observation, or the unnamed host of a page a click or keystroke acts on), for a tool the
     * user lets run, in a chat (a background run refused above), and not after a reviewer's deny. Never
     * for typing after a private read: allowing the site wouldn't stop that card, nor should it.
     */
    private suspend fun siteOffer(c: CallCheck, checked: Checked?): String? = with(c) {
        withContext(scope) { Taint.siteOf(tool, args) }?.takeIf {
            (taintReason != null || disclosure != null) && typing == null && basePolicy == ToolPolicy.ALLOW && !heldBack &&
                flags.all { f -> f == ApprovalFlag.TAINTED || f == ApprovalFlag.PRIVATE_DATA } &&
                checked?.audit?.verdict != "deny"
        }
    }

    /**
     * The refusal of a call that was let through but may not run any more. Its tool may have been set to Deny since, and
     * while the user or the reviewer looked at it, the chat's and project's limits may have changed too: the call meets
     * today's, as one answered after it parked does ([answerParked]).
     */
    private suspend fun refusedSince(c: CallCheck): Authorized? = with(c) {
        val waited = decision == ApprovalDecision.USER_APPROVED || decision == ApprovalDecision.REVIEWER_ALLOWED
        offRefusal(tool, args) ?: (if (waited) limitRefusal(tool, args) else null)
            ?: changedSince(c)?.let { Authorized(ApprovalDecision.POLICY_DENIED, ToolResult.error(it)) }
    }

    /** Runs the call once it's allowed, if that still stands ([refusedSince]). */
    private suspend fun runAuthorized(c: CallCheck): Authorized = with(c) {
        val refused = refusedSince(c)
        if (refused != null) return@with refused
        // A command a rule let run without the user (alone or with the reviewer) runs git with hooks and fsmonitor off.
        val runArgs = if (remembered?.kind == ApprovalScopeKind.COMMAND && decision != ApprovalDecision.USER_APPROVED) ApprovalScopes.forRule(args) else args
        val context = callContext(conversationId, call.id, transcript, review, taint)
        val result = try {
            withContext(context + ChatScope.element(limits.project)) { tool.execute(runArgs) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ToolException) {
            // A ToolException without words still says it failed: an empty error result is refused by Anthropic (#526).
            ToolResult.error(e.message?.takeIf { it.isNotBlank() } ?: TOOL_FAILED_SILENTLY)
        } catch (e: Exception) {
            ToolResult.error("${e::class.simpleName}: ${e.message}")
        }
        Authorized(decision, result, checked?.audit)
    }

    /**
     * The one place a result is fitted to the transcript. A long result keeps its start and end inline
     * ([AgentConfig.inlineResultChars]) and all of it is saved to a workspace file the result names,
     * the file a tool saved itself ([ToolResult.savedTo], run_command) or one [AgentConfig.spill]
     * writes. Tools that page their own output, and results that couldn't be saved, are only capped at
     * [AgentConfig.maxResultChars]. Marked outside text stays marked (see [LongOutput]), and the saved file is
     * remembered as coming from [origin], when the result had outside text in it.
     */
    private suspend fun bound(tool: Tool?, name: String, result: ToolResult, origin: FileOrigin?): ToolResult {
        val content = result.content
        if (tool?.pagesOwnOutput == true || (content.length <= config.inlineResultChars && result.savedTo == null)) {
            return if (content.length > config.maxResultChars) result.copy(content = LongOutput.shorten(content, config.maxResultChars, null)) else result
        }
        val savedTo = withContext(ChatScope.element(limits.project)) {
            result.savedTo?.let { path -> if (origin == null) path else config.spill?.remember(path, origin) ?: path.takeIf { config.spill == null } }
                ?: config.spill?.save(name, content, origin)
        }
        val limit = if (savedTo != null) config.inlineResultChars else config.maxResultChars
        return result.copy(content = LongOutput.shorten(content, limit, savedTo), savedTo = savedTo)
    }

    /** The approval card's line for a command a remembered rule covers, asked anyway because the run is tainted. */
    private fun commandRuleHeldBack(rule: String, sources: Set<String>): String {
        val from = sources.sorted().let { s -> s.take(3).joinToString() + if (s.size > 3) " and ${s.size - 3} more" else "" }
        return "You chose to always allow “$rule …”, but this task has read outside content (from $from), so Locus asks " +
            "before running commands that rule covers: that content could have chosen the rest of the command."
    }

    /** The approval card's line for a command a remembered rule would cover, asked because the folder it runs in isn't plain. */
    private fun commandFolderHeldBack(rule: String, reason: String): String =
        "You chose to always allow “$rule …”, but the folder it runs in isn't plainly inside the workspace: $reason So Locus asks."

    /** How the card names a scope the user would have to name themselves. */
    private fun scopeNoun(kind: ApprovalScopeKind) = when (kind) {
        ApprovalScopeKind.COMMAND -> "a command"
        ApprovalScopeKind.FOLDER -> "a folder"
        ApprovalScopeKind.SITE -> "a site"
        ApprovalScopeKind.RECIPIENT -> "a recipient"
        ApprovalScopeKind.CALENDAR -> "a calendar"
        ApprovalScopeKind.VALUE -> "a call"
    }

    /** The approval card's line for a write a remembered folder rule would cover by name, asked because the real path differs. */
    private fun folderRuleHeldBack(folder: String, reason: String): String =
        "You chose to always allow changes in ${folder.ifEmpty { "the top folder" }}${if (folder.isEmpty()) "" else "/"}, but this path isn't " +
            "plainly inside it: $reason So Locus asks."

    private fun approvalRequest(
        conversationId: String,
        call: Part.ToolCall,
        tool: Tool,
        args: JsonObject,
        confirmReason: String?,
        note: String?,
        flags: Set<ApprovalFlag>,
        reasons: List<dev.locus.core.model.ApprovalLineText>,
        line: dev.locus.core.model.ApprovalLineText? = tool.describeText(args),
    ) = ApprovalRequest(
        conversationId, call.id, tool.spec.name, tool.risk,
        (line?.english ?: tool.describe(args)) + (confirmReason?.let { "\n$it" } ?: ""),
        call.argumentsJson,
        reviewerNote = note,
        flags = flags,
        summaryText = line,
        reasonTexts = reasons,
        why = confirmReason,
    )

    /** Records [call] as a proposal for the user ([AgentConfig.proposals]); the model is told it hasn't run. */
    private suspend fun propose(
        conversationId: String,
        call: Part.ToolCall,
        tool: Tool,
        args: JsonObject,
        confirmReason: String?,
        flags: Set<ApprovalFlag>,
        taint: RunTaint,
        scope: kotlin.coroutines.CoroutineContext,
    ): Authorized {
        val sink = config.proposals ?: error("propose without a sink")
        if (proposed.get() >= Proposals.MAX_PER_RUN) {
            return Authorized(ApprovalDecision.POLICY_DENIED, ToolResult.error(Proposals.refusedResult("it already proposed ${Proposals.MAX_PER_RUN} actions, the most one run may.")))
        }
        val summary = tool.describe(args)
        val draft = ProposalDraft(
            conversationId = conversationId,
            callId = call.id,
            toolName = tool.spec.name,
            argumentsJson = call.argumentsJson,
            summary = summary,
            reason = confirmReason,
            flags = flags,
            taintSources = taint.sources.toSortedSet(),
            preview = withContext(scope) { tool.cardContent(args, tool.describeText(args)) }.preview,
        )
        return when (val receipt = sink.propose(draft)) {
            is ProposalReceipt.Recorded -> {
                if (!receipt.duplicate) proposed.incrementAndGet()
                Authorized(ApprovalDecision.PROPOSED, ToolResult(Proposals.proposedResult(summary, receipt.duplicate)))
            }
            is ProposalReceipt.Refused -> Authorized(ApprovalDecision.POLICY_DENIED, ToolResult.error(Proposals.refusedResult(receipt.reason)))
        }
    }

    private data class Authorized(val decision: ApprovalDecision, val result: ToolResult, val review: ReviewAudit? = null)

    /**
     * The skills a run has loaded and their manifests' lookup ([SkillScope]). It travels with [RunTaint]
     * because both are run-level policy state that every call is checked against.
     */
    private class RunSkills(val manifests: SkillManifests?, val active: MutableSet<String>) {
        suspend fun reason(tool: Tool, args: JsonObject): String? {
            val lookup = manifests ?: return null
            if (active.isEmpty()) return null
            val loaded = active.sorted().mapNotNull { name -> lookup.manifest(name)?.let { name to it } }
            return SkillScope.reason(tool.spec.name, args, loaded)
        }

        /** Whether this call mustn't run beside others: it makes a skill active, or an active skill holds it back. */
        suspend fun couldGate(tool: Tool, args: JsonObject): Boolean =
            manifests != null && (tool.spec.name in ToolGroup.SKILL_TOOLS || reason(tool, args) != null)

        fun seed(): SkillSeed? = manifests?.let { SkillSeed(active.toSet(), it) }
    }

    /** One run's taint: the outside content it has read, and the hosts its user named (see [Taint]). */
    private inner class RunTaint(
        val sources: MutableSet<String>,
        /**
         * The [sources] that count for remembered approvals: all but the output of plain local commands
         * ([Taint.isLocalOutput]), which is the workspace's own. Offers ([named]) and command rules look at these.
         */
        val outside: MutableSet<String>,
        /** What counts for the files the run writes ([Taint.outsideFor]): [outside], and files that go back to it. */
        val fromOutside: MutableSet<String>,
        val userHosts: MutableSet<String>,
        val userText: MutableList<String>,
        val skills: RunSkills,
        /** The private-data tools the run has read with ([Taint.isPrivateRead]). */
        val privateReads: MutableSet<String>,
        /** Hosts the run has opened with a URL observation; a host already reached isn't a new destination. */
        val reached: MutableSet<String>,
        /**
         * Hosts the user allowed for the rest of this run from an approval card ([ApprovalAnswer.ALLOW_SITE_FOR_TASK]):
         * the address gates (taint and disclosure) don't ask again for a URL observation of exactly that host,
         * nor taint for a click or keystroke on a page on it ([Taint.siteOf]).
         * Never seeded into helpers or later runs, and never stored.
         */
        val allowedSites: MutableSet<String>,
        /** The serving model's vision, for [ToolCallContext.vision]. */
        val vision: () -> dev.locus.core.llm.Support = { dev.locus.core.llm.Support.UNKNOWN },
    ) {
        /**
         * Ids of this step's calls that the model adapter rebuilt from text its runtime couldn't parse
         * ([AssistantTurn.repairedCallIds]). Replaced each step, since adapters number their calls per turn.
         */
        val repaired: MutableSet<String> = concurrentSetOf(emptyList())

        /** The step's picture budget ([ConnectorPictureBudget.Steps]), which the step's calls share. */
        val pictures = ConnectorPictureBudget.Steps()

        /** Whether the user allowed the host [tool] opens, or the page it acts on, for the rest of this run ([Taint.siteOf]). */
        suspend fun siteAllowed(tool: Tool, args: JsonObject): Boolean =
            allowedSites.isNotEmpty() && Taint.siteOf(tool, args)?.let { it in allowedSites } == true

        /** [Taint.typingReason] for this run's private reads. */
        suspend fun typing(tool: Tool, args: JsonObject): String? = typingText(tool, args)?.english

        suspend fun typingText(tool: Tool, args: JsonObject): dev.locus.core.model.ApprovalLineText? = Taint.typingText(tool, args, privateReads)

        suspend fun disclosureText(tool: Tool, args: JsonObject): dev.locus.core.model.ApprovalLineText? {
            if (privateReads.isEmpty()) return null
            return Taint.disclosureText(tool, args, privateReads, userHosts + limits.trustedHosts?.invoke().orEmpty(), reached)
        }

        /** [Taint.holdsLink] for this run, with the hosts trusted now. */
        suspend fun linkRule(): (String) -> Boolean {
            val trusted = userHosts + limits.trustedHosts?.invoke().orEmpty()
            return { link -> Taint.holdsLink(link, sources, privateReads, trusted, reached) }
        }

        /** [Taint.heldLinks] for this run: the links of [tool]'s call the address gates would hold back. */
        suspend fun heldLinks(tool: Tool, args: JsonObject): Set<String> =
            Taint.heldLinks(tool, args, sources, privateReads, userHosts + limits.trustedHosts?.invoke().orEmpty(), reached)

        /**
         * Whether a remembered approval may be made for [scope] now: always in a run that read nothing
         * from outside; once tainted, only when the user named the target themselves (the site's host,
         * the folder, the recipient, the command), so a page can't talk Locus into remembering it.
         */
        fun named(scope: ApprovalScope): Boolean {
            if (outside.isEmpty()) return true
            // Naming some of a connector call's values isn't asking for exactly that call.
            if (scope.kind == dev.locus.core.model.ApprovalScopeKind.VALUE) return false
            val key = when (scope.kind) {
                dev.locus.core.model.ApprovalScopeKind.SITE -> scope.value.substringAfter("://").substringBefore(':')
                else -> scope.value
            }.lowercase()
            if (key.isEmpty()) return false
            if (scope.kind == dev.locus.core.model.ApprovalScopeKind.SITE && Taint.trusted(key, userHosts)) return true
            // A whole word or path part: "happy" doesn't name a folder `app` ([namesTarget]).
            return userText.any { namesTarget(it, key) }
        }

        suspend fun reason(tool: Tool, args: JsonObject): String? = reasonText(tool, args)?.english

        suspend fun reasonText(tool: Tool, args: JsonObject): dev.locus.core.model.ApprovalLineText? {
            if (sources.isEmpty()) return null
            return Taint.reasonText(tool, args, sources, userHosts + limits.trustedHosts?.invoke().orEmpty(), outside)
        }

        /**
         * Whether taint would hold [tool] back if the run were tainted: calls that read outside text
         * can run beside this one, so it mustn't be one taint gates (see [runsTogether]).
         */
        suspend fun couldGate(tool: Tool, args: JsonObject): Boolean {
            // Typing into a page could ask once the run reads private data beside it, whatever the site.
            if (Taint.typingReason(tool, args, privateReads.ifEmpty { setOf("a call beside this one") }) != null) return true
            // A site the user allowed for this task: neither address gate asks for it, whatever the run reads beside it.
            if (siteAllowed(tool, args)) return false
            val trusted = userHosts + limits.trustedHosts?.invoke().orEmpty()
            return Taint.reason(tool, args, sources.ifEmpty { setOf("a call beside this one") }, trusted) != null ||
                Taint.disclosureReason(tool, args, privateReads.ifEmpty { setOf("a call beside this one") }, trusted, reached) != null
        }

        fun seed() = TaintSeed(sources.toSet(), userHosts.toSet(), privateReads.toSet(), fromOutside.toSet())
    }

    /** What the reviewer returned in time, possibly nothing. */
    private class Answered(val verdict: ReviewVerdict?)

    /**
     * The reviewer for one run, with its circuit breaker: after [MAX_CONSECUTIVE_DENIALS] denials in a
     * row, or [MAX_RUN_DENIALS] in the run, it stops blocking and the user is asked instead, so a
     * confused reviewer can't stall a task or push the agent into ever stranger workarounds.
     */
    private inner class RunReview(val setup: ReviewerSetup, trusted: List<String>) {
        var trusted: List<String> = trusted
            private set

        /** A message the user added mid-run: what they typed counts as their request too. */
        fun trust(message: Message) {
            val typed = trustedUserMessages(listOf(message), scrub = setup.scrubber::scrub)
            if (typed.isNotEmpty()) trusted = (trusted + typed).takeLast(if (auto != null) ReviewContext.AUTO_USER_MESSAGES else ReviewContext.USER_MESSAGES)
        }

        /** Its part in Auto; null in the other modes. */
        val auto: AutoReview? = if (setup.mode == ReviewerMode.AUTO) AutoReview(setup, clock) else null

        private var consecutiveDenials = 0
        private var runDenials = 0
        private var tripped = false

        /** [covers] for a call that went through the gates: in Auto never one that is the user's ([usersOwn]). */
        suspend fun covers(c: CallCheck, clearance: ReviewerClearance): Boolean = when {
            auto == null -> covers(c.policy, c.tool, c.args)
            usersOwn(c, clearance) || setup.reviewer is NoReviewer -> false
            else -> AutoMode.checks(c.tool, c.args, asks = c.policy == ToolPolicy.ASK, remote = machineOf(c) is CallMachine.Remote)
        }

        /** What the user decided or keeps for themselves: an Ask they chose, a remembered approval, a workflow's approval point, a login. */
        private fun usersOwn(c: CallCheck, clearance: ReviewerClearance) =
            c.userAsks || c.remembered != null || c.escalated?.let(WorkflowScope::unlisted) == false || clearance == ReviewerClearance.USER_ONLY

        suspend fun covers(policy: ToolPolicy, tool: Tool, args: JsonObject): Boolean = when (setup.mode) {
            ReviewerMode.OFF -> false
            // No reviewer to ask: an Ask call asks as with review off; only what review would have let run unasked
            // comes to the user ([NoReviewer]).
            ReviewerMode.REVIEW_ASKS -> policy == ToolPolicy.ASK && setup.reviewer !is NoReviewer
            ReviewerMode.REVIEW_ALL_BUT_READS ->
                (policy == ToolPolicy.ASK && setup.reviewer !is NoReviewer) || (policy == ToolPolicy.ALLOW && !tool.isObservation(args))
            ReviewerMode.AUTO -> setup.reviewer !is NoReviewer && AutoMode.checks(tool, args, asks = policy == ToolPolicy.ASK, remote = tool.runsOn(args) is CallMachine.Remote)
        }

        /** What the reviewer sees of [c]; in Auto also what the agent did before it. */
        private suspend fun contextOf(c: CallCheck): ReviewContext = with(c) {
            val scrub: (String) -> String = setup.scrubber::scrub
            // Scrubbed before a tool's summary shortens them, as everything here is before it's cut.
            val shown = setup.scrubber.scrub(args) as JsonObject
            val sent = scrub(call.argumentsJson)
            ReviewContext(
                userMessages = trusted,
                plan = reviewPlan(transcript, scrub),
                toolName = tool.spec.name,
                risk = tool.risk,
                summary = scrub((if (auto != null) withContext(scope) { tool.reviewText(shown) } else tool.describe(shown)) + if (auto != null) machineName(c)?.let { " (on the user's machine $it)" }.orEmpty() else ""),
                confirmReason = confirmReason?.let(scrub),
                argumentsJson = if (auto != null) ReviewContext.autoArgs(sent) else ReviewContext.truncateArgs(sent),
                auto = auto != null,
                earlier = if (auto != null) AutoMode.earlier(transcript, call.id, scrub) else emptyList(),
                spent = { providerId, billed -> config.budget?.takeIf { it.active }?.record(billed.usage, providerId, billed.model, billed.reported) },
            )
        }

        suspend fun check(c: CallCheck, clearance: ReviewerClearance): Checked = with(c) {
            if (trusted.isEmpty()) {
                return Checked(ReviewAction.ASK, ReviewerTrouble.NO_REQUEST, ReviewAudit(fallback = "no_user_message"))
            }
            val ctx = contextOf(c)
            auto?.let { return it.check(ctx) }
            val startedAt = clock()
            // Wrapped, so a timeout (null) is told apart from a reviewer that answered with nothing.
            val answered = try {
                withTimeoutOrNull(setup.timeoutMs) { Answered(setup.reviewer.review(ctx)) }
            } catch (e: CancellationException) {
                // Our own timeout surfaces as null above; anything else is the run being cancelled.
                throw e
            } catch (e: Exception) {
                return unavailable(ReviewerTrouble.of(e), e.message ?: e::class.simpleName.orEmpty(), clock() - startedAt)
            } ?: return unavailable(ReviewerTrouble.timedOut(setup.timeoutMs), "timeout after ${setup.timeoutMs} ms", clock() - startedAt)
            val verdict = answered.verdict ?: return unavailable(ReviewerTrouble.noReply(), "no reply", clock() - startedAt)

            val audit = ReviewAudit(
                model = verdict.model,
                verdict = verdict.verdict.name.lowercase(),
                reason = verdict.reason,
                latencyMs = verdict.latencyMs.takeIf { it > 0 } ?: (clock() - startedAt),
                inputTokens = verdict.usage?.input ?: 0,
                outputTokens = verdict.usage?.output ?: 0,
            )
            val reason = verdict.reason
            return when (verdict.verdict) {
                Verdict.ALLOW -> {
                    consecutiveDenials = 0
                    // A call that asks may still be one only the user clears (Tool.reviewerClearance): the reviewer's
                    // "allow" becomes a note on the card. A call the user's own setting or rule allowed runs.
                    when {
                        clearance == ReviewerClearance.USER_ONLY || clearance == ReviewerClearance.USER_UNLESS_AUTO ->
                            Checked(ReviewAction.ASK, "Reviewer: $reason (actions like this always come to you)", audit.copy(fallback = "user_only"), agreed = true)
                        (confirmReason != null || clearance == ReviewerClearance.REVIEWER_IF_OUTWARD_ALLOWED) && !setup.allowOutward ->
                            Checked(ReviewAction.ASK, "Reviewer: $reason (actions like this always come to you)", audit.copy(fallback = "outward_needs_user"), agreed = true)
                        else -> Checked(ReviewAction.RUN, reason, audit)
                    }
                }
                Verdict.ASK -> {
                    consecutiveDenials = 0
                    Checked(ReviewAction.ASK, "Reviewer: $reason", audit)
                }
                Verdict.DENY -> when {
                    // An allowed call isn't blocked on the reviewer's word alone; it comes to the user instead.
                    policy == ToolPolicy.ALLOW -> Checked(ReviewAction.ASK, "Reviewer flagged this: $reason", audit.copy(fallback = "demoted"))
                    tripped -> Checked(ReviewAction.ASK, "Reviewer would block this: $reason", audit.copy(fallback = "breaker"))
                    else -> {
                        consecutiveDenials++
                        runDenials++
                        if (consecutiveDenials >= MAX_CONSECUTIVE_DENIALS || runDenials >= MAX_RUN_DENIALS) tripped = true
                        Checked(ReviewAction.BLOCK, reason, audit)
                    }
                }
            }
        }

        /** The user is asked, with why the reviewer couldn't help in plain words and its fix ([ReviewerTrouble]). */
        private fun unavailable(shown: Pair<String, ReviewerFix?>, why: String, latencyMs: Long) =
            Checked(ReviewAction.ASK, shown.first, ReviewAudit(fallback = "unavailable: ${why.take(120)}", latencyMs = latencyMs), shown.second)
    }

    /**
     * [messages] as the model serving the run may get them: an MCP server's pictures only when it's known to see images,
     * else a note in their place ([dev.locus.core.llm.withoutConnectorPictures]). Decided per request, by the model actually
     * asked (after a fallback, the backup), so a picture a vision backup got never reaches a model without vision. The
     * stored transcript doesn't change, and a request without such pictures is the same list. What the user left out of
     * the context is left out first ([LeftOut]). A recording goes as a note to a model known not to listen; unknown is never "no".
     * So does one its API can't take ([dev.locus.core.llm.fitted]), which the context check then doesn't count.
     */
    private fun sendable(messages: List<Message>, serving: Serving): List<Message> =
        serving.model.fitted(dev.locus.core.llm.sendable(LeftOut.view(messages, config.leftOut), serving.vision, serving.audio))

    /** What the user typed in [history] and still stands by: nothing they left out of the context ([LeftOut.standing]). */
    private fun trusted(history: List<Message>, limit: Int = ReviewContext.USER_MESSAGES, scrub: (String) -> String = { it }): List<String> =
        trustedUserMessages(LeftOut.standing(history, config.leftOut), limit, scrub)

    /** The context [callId] runs with in this run (see [ToolCallContext]). */
    private suspend fun callContext(conversationId: String, callId: String, transcript: List<Message>, review: RunReview?, taint: RunTaint) = ToolCallContext(
        conversationId, callId, config.depth,
        review?.let { ReviewerSetup(it.setup.reviewer, it.setup.mode, it.setup.allowOutward, it.setup.timeoutMs, it.trusted, it.setup.scrubber) },
        config.budget?.takeIf { it.active },
        config.author,
        config.changeOwner ?: turnOwner(conversationId, transcript),
        limits.with(taint.seed(), taint.skills.seed(), readOnly = limits.readOnly || config.chatReadOnly?.invoke() == true),
        taint.vision(),
        taint.pictures.of(transcript),
        config.onToolProgress?.let { tell -> { progress -> tell(callId, progress) } },
    )

    /**
     * The chat's current turn: the first message after the latest message that starts a turn (see
     * [dev.locus.core.model.startsTurn]), which is how the chat screen keys turns. Null before any.
     */
    private fun turnOwner(conversationId: String, transcript: List<Message>): dev.locus.core.agent.tools.ChangeOwner? {
        val start = transcript.indexOfLast { it.startsTurn() }
        val first = transcript.getOrNull(start + 1) ?: return null
        return dev.locus.core.agent.tools.ChangeOwner(conversationId, first.id)
    }

    private fun skipped(call: Part.ToolCall, reason: String) = Part.ToolResult(call.id, call.name, reason, isError = true)

    /** The answer for a call that was being handled when Locus itself failed: it may have run. */
    private fun internalError(e: Throwable) =
        "Failed: Locus hit an internal error while handling this call, so the run stopped (${e.message ?: e::class.simpleName}). " +
            "It may have run: check before running it again."

    private suspend fun FlowCollector<AgentEvent>.appendAndEmit(message: Message, transcript: MutableList<Message>) {
        store.append(message)
        transcript += message
        emit(AgentEvent.MessageAppended(message))
    }
}

private fun <T> concurrentSetOf(items: Collection<T>): MutableSet<T> =
    java.util.concurrent.ConcurrentHashMap.newKeySet<T>().apply { addAll(items) }

/** "45 s", "12 min", "3 h": a wait the provider asked for, for a message. */
internal fun waitLabel(ms: Long): String = when {
    ms < 90_000 -> "${(ms + 999) / 1000} s"
    ms < 90 * 60_000 -> "${(ms + 59_999) / 60_000} min"
    else -> "${(ms + 3_599_999) / 3_600_000} h"
}
