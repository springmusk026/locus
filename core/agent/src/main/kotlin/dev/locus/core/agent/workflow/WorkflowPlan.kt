package dev.locus.core.agent.workflow

import dev.locus.core.model.withAsciiNumber
import dev.locus.core.agent.Tool
import dev.locus.core.model.AgentControlTools
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolGroup
import dev.locus.core.model.Workflow
import dev.locus.core.model.WorkflowCheck
import dev.locus.core.model.WorkflowParam
import dev.locus.core.model.WorkflowParamType
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * A workflow as one run sends it: parameters filled in, rides on the run's user message as a note
 * (never the system prompt, so the cached prefix holds). The message is also where Locus reads it
 * back from, for the run's approvals ([WorkflowScope]) and its receipt's checks ([WorkflowChecks]),
 * so it survives a restart and a "Continue" with nothing else stored.
 */
@Serializable
data class WorkflowPlan(
    val id: String,
    val name: String,
    val goal: String,
    val inputs: Map<String, String> = emptyMap(),
    val steps: List<String> = emptyList(),
    @SerialName("allowed_tools") val tools: List<String> = emptyList(),
    @SerialName("always_ask") val approvals: List<String> = emptyList(),
    @SerialName("success_checks") val checks: List<WorkflowCheck> = emptyList(),
    @SerialName("expected_output") val expectedOutput: String = "",
    /** The project a scheduled run of a project's workflow starts its chat in; null for a shared one or a run in a chat. */
    val project: String? = null,
    /**
     * The task budget this run starts with, instead of the chat's own or the default from Settings; null
     * keeps those. Set by the built-in research workflow ([ResearchWorkflow]); left out of the JSON when
     * null, so other plans read back byte for byte as before.
     */
    @SerialName("task_budget") val budget: dev.locus.core.model.TaskBudget? = null,
    /**
     * What to tell the agent when the task's budget stops it: it then gets a few more steps to finish from
     * what it has ([dev.locus.core.agent.AgentConfig.budgetWrapUp]). Blank: the budget stops it outright.
     */
    @SerialName("on_budget_reached") val wrapUp: String = "",
)

/** What a run sends: [text] is the user's visible message, [note] the plan for the model. */
data class RenderedWorkflow(val text: String, val note: String, val plan: WorkflowPlan)

/** A parameter value that can't be used, for the run sheet. */
class WorkflowInputException(val param: String, message: String) : IllegalArgumentException(message)

object WorkflowRender {
    private val json = Json { encodeDefaults = false; prettyPrint = false }
    private val SLOT = Regex("""\{([a-z][a-z0-9_]{0,31})\}""")

    /**
     * Fills [workflow]'s slots with [values] (defaults for what's missing) and builds the message.
     * Throws [WorkflowInputException] for a missing required value or one that isn't of its type.
     */
    fun render(workflow: Workflow, values: Map<String, String>, projectId: String? = null): RenderedWorkflow {
        val filled = inputs(workflow.parameters, values)
        fun fill(text: String) = SLOT.replace(text) { m -> filled[m.groupValues[1]] ?: m.value }
        val plan = WorkflowPlan(
            id = workflow.id,
            name = workflow.name,
            goal = fill(workflow.goal).trim(),
            inputs = filled,
            steps = workflow.steps.map(::fill).filter { it.isNotBlank() },
            tools = workflow.tools,
            approvals = workflow.approvals,
            checks = workflow.checks.map { it.copy(label = fill(it.label), value = fill(it.value)) },
            expectedOutput = fill(workflow.expectedOutput),
            project = projectId,
        )
        val note = note(plan)
        // The run's approval points and tool fence are read back from this note: a run whose plan
        // wouldn't read back exactly doesn't start, rather than running unfenced.
        if (note.length > MAX_NOTE_CHARS) throw WorkflowInputException("", "This workflow's plan is too long once the inputs are filled in (over $MAX_NOTE_CHARS characters). Shorten the inputs.")
        if (planInNote(note) != plan) throw WorkflowInputException("", "This workflow's plan couldn't be prepared from these values. Check the inputs for unusual text.")
        return RenderedWorkflow(text = plan.goal, note = note, plan = plan)
    }

    /** The most a rendered plan note may hold: a long input used in several slots could otherwise fill the context. */
    const val MAX_NOTE_CHARS = 32_000

    /** Markup Locus uses to frame notes and plans; a value carrying it could pass for Locus's own. */
    private val RESERVED_TAGS = listOf(OPEN, CLOSE, "<locus_mode>", "</locus_mode>", "<locus_result>", "</locus_result>")

