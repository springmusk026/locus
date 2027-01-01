package dev.locus.core.data.agent

import dev.locus.core.agent.ChatPolicy
import dev.locus.core.agent.ChatScope
import dev.locus.core.agent.RunScope
import dev.locus.core.agent.SkillScope
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.Taint
import dev.locus.core.agent.UntrustedContent
import dev.locus.core.agent.blockedBy
import dev.locus.core.agent.originOf
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.ProjectRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.ToolCatalog
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.ChatMode
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.RanAnyway
import dev.locus.core.model.ReviewAudit
import dev.locus.core.model.Role
import dev.locus.core.model.SubagentTools
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * "Run anyway" on calls the safety reviewer blocked ([ReviewerBlock]): runs one for the user and keeps the ones
 * chosen while a chat's turn was going. [AgentRunner] decides when they run: now, starting a turn, when the chat is
 * idle; at the running task's next step boundary ([runQueued]); or when its turn ends first.
 */
internal class ReviewerOverrides(
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
    private val tools: ToolCatalog,
    private val projects: ProjectRepository,
    /** [AgentRunner]'s change to a chat's [RunState]. */
    private val update: (conversationId: String, transform: (RunState) -> RunState) -> Unit,
) {
    /**
     * Blocked calls the user chose to run while that chat's turn was still going, oldest first. They run
     * at the next step boundary ([runQueued]), or when the turn ends if it ends first.
     */
    private val queued = ConcurrentHashMap<String, List<ReviewerBlock>>()

    /** Queues [block] behind the chat's earlier ones, until its turn's next step boundary or its end. */
    fun enqueue(conversationId: String, block: ReviewerBlock) {
        queued.merge(conversationId, listOf(block)) { older, newer -> older + newer }
    }

    /** Takes the chat's queued calls, oldest first, to run them now. */
    fun take(conversationId: String): List<ReviewerBlock> = queued.remove(conversationId).orEmpty()

    /** Forgets the chat's queued calls (the chat is being deleted). */
    fun drop(conversationId: String) {
        queued.remove(conversationId)
    }

    /** The run ended (cancelled) with calls still queued: their cards are offered again rather than run, where they are. Not "the task ended" when it only waits ([parked]). */
    fun offerAgain(conversationId: String, parked: Boolean) {
        queued.remove(conversationId)?.let { left ->
            update(conversationId) { st -> st.copy(reviewerBlocks = st.reviewerBlocks.map { b -> if (left.any { it.callId == b.callId }) b.copy(queued = false, interruption = b.interruption ?: ReviewerBlock.Interruption.NOT_STARTED.takeIf { !parked }) else b }) }
        }
    }

    /**
     * Runs [blocks], taken at the end of a turn ([take]), oldest first, handing each result to [store] as soon as it's
     * in; stored even when Stop comes meanwhile, since the call ran. Ended part-way (Stop, an error), the call it ended
     * in is offered again unless it ran ([run]), and the later ones go back to the queue, which the run's end offers
     * again ([offerAgain]): none of them is lost or run (#821). A refused call ([prepare]) doesn't end it.
     */
    suspend fun runTaken(conversationId: String, blocks: List<ReviewerBlock>, store: suspend (Message) -> Unit) {
        var tried = 0
        try {
            for (block in blocks) {
                tried++
                val note = run(conversationId, block, midTask = false) ?: continue
                withContext(NonCancellable) { store(note) }
            }
        } finally {
            if (tried < blocks.size) queued.merge(conversationId, blocks.drop(tried)) { newer, older -> older + newer }
        }
    }

    /**
     * Runs the calls the user chose to run anyway while the task worked, oldest first, as part of the
     * running step (the loop's [ToolCallContext] is current here). Returns their notes for the loop to
     * append. Cancelled part-way: results already in are stored, and calls not yet run go back to the
     * queue, so the turn's end offers them again.
     */
    suspend fun runQueued(conversationId: String): List<Message> {
        val overrides = take(conversationId)
        val ran = mutableListOf<Message>()
        overrides.forEachIndexed { i, block ->
            try {
                run(conversationId, block, midTask = true)?.let(ran::add)
            } catch (e: CancellationException) {
                queued.merge(conversationId, overrides.drop(i + 1)) { newer, older -> older + newer }
                withContext(NonCancellable) { ran.forEach { conversations.append(it) } }
                throw e
            }
        }
        return ran
    }

    /**
     * Runs a blocked call for the user and returns the message carrying its result, for the caller to
     * append; null when it couldn't run (the chat says why). Deny and the chat's own limits still apply
     * (they may have changed since). The original call was already answered with the block and history
     * is append-only, so the result reaches the agent as a hidden note: [midTask], a note of its own
     * inside the running task ([ModeNote.ranAnyway]); otherwise on a short user message that starts a
     * turn. Ended before the call finished (Stop, an error), its card is offered again, saying whether its tool had
     * begun ([ReviewerBlock.Interruption]); once it ran, its audit row is written even if Stop comes meanwhile.
     */
    suspend fun run(conversationId: String, block: ReviewerBlock, midTask: Boolean): Message? {
        update(conversationId) { st -> st.copy(reviewerBlocks = st.reviewerBlocks.filterNot { it.callId == block.callId }) }
        // Ran, or refused (the chat says why): its card stays gone. Anything else that ends this offers it again.
        var settled = false
        // Set as its tool begins: ended before that (in prepare, say), it didn't run at all.
        var began = false
        try {
            val call = prepare(conversationId, block)
            settled = call == null
            call ?: return null
            val startedAt = System.currentTimeMillis()
            val result = execute(conversationId, block, call, midTask) { began = true }
            settled = true
            withContext(NonCancellable) { record(conversationId, block, result, startedAt) }
            return ranAnywayMessage(conversationId, block, result, midTask)
        } finally {
            if (!settled) update(conversationId) { it.offeredAgain(block, if (began) ReviewerBlock.Interruption.CUT_OFF else block.interruption ?: ReviewerBlock.Interruption.NOT_STARTED) }
        }
    }

    /** A blocked call as it would run now. */
    private class Prepared(val tool: Tool, val args: JsonObject, val conversation: Conversation?)

    /** The call's tool and arguments, checked against today's limits; null when it can't run (the chat says why). */
    private suspend fun prepare(conversationId: String, block: ReviewerBlock): Prepared? {
        val tool = tools.forChat(conversations.get(conversationId))[block.toolName]
        val args = runCatching { Json.parseToJsonElement(block.argumentsJson) as JsonObject }.getOrNull()
        if (tool == null || args == null) {
            update(conversationId) { it.withNotice(RunNote.ToolGone) }
            return null
        }
        val c = conversations.get(conversationId)
        val current = settings.current()
        val refusal = c?.projectId?.let { current.ruledOut(it, tool, args) }
            ?: ChatPolicy.denial(tool, args, planMode = c?.planMode == true, disabled = c?.disabledTools.orEmpty(), temporary = c?.temporary == true)
            ?: tools.routedDenial(tool, current, c?.projectId)
            ?: "the tool is turned off in Settings → Permissions".takeIf { tools.policy(tool, current, c?.projectId) == ToolPolicy.DENY }
        if (refusal != null) update(conversationId) { it.copy(notice = "Couldn't run it: $refusal") }
        return Prepared(tool, args, c).takeIf { refusal == null }
    }

    /** Runs [call], showing its tool while it works. */
    private suspend fun execute(conversationId: String, block: ReviewerBlock, call: Prepared, midTask: Boolean, began: () -> Unit): ToolResult {
        update(conversationId) { it.copy(activeTool = call.tool.spec.name) }
        // At a step boundary it runs as one of the step's calls: the run's context under its own call id
        // (its workspace changes go to this turn), with the project scope the loop set. Idle, in the chat's
        // project and with what the chat has read ([idle]), as a run of its own would start.
        val callContext = if (midTask) coroutineContext[ToolCallContext]?.forCall(block.callId) else null
        return try {
            runCatchingCancellable {
                // Read inside, so a failed or cancelled history read still offers the card again ([run]) and clears the tool.
                val context = callContext ?: idle(conversationId, block, call)
                withContext(context) {
                    began()
                    val result = call.tool.execute(call.args)
                    result.savedTo?.let { path -> tools.outputSpill.originOf(call.tool.spec.name, call.args, result.content)?.let { tools.outputSpill.remember(path, it) } }
                    result
                }
            }.getOrElse(::failedResult)
        } finally {
            update(conversationId) { it.copy(activeTool = null) }
        }
    }

    /**
     * The context for a call run on an idle chat, from the chat's history as [AgentRunner.forChannels] reads it: what
     * the chat has read counts for the files it writes, the notes it saves and what it sends to the user's channels
     * ([dev.locus.core.agent.integrations.OutboundGuard.forCall]), as in a run of that chat. Its changes belong to no turn. A call that starts or waits for helpers
     * gets only the project: those work during a turn, with that turn's limits.
     */
    private suspend fun idle(conversationId: String, block: ReviewerBlock, call: Prepared): CoroutineContext {
        val reads = ChatReads.of(conversationId, conversations, settings, tools)
        val scope = projects.scopeOf(call.conversation)
        val run = RunScope(readOnly = ChatMode.of(call.conversation?.disabledTools.orEmpty()) == ChatMode.READ_ONLY, taint = reads.seed(), project = scope)
        val context = ToolCallContext(conversationId, block.callId, depth = 0, reviewer = null, run = run)
        return ChatScope.element(scope) + if (call.tool.spec.name in DURING_A_TURN) EmptyCoroutineContext else context
    }

    /** The audit log's row for the override: the user's approval over the reviewer's deny. */
    private suspend fun record(conversationId: String, block: ReviewerBlock, result: ToolResult, startedAt: Long) {
        conversations.record(
            AuditEntry(
                id = UUID.randomUUID().toString(),
                conversationId = conversationId,
                callId = block.callId,
                toolName = block.toolName,
                argumentsJson = block.argumentsJson,
                decision = ApprovalDecision.USER_APPROVED,
                resultPreview = ReviewAudit(verdict = "deny", reason = block.reason, overridden = true).prefix(result.content.take(AUDIT_PREVIEW_CHARS)),
                isError = result.isError,
                startedAt = startedAt,
                finishedAt = System.currentTimeMillis(),
            ),
        )
    }

    private companion object {
        /** How much of the result the audit log keeps. */
        const val AUDIT_PREVIEW_CHARS = 500

        /** The helper tools that work only during a chat turn, whose limits the helpers get. */
        val DURING_A_TURN = setOf(SubagentTools.SPAWN, SubagentTools.SEND, SubagentTools.WAIT)
    }
}

