package dev.locus.core.data.acp

import dev.locus.core.agent.AutoMode
import dev.locus.core.agent.AutoReview
import dev.locus.core.agent.Checked
import dev.locus.core.agent.ReviewAction
import dev.locus.core.agent.ReviewContext
import dev.locus.core.agent.ReviewerFix
import dev.locus.core.agent.ReviewerSetup
import dev.locus.core.agent.ReviewerTrouble
import dev.locus.core.agent.RunBudget
import dev.locus.core.agent.ToolReviewer
import dev.locus.core.agent.reviewChecklist
import dev.locus.core.agent.trustedText
import dev.locus.core.model.ReviewAudit
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.TodoStatus
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Auto for one coding agent's own permission questions (docs/design/auto-mode.md, "Coding agents"): while Auto is on, the
 * reviewer answers them instead of the user, with the agent's "allow once" or "reject once" and never with a wider choice.
 * Everything else comes to the user as without Auto. [on] and [reviews] are asked anew, so a switch counts from the next request.
 */
class ExternalAuto(
    private val agent: String,
    private val where: ExternalWhere,
    private val on: suspend () -> Boolean,
    /** The reviewer and the budget for a turn. */
    private val reviews: suspend () -> Reviews,
    /** Takes saved keys out of what the reviewer is sent; one that throws leaves the request to the user. */
    private val scrubber: suspend () -> (String) -> String = { { it } },
) {
    /** What one turn's reviews run on; [budget] null: the user set none. */
    class Reviews(val reviewer: ToolReviewer, val budget: RunBudget? = null)

    /** What became of a request: answered with [option], or the user's to answer, with [note] on its card. */
    internal class Ruling(val option: String? = null, val audit: ReviewAudit? = null, val note: String? = null, val fix: ReviewerFix? = null) {
        /** The reviewer itself left it to the user, rather than giving no verdict. */
        val flagged: Boolean get() = option == null && audit?.verdict != null
    }

    private class Turn(val key: String?, val review: AutoReview, val budget: RunBudget?)

    private val lock = Mutex()
    private var turn: Turn? = null

    /** Auto's answer to [call] with [options] in the chat as it stands ([transcript]); null: the user's, as without Auto. */
    internal suspend fun check(call: AcpToolCall, options: List<AcpPermissionOption>, transcript: ExternalTranscript): Ruling? {
        val answers = AutoAnswers.of(options)
        return if (answers == null || !call.reviewable || !on()) null else runCatchingCancellable { ruled(call, answers, transcript) }.getOrNull()
    }

    private suspend fun ruled(call: AcpToolCall, answers: AutoAnswers, transcript: ExternalTranscript): Ruling? {
        val scrub = scrubber()
        val typed = transcript.typed(scrub)
        val turn = turnOf(transcript.turnKey)
        return when {
            typed.isEmpty() -> Ruling(note = ReviewerTrouble.NO_REQUEST)
            turn.budget?.exceeded() != null -> Ruling(note = ReviewerTrouble.BUDGET_USED)
            else -> {
                val checked = turn.review.check(contextOf(call, transcript, typed, turn.budget, scrub))
                // Turned off while it was being checked: the user's again.
                if (on()) ruling(checked, answers) else null
            }
        }
    }

    private fun ruling(checked: Checked, answers: AutoAnswers): Ruling = when (checked.action) {
        ReviewAction.RUN -> Ruling(answers.allow, checked.audit)
        ReviewAction.BLOCK -> Ruling(answers.reject, checked.audit)
        ReviewAction.ASK -> Ruling(audit = checked.audit, note = checked.note, fix = checked.fix)
    }

    /** The reviews of the turn the user's message [key] started: the count of blocks and the budget are a turn's. */
    private suspend fun turnOf(key: String?): Turn = lock.withLock {
        turn?.takeIf { it.key == key } ?: reviews().let { r ->
            val setup = ReviewerSetup(r.reviewer, ReviewerMode.AUTO, timeoutMs = ReviewerSetup.AUTO_TIMEOUT_MS)
            Turn(key, AutoReview(setup, System::currentTimeMillis, asksUnchecked = true), r.budget).also { turn = it }
        }
    }

    /** What the reviewer is told. Everything goes through [scrub] before it's cut: the first part of a key across the cut would be found by nothing. */
    private fun contextOf(call: AcpToolCall, transcript: ExternalTranscript, typed: List<String>, budget: RunBudget?, scrub: (String) -> String): ReviewContext {
        val line = { text: String -> scrub(text).onOneLine() }
        val place = when (where) {
            is ExternalWhere.Phone -> "on the phone, in ${line(where.cwd)}"
            is ExternalWhere.Ssh -> "on the user's machine ${line(where.hostLabel)}, in ${line(where.cwd)}"
        }
        return ReviewContext(
            userMessages = typed,
            plan = transcript.plan?.takeIf { it.isNotEmpty() }?.let { steps -> reviewChecklist(steps.map { it.content to (TodoStatus.parse(it.status) ?: TodoStatus.PENDING) }, scrub) },
            toolName = call.kind.wire,
            risk = call.risk,
            summary = line(call.title),
            confirmReason = "a coding agent (${line(agent)}) asks before it does this $place; the summary and the arguments are its own words",
            argumentsJson = ReviewContext.autoArgs(scrub(call.reviewArguments().toString())),
            auto = true,
            earlier = transcript.earlierCalls(call.id, scrub),
            spent = { providerId, billed -> budget?.record(billed.usage, providerId, billed.model, billed.reported) },
        )
    }
}