    /** The values to run with: [values] checked against each parameter's type, defaults where blank. */
    fun inputs(params: List<WorkflowParam>, values: Map<String, String>): Map<String, String> = params.associate { p ->
        val typed = values[p.name]?.trim().orEmpty().ifEmpty { p.default?.trim().orEmpty() }
        val raw = if (p.type == WorkflowParamType.NUMBER) typed.withAsciiNumber() else typed
        if (raw.isEmpty()) {
            if (p.required) throw WorkflowInputException(p.name, "${p.title} is required.")
            return@associate p.name to ""
        }
        RESERVED_TAGS.firstOrNull { raw.contains(it, ignoreCase = true) }?.let {
            throw WorkflowInputException(p.name, "${p.title} can't contain “$it”.")
        }
        val problem = when (p.type) {
            WorkflowParamType.TEXT -> null
            WorkflowParamType.URL -> if (Regex("^https?://\\S+$", RegexOption.IGNORE_CASE).matches(raw)) null else "${p.title} must be a web address starting with http:// or https://."
            WorkflowParamType.PATH -> if (raw.split('/', '\\').any { it == ".." }) "${p.title} can't go up a folder with “..”." else null
            WorkflowParamType.NUMBER -> if (raw.toDoubleOrNull() == null) "${p.title} must be a number." else null
            WorkflowParamType.BOOLEAN -> if (raw.lowercase() in setOf("true", "false")) null else "${p.title} must be true or false."
            WorkflowParamType.CHOICE -> if (p.options.isEmpty() || raw in p.options) null else "${p.title} must be one of ${p.options.joinToString()}."
        }
        if (problem != null) throw WorkflowInputException(p.name, problem)
        p.name to (if (p.type == WorkflowParamType.BOOLEAN) raw.lowercase() else raw)
    }

    const val OPEN = "<workflow_plan>"
    const val CLOSE = "</workflow_plan>"
    private const val LEAD = "The user started their saved workflow"

    /**
     * The note for the model. The plan is guidance, not a script: the agent adapts steps to what it
     * finds, and says so. Tools outside the list and the approval points ask the user. It ends with
     * one line per check, which Locus reads for the checks it can't verify itself.
     */
    fun note(plan: WorkflowPlan): String = buildString {
        append("$LEAD “${plan.name}”. The plan below worked before; follow it, but it is a plan, not a script: ")
        append("check what you find, adapt or skip a step when the situation differs, and say briefly what you changed. ")
        append("Calls outside allowed_tools, and those in always_ask, will ask the user first. ")
        if (plan.checks.isNotEmpty()) {
            append("Before your final answer, verify each success check and end with one line per check, exactly: ")
            append("“Check: <label> — passed” or “Check: <label> — failed: <why>”. ")
        }
        if (plan.expectedOutput.isNotBlank()) append("Your final answer should give: ${plan.expectedOutput}. ")
        append("\n").append(OPEN).append(planJson(plan)).append(CLOSE)
    }

    /**
     * The plan as JSON with every `<` escaped (`<`, which JSON reads back as `<`), so no value can
     * close the tag around it. `<` only ever appears inside JSON strings, so this is exact, and a plan
     * without one is byte-for-byte what earlier versions wrote.
     */
    private fun planJson(plan: WorkflowPlan) = json.encodeToString(WorkflowPlan.serializer(), plan).replace("<", "\\u003c")

    /** The plan carried by [message], or null when it doesn't carry one. */
    fun planIn(message: Message): WorkflowPlan? = planNote(message)?.let(::planInNote)

    private fun planNote(message: Message): String? {
        if (message.role != Role.USER) return null
        return message.parts.filterIsInstance<Part.Text>().firstOrNull { ModeNote.isNote(it.text) && OPEN in it.text }?.text
    }

    /**
     * The plan in a note's text ([note]'s output), or null. The plan is the note's last part, so it ends
     * at the last closing tag. Notes from before `<` was escaped may hold a tag inside a value; the
     * first opening tag is tried, then the last.
     */
    fun planInNote(text: String): WorkflowPlan? {
        val end = text.lastIndexOf(CLOSE)
        if (end < 0) return null
        return listOf(text.indexOf(OPEN), text.lastIndexOf(OPEN, end)).distinct().filter { it in 0 until end }.firstNotNullOfOrNull { start ->
            val body = text.substring(start + OPEN.length, end)
            runCatching { Json { ignoreUnknownKeys = true }.decodeFromString(WorkflowPlan.serializer(), body) }.getOrNull()
        }
    }

    /**
     * Stands in for a workflow note that can't be read (damaged, or from before inputs were checked):
     * every call that changes something asks the user, so the run is never less fenced than its plan.
     */
    private val UNREADABLE = WorkflowPlan(id = "", name = "(plan unreadable)", goal = "", tools = listOf("(none: the plan couldn't be read)"))

    private val NOTE_START = ModeNote.wrap("\u0000").substringBefore('\u0000')
    private val NOTE_END = ModeNote.wrap("\u0000").substringAfter('\u0000')

