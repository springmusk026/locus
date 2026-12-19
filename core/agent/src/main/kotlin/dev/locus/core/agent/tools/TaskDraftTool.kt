package dev.locus.core.agent.tools

import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.str
import dev.locus.core.model.ScheduleIntervals
import dev.locus.core.model.TaskDrafts
import dev.locus.core.model.TaskProposal
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * task_draft (docs/design/scheduled-runs.md, "From a chat"): the agent proposes a scheduled task, which the chat
 * shows as a card with Review and Dismiss. Review opens the task sheet filled in; only the sheet's Save creates
 * the task. This tool stores nothing and starts nothing, so it is a read ([ToolRisk.READ]): the chat's card is
 * rebuilt from the call in the transcript ([TaskDrafts.call]).
 *
 * Only the user's own chat may propose one: a helper, a scheduled or triggered run and a Read-only chat are
 * refused, so a task can't create tasks. Discovery-only ([dev.locus.core.agent.ToolDiscovery.DISCOVERY_ONLY]),
 * so chats made before it keep their tool list and cached prefix.
 */
class TaskDraftTool : Tool {
    override val risk = ToolRisk.READ

    override val spec = ToolSpec(
        TaskDrafts.TOOL,
        "Propose a scheduled task: a prompt Locus runs again and again on a schedule, in the background, such as every morning, " +
            "every day at 7, hourly or weekly. Use it when the user asks to schedule something, repeat it, do it every day, remind " +
            "them regularly with a summary, check something on a recurring basis, or turn what you just did into a routine; don't " +
            "say it can't be done. It creates nothing: the user sees a card in this chat, reviews the task sheet (name, prompt, " +
            "how often, start time), and saves it themselves. Write the prompt as a complete instruction to the agent that will " +
            "run it later without this chat (it can't see this conversation), e.g. \"Check the weather in Lisbon and tell me if I " +
            "need an umbrella today.\" Scheduled runs only read and look: anything they'd send or change waits for the user's approval.",
        schema,
    )

    override fun describe(args: JsonObject) = "Draft task “${args.str("name").orEmpty().take(TaskDrafts.MAX_NAME).ifEmpty { "…" }}” for your review"

    override suspend fun execute(args: JsonObject): ToolResult {
        refusal(currentCoroutineContext()[ToolCallContext])?.let { throw ToolException(it) }
        val draft = parse(args)
        val schedule = scheduleWords(draft)
        return ToolResult(
            "Nothing was created or scheduled. The user now sees a card for “${draft.name}” ($schedule) in this chat in the Locus app on their phone, with Review and Dismiss. " +
                "Review opens the task sheet with your name, prompt and schedule filled in; they can change any of it, pick the time and how often, " +
                "and save it themselves. Don't say the task is scheduled or set up: say it is waiting for their review on the card.",
        )
    }

    /** Why this run may not propose a task; null when it may (the user's own chat). */
    private fun refusal(ctx: ToolCallContext?): String? = when {
        ctx == null -> "Not available here: task_draft only works in the user's own chat, where its card can show."
        ctx.depth > 0 -> "Not available to helpers: a helper can't propose scheduled tasks. Report the schedule you'd suggest " +
            "to the agent that started you instead."
        ctx.readOnly -> "Not available in this run: a task can't create tasks, and a scheduled, triggered or Read-only run can't " +
            "propose one. Mention the schedule you'd suggest in your answer instead."
        else -> null
    }

    /** The proposal [args] describe, or a [ToolException] saying what's wrong. */
    internal fun parse(args: JsonObject): TaskProposal {
        args.keys.firstOrNull { it !in ARGUMENTS }?.let { throw ToolException("Unknown argument “$it”. task_draft takes ${ARGUMENTS.joinToString()}.") }
        val name = text(args, "name").ifEmpty { throw ToolException("Give `name`: a short title for the task, such as “Morning weather”.") }
        if (name.any { it.isISOControl() }) throw ToolException("`name` must be one line of plain text: no line breaks or control characters.")
        if (name.length > TaskDrafts.MAX_NAME) throw ToolException("`name` is at most ${TaskDrafts.MAX_NAME} characters; give a shorter title.")
        val prompt = text(args, "prompt").ifEmpty { throw ToolException("Give `prompt`: the instruction each scheduled run follows.") }
        if (prompt.length > TaskDrafts.MAX_PROMPT) throw ToolException("`prompt` is at most ${TaskDrafts.MAX_PROMPT} characters; make it shorter.")
        val repeat = TaskDrafts.REPEATS[text(args, "repeat")]
            ?: throw ToolException("`repeat` must be one of ${TaskDrafts.REPEATS.keys.joinToString()}.")
        val at = text(args, "at").takeIf { it.isNotEmpty() }?.let { raw ->
            if (!TaskDrafts.onDays(repeat.minutes)) {
                throw ToolException("`at` only applies to daily and weekly; leave it out for ${text(args, "repeat")}, which starts right after the user saves it.")
            }
            TaskDrafts.timeOf(raw) ?: throw ToolException("`at` is a 24-hour time of day as HH:MM, such as 07:30 or 18:00.")
        }
        return TaskProposal(name, prompt, repeat.minutes, at)
    }

    private fun text(args: JsonObject, key: String): String = when (val v = args[key]) {
        null, kotlinx.serialization.json.JsonNull -> ""
        is JsonPrimitive -> if (v.isString) v.content.trim() else throw ToolException("`$key` must be a string.")
        else -> throw ToolException("`$key` must be a string.")
    }

    /** "daily at 07:30", "hourly", in the model's English. */
    private fun scheduleWords(p: TaskProposal): String {
        val period = ScheduleIntervals.label(p.intervalMinutes).lowercase()
        return p.timeOfDay?.let { "$period at " + String.format(java.util.Locale.ROOT, "%02d:%02d", it / MINUTES_PER_HOUR, it % MINUTES_PER_HOUR) } ?: "$period, starting when saved"
    }

    private companion object {
        const val MINUTES_PER_HOUR = 60
        val ARGUMENTS = listOf("name", "prompt", "repeat", "at")

        val schema: JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("name") {
                    put("type", "string")
                    put("description", "A short title for the task, at most ${TaskDrafts.MAX_NAME} characters, e.g. \"Morning weather\".")
                }
                putJsonObject("prompt") {
                    put("type", "string")
                    put(
                        "description",
                        "What each scheduled run should do, written as an instruction to the agent that runs it (it won't see this chat). " +
                            "At most ${TaskDrafts.MAX_PROMPT} characters.",
                    )
                }
                putJsonObject("repeat") {
                    put("type", "string")
                    putJsonArray("enum") { TaskDrafts.REPEATS.keys.forEach { add(it) } }
                    put("description", "How often it runs: hourly, every_6_hours, daily (every day or every morning) or weekly (once a week).")
                }
                putJsonObject("at") {
                    put("type", "string")
                    put(
                        "description",
                        "Optional, daily and weekly only: the time of day as 24-hour HH:MM, e.g. 07:30. The first run is the next time it's " +
                            "that time; weekly then repeats on that weekday. Leave it out to start right after the user saves.",
                    )
                }
            }
            putJsonArray("required") { add(JsonPrimitive("name")); add(JsonPrimitive("prompt")); add(JsonPrimitive("repeat")) }
            put("additionalProperties", false)
        }
    }
}