/** The two answers Auto may give. */
private class AutoAnswers(val allow: String, val reject: String) {
    companion object {
        /**
         * Null where the agent doesn't offer both. Two ways to allow once differ in more than how long they last (Codex's "for
         * this turn"), so that choice is the user's. Of several refusals the first: Codex lists the one it works on after.
         */
        fun of(options: List<AcpPermissionOption>): AutoAnswers? {
            val allow = options.singleOrNull { it.kind == AcpOptionKind.ALLOW_ONCE }
            val reject = options.firstOrNull { it.kind == AcpOptionKind.REJECT_ONCE }
            return if (allow == null || reject == null) null else AutoAnswers(allow.id, reject.id)
        }
    }
}

/** Whether the reviewer can judge this request: not a plan or a change of mode, and all the agent sent of it is here to read. */
private val AcpToolCall.reviewable: Boolean
    get() = kind != AcpToolKind.SWITCH_MODE && !cut && content.none { it.unseen(id) } && (title.isNotBlank() || input != null || content.isNotEmpty() || locations.isNotEmpty())

/**
 * What [reviewArguments] can't carry, so the user looks: a picture or a file's content the agent sent along, and a terminal
 * whose output isn't here or is only its end. One named as [call] itself is where Codex will show the command it asks for,
 * which the input has; nothing has run in it yet.
 */
private fun AcpToolContent.unseen(call: String): Boolean = when (this) {
    is AcpToolContent.Terminal -> truncated || (output == null && id != call)
    is AcpToolContent.File -> file.inline || file.stored || file.path.isBlank()
    is AcpToolContent.Text, is AcpToolContent.Diff -> false
}

/** A kind the agent doesn't say may be anything, so it counts as running something. */
private val AcpToolCall.risk: ToolRisk
    get() = when (kind) {
        AcpToolKind.READ, AcpToolKind.SEARCH -> ToolRisk.READ
        AcpToolKind.EDIT, AcpToolKind.DELETE, AcpToolKind.MOVE -> ToolRisk.WRITE
        AcpToolKind.FETCH -> ToolRisk.NETWORK
        AcpToolKind.EXECUTE, AcpToolKind.THINK, AcpToolKind.SWITCH_MODE, AcpToolKind.OTHER -> ToolRisk.EXECUTE
    }

/** All of the request the card shows, shortest first: the middle of a long one is left out ([ReviewContext.autoArgs]). Nothing twice. */
private fun AcpToolCall.reviewArguments(): JsonElement {
    val sent = input.orEmpty()
    fun unsent(text: String?) = text?.let(::JsonPrimitive)?.takeUnless { it.toString() in sent }
    val files = locations.map { it.path } + content.filterIsInstance<AcpToolContent.File>().map { it.file.path }
    val printed = content.filterIsInstance<AcpToolContent.Terminal>().mapNotNull { it.output }
    return buildJsonObject {
        if (files.isNotEmpty()) put("files", files.distinct().asJson())
        textsBeside(title).takeIf { it.isNotEmpty() }?.let { put("says", it.asJson()) }
        input?.let { put("input", argumentsOrText(it)) }
        if (printed.isNotEmpty()) put("terminal", printed.asJson())
        val changes = content.filterIsInstance<AcpToolContent.Diff>()
        if (changes.isNotEmpty()) {
            put(
                "changes",
                buildJsonArray {
                    changes.forEach { c ->
                        add(
                            buildJsonObject {
                                put("path", c.path)
                                unsent(c.newText)?.let { put("new", it) }
                                unsent(c.oldText)?.let { put("old", it) }
                            },
                        )
                    }
                },
            )
        }
    }
}

private fun argumentsOrText(input: String): JsonElement = dev.locus.core.agent.argumentsOf(input) ?: JsonPrimitive(input)

private fun List<String>.asJson() = JsonArray(map(::JsonPrimitive))

/**
 * What the user typed in this chat, oldest first, the last few. Not what the agent replayed as theirs (a session opened from
 * its list: those have no time), nor a message that never went to it. [scrub]bed before the cut.
 */
private fun ExternalTranscript.typed(scrub: (String) -> String): List<String> = items.filterIsInstance<ExternalItem.User>().filter { !it.notSent && it.at > 0 }
    .mapNotNull { trustedText(it.ownWords, it.attachments.map { a -> a.name }, scrub) }.takeLast(ReviewContext.AUTO_USER_MESSAGES)

/**
 * The message without the passages quoted in it, which are the agent's words ([dev.locus.core.agent.QuoteWords.blockQuote]
 * marks each of their lines). Of a shortened one only the part before the cut, without the word that was cut: after it a
 * line may have lost its mark, and of a key only the first part may be left.
 */
private val ExternalItem.User.ownWords: String
    get() = (if (shortened == null) text else text.substringBefore(ExternalTranscriptCap.MARKER).dropLastWhile { !it.isWhitespace() }).lines().filterNot { it.startsWith(">") }.joinToString("\n")

/** The agent's latest steps before call [id]: what they were called with, never what came of them. */
private fun ExternalTranscript.earlierCalls(id: String, scrub: (String) -> String): List<String> = AutoMode.earlier(
    items.asReversed().asSequence().filterIsInstance<ExternalItem.Tool>().map { it.call }.filter { it.id != id }.map { it.kind.wire to (it.input ?: it.title) }, scrub,
)

private val SPACE = Regex("\\s+")
private const val LINE = 1_000

/** On one line, so it can't pose as another line of what the reviewer is told. */
private fun String.onOneLine(): String = replace(SPACE, " ").trim().take(LINE)