    /** One string for a scheduled task's prompt: the visible text, then the plan as a note. */
    fun stored(rendered: RenderedWorkflow): String = rendered.text + ModeNote.wrap(rendered.note)

    /** A scheduled task's prompt split back into its text and its plan note (null for an ordinary prompt). */
    fun split(prompt: String): Pair<String, String?> {
        val at = prompt.indexOf(NOTE_START + LEAD)
        if (at < 0) return prompt to null
        return prompt.substring(0, at) to prompt.substring(at + NOTE_START.length).removeSuffix(NOTE_END)
    }

    /** What to show of a stored prompt: the text without the plan. */
    fun visible(prompt: String): String = split(prompt).first

    /**
     * The workflow the chat's current task runs: the plan on the latest message that started a task.
     * Messages that join a task (sent mid-task, notes from Locus, helper reports) don't end it; anything
     * else the user sent starts a new task, which isn't the workflow's.
     */
    fun active(history: List<Message>): WorkflowPlan? {
        for (m in history.asReversed()) {
            if (m.role != Role.USER) continue
            // A workflow note that doesn't read back still fences the run: it never runs unfenced.
            planNote(m)?.let { return planInNote(it) ?: UNREADABLE }
            if (ModeNote.isAgentNote(m) || ModeNote.isMidTask(m)) continue
            if (m.userText.startsWith(HELPER_REPORT)) continue
            if (m.parts.any { it is Part.Checkpoint }) continue
            return null
        }
        return null
    }

    private const val HELPER_REPORT = "[sub-agent report]"
}

/**
 * A workflow's declared tools at run time, the way a skill's manifest limits its own: a call outside
 * them, or one marked always-ask, goes to the user (Ask) instead of running on its own. It only ever
 * adds an approval; Deny, read-only runs and the user's own Ask still win.
 */
object WorkflowScope {
    /** Tools that steer the agent itself and change nothing (the checklist, a question, a plan). */
    private val CONTROL = setOf(AgentControlTools.TODO_WRITE, AgentControlTools.ASK_USER, AgentControlTools.PLAN_PROPOSE)

    /** The capability key of a call: `connector:<id>` for connector and MCP tools, else the tool's name. */
    fun key(toolName: String, args: JsonObject): String {
        if (toolName in ToolGroup.CONNECTOR_TOOLS) {
            (args["connector"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { return ToolGroup.connectorKey(it) }
        }
        return toolName
    }

    /**
     * Why this call must ask the user under [plan], or null to leave the decision to the normal policy.
     * [observation] is whether the call only looks ([Tool.isObservation]): looking is always allowed.
     */
    fun escalation(plan: WorkflowPlan, toolName: String, args: JsonObject, observation: Boolean): String? {
        val key = key(toolName, args)
        if (key in plan.approvals || toolName in plan.approvals) {
            return "The workflow “${plan.name}” asks before this step: it needed your approval when the workflow was saved."
        }
        // No declared tools means none are allowed: every call that changes something asks.
        if (observation || toolName in CONTROL) return null
        if (key in plan.tools) return null
        // A connector tool named in the list without a connector covers every connector.
        if (key != toolName && toolName in plan.tools) return null
        if (plan.tools.isEmpty()) return "The workflow “${plan.name}” has no tools listed, so $key$FENCE"
        return "$key isn't one of the workflow “${plan.name}”'s tools, so it$FENCE"
    }


    /**
     * Whether [why] only says the workflow didn't list the tool, which Auto may decide. An approval point is the user's
     * own; so is a reason this doesn't know, and one joined with such a reason.
     */
    fun unlisted(why: String): Boolean = why.lines().all { it.endsWith(FENCE) }

    private const val FENCE = " needs your approval."

    suspend fun escalation(plan: WorkflowPlan, tool: Tool, args: JsonObject): String? =
        escalation(plan, tool.spec.name, args, tool.isObservation(args))

    /**
     * What a scheduled run of [workflow] can't do, for the schedule sheet: scheduled runs are read-only
     * and have nobody to ask (docs/design/scheduled-runs.md), so its approval points ([needYou]) and
     * the declared tools that change things ([changes]) are refused when it runs unattended. A workflow
     * that declares no tools ([noTools]) can't promise anything: whatever step changes something is refused.
     */
    data class Unattended(val needYou: List<String>, val changes: List<String>, val noTools: Boolean = false) {
        val fullyRuns: Boolean get() = needYou.isEmpty() && changes.isEmpty() && !noTools
    }

    fun unattended(workflow: Workflow): Unattended {
        val changes = workflow.tools.filter { key ->
            key !in workflow.approvals && key !in CONTROL &&
                dev.locus.core.model.ToolCapability.of(if (key.startsWith("connector:")) "mcp_call" else key) != dev.locus.core.model.ToolCapability.READ
        }
        return Unattended(workflow.approvals, changes, noTools = workflow.tools.isEmpty())
    }
}
