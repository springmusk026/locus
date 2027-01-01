package dev.locus.core.data.tasks

import dev.locus.core.agent.ApprovalPreview
import dev.locus.core.agent.ObjectSchema
import dev.locus.core.agent.ReviewerClearance
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.str
import dev.locus.core.data.device.askedTime
import dev.locus.core.data.device.reminderTime
import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import dev.locus.core.model.FollowUp
import dev.locus.core.model.FollowUps
import dev.locus.core.model.TaskDrafts
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonObject
import java.time.ZoneId

/**
 * follow_up (docs/design/scheduled-runs.md, "Follow-ups"): the agent sets one later look back into this chat. Only the
 * user's own chat may: a helper, a scheduled run, a follow-up itself and a Read-only chat are refused, so none can set
 * the next one. The first on this phone always asks, and only the user can answer; after that the tool's own setting
 * counts, and a run that has read outside content asks each time ([dev.locus.core.agent.Taint]).
 */
class FollowUpTool(
    private val plans: FollowUpPlans,
    /** Which of the follow-ups wait on another branch of a chat than the one it is on, at a time ([onOtherBranches]). */
    private val onOtherBranches: suspend (String, List<FollowUp>, Long) -> Set<String>,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val now: () -> Long = System::currentTimeMillis,
) : Tool {
    override val risk = ToolRisk.WRITE

    // It runs later in the same chat, read-only, and the user sees it there; the first one asks all the same.
    override val defaultPolicy = ToolPolicy.ALLOW

    override val spec = ToolSpec(
        FollowUps.TOOL,
        "Set one follow-up for yourself in this chat: at the time you give, this chat runs once more on its own, with everything in it, and " +
            "does your check. Use it when something is worth looking at again later (\"check again tomorrow morning\", a delivery, a build, " +
            "an answer that isn't out yet) and the user would want that. It only reads and looks; anything it would send or change " +
            "waits for the user's approval. The user is told only when there is something new. One per chat at a time, none " +
            "between ${FollowUps.QUIET.label} (it then runs when those hours end), and it can't set another. For something that repeats use task_draft, and " +
            "to just remind the user of something use remind_me.",
        ObjectSchema()
            .string("reason", "One short line for the user, in their language: what you'll look at, e.g. \"See if the parcel has arrived\".")
            .string("check", "What to do then, as an instruction to yourself: what to look up, where, and what counts as news compared with now.")
            .string("at", "When: 2026-11-10T09:00 in the phone's time zone, or with an offset. At most 14 days ahead.", required = false)
            .integer("in_minutes", "Or: this many minutes from now (at least 10).", required = false)
            .build(),
    )

    override fun describe(args: JsonObject) = describeText(args).english

    override fun describeText(args: JsonObject) = ApprovalLineText(ApprovalPhrase.SET_FOLLOW_UP, TaskDrafts.oneLine(args.str("reason").orEmpty()).take(FollowUps.MAX_REASON))

    /** The time it will really run, out of the quiet hours; the reason and the check get rows of their own. */
    override suspend fun preview(args: JsonObject): ApprovalPreview? = runCatching {
        val label = ApprovalLineText(ApprovalPhrase.ROW_WHEN)
        ApprovalPreview(listOf(ApprovalPreview.Row(label.english, whenText(plans.timeFor(timeOf(args))), labelText = label)), says = setOf("at", "in_minutes"))
    }.getOrNull()

    override suspend fun mustConfirmText(args: JsonObject): ApprovalLineText? =
        ApprovalLineText(ApprovalPhrase.REASON_FIRST_FOLLOW_UP).takeUnless { plans.now.agreed }

    override suspend fun reviewerClearance(args: JsonObject): ReviewerClearance =
        if (plans.now.agreed) ReviewerClearance.REVIEWER else ReviewerClearance.USER_ONLY

    override suspend fun precheck(args: JsonObject): String? = try {
        chat().let { plans.problem(it, timeOf(args), elsewhere = onOtherBranches(it, plans.now.list, now())) }.also { texts(args) }
    } catch (e: ToolException) {
        e.message
    }

    override suspend fun execute(args: JsonObject): ToolResult {
        val (reason, check) = texts(args)
        val asked = timeOf(args)
        // What the run had read travels with the check, which may say what a page told it to (docs/design/taint.md).
        val read = currentCoroutineContext()[ToolCallContext]?.taint?.sources.orEmpty().sorted()
        val chat = chat()
        val set = plans.add(chat, asked, reason, check, FollowUpChat(read, onOtherBranches(chat, plans.now.list, now())))
        // Past by now: the approval waited that long, and it runs as soon as it can.
        val moved = if (set.at != asked && set.at == plans.timeFor(asked)) " (moved out of the quiet hours, ${FollowUps.QUIET.label})" else ""
        return ToolResult(
            "Follow-up set for about ${whenText(set.at)}$moved. The user sees it in this chat and in Tasks, where they can cancel it. " +
                "Tell them in a few words when you'll look again. ${FollowUps.idNote(set.id)}",
        )
    }

    private fun timeOf(args: JsonObject): Long = askedTime(args, zone(), now()).first

    private fun whenText(at: Long) = "${reminderTime(at, zone())} (${zone().id})"

    private fun texts(args: JsonObject): Pair<String, String> {
        val reason = TaskDrafts.oneLine(args.str("reason").orEmpty())
        val check = args.str("check")?.trim().orEmpty()
        val problem = when {
            reason.isEmpty() -> "Give `reason`: one short line that tells the user what you'll look at."
            reason.length > FollowUps.MAX_REASON -> "`reason` is at most ${FollowUps.MAX_REASON} characters."
            check.isEmpty() -> "Give `check`: what to do at that time."
            check.length > FollowUps.MAX_CHECK -> "`check` is at most ${FollowUps.MAX_CHECK} characters."
            else -> null
        }
        if (problem != null) throw ToolException(problem)
        return reason to check
    }

    /** The user's own chat this call runs in; refused anywhere else. */
    private suspend fun chat(): String {
        val ctx = currentCoroutineContext()[ToolCallContext]
        val refusal = when {
            ctx == null -> "Not available here: follow_up only works in a chat in Locus."
            ctx.depth > 0 -> "Not available to helpers. Say in your report what is worth checking later, and when."
            ctx.readOnly -> "Not available in this run: a follow-up, a scheduled run and a Read-only chat can't set a follow-up. Say in your answer what is worth checking later."
            else -> return ctx.conversationId
        }
        throw ToolException(refusal)
    }
}