/** Why project [projectId] doesn't let [tool] run with [args]: its limits, or a rule of its that blocks the command (docs/design/rules.md). */
private fun AppSettings.ruledOut(projectId: String, tool: Tool, args: JsonObject): String? =
    ChatPolicy.projectDenial(tool, args, projectPolicies[projectId]) ?: blockedBy(projectRules[projectId].orEmpty(), tool.spec.name, args)

/** How much of a call's result reaches the agent, from Run anyway or an approved proposal. */
internal const val OVERRIDE_RESULT_CHARS = 20_000

/** A call that threw, as the result the agent reads; anything but an [Exception] (an Error) is not caught. */
private fun failedResult(e: Throwable): ToolResult = when (e) {
    is ToolException -> ToolResult.error(e.message.orEmpty())
    is Exception -> ToolResult.error("${e::class.simpleName}: ${e.message}")
    else -> throw e
}

/** The message that carries [result] to the agent (see [ReviewerOverrides.run]). */
private fun ranAnywayMessage(conversationId: String, block: ReviewerBlock, result: ToolResult, midTask: Boolean): Message {
    // Output from a tool that reads outside text is marked as such, so it taints the run (Taint.sourcesIn).
    val output = dev.locus.core.agent.passedOnText(result.content.take(OVERRIDE_RESULT_CHARS), result.images, result.extras).let { out ->
        if (Taint.isSource(block.toolName, out) && !UntrustedContent.isMarked(out)) {
            UntrustedContent.wrap(out, UntrustedContent.note("${block.toolName} output"))
        } else {
            out
        }
    }
    // The skill is named in it: a summary may replace the model's call before anyone reads this (SkillScope.activeIn).
    val skill = if (result.isError) null else SkillScope.activatedBy(block.toolName, block.argumentsJson, output)
    val note = RanAnyway(block.toolName, block.callId, result.isError, output, skill).note()
    val head = if (midTask) Part.Text(ModeNote.wrap(ModeNote.ranAnyway(block.summary))) else Part.Text(RanAnyway.LINE + block.summary)
    return Message(UUID.randomUUID().toString(), conversationId, Role.USER, listOf(head, Part.Text(ModeNote.result(note))), System.currentTimeMillis())
}

/**
 * [block]'s card, taken off to run it, back as it was before it ran (#821): just before the calls still queued after
 * it, so the cards keep the order the user chose them in.
 */
private fun RunState.offeredAgain(block: ReviewerBlock, how: ReviewerBlock.Interruption): RunState {
    val others = reviewerBlocks.filterNot { it.callId == block.callId }
    val at = others.indexOfFirst { it.queued }.takeIf { it >= 0 } ?: others.size
    return copy(reviewerBlocks = others.take(at) + block.copy(queued = false, interruption = how) + others.drop(at))
}
