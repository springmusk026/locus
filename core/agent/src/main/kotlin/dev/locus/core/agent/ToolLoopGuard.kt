package dev.locus.core.agent

import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.Part

/**
 * Stops a run whose model keeps calling tools that can't run, instead of letting it spin
 * (docs/design/model-capabilities.md, "Small models and tools").
 *
 * A chat's tool list is fixed when it's created, so a tool the user switched off stays declared and is
 * refused when called ([ChatPolicy]). Large models read the refusal and answer; small on-device ones
 * often call again, and again: a 0.8B model made 26 refused calls in a row on a one-line question. The
 * refusal can't remove the tool (that would break the prompt cache), so the loop has to end the turn.
 *
 * Two rules, checked once a step's calls all have results:
 *
 * - **Refused steps.** [REFUSED_STEPS] steps in a row in which every call was refused before it ran:
 *   a chat or project limit, Deny, read-only ([ApprovalDecision.POLICY_DENIED]), or a tool the chat
 *   doesn't have. Each refusal already told the model to answer without that tool, so a model that has
 *   ignored it twice won't stop on its own. Counted by step, not by call, so a model that calls three
 *   switched-off tools side by side and then answers isn't stopped.
 * - **Repeated failures.** The same call (tool and arguments) failing the same way in [REPEATED_FAILURES]
 *   steps in a row. "The same way" reads past what changes on every run of the same failure (#523): the time a
 *   command took ("Exit code 1 (12.3 s).") and the file a long result was saved to, which has a fresh name each time. Gemini CLI's loop detection stops at 5 identical consecutive calls
 *   (`TOOL_CALL_LOOP_THRESHOLD`, packages/core/src/services/loopDetectionService.ts); here only failures
 *   count, because polling a job or a helper with the same call is how waiting works. Each distinct
 *   failure keeps its own streak, counted once per step it appears in: five identical calls side by side
 *   in one step are one attempt, not five; a call that succeeds beside it (a status poll) doesn't hide
 *   it; a step without it ends its streak.
 *
 * - **Output-limit steps.** [OUTPUT_LIMIT_STEPS] steps in a row whose reply hit the output limit in the middle of a
 *   call (#523). Such a call never runs (its input is cut off), so the model tries again, often with the same too-large
 *   call, and each attempt bills the whole output limit. These steps count for nothing else.
 *
 * The user's own answers never count: a call they declined, or one the safety reviewer blocked (the
 * reviewer has its own breaker, which hands the decision to the user).
 *
 * Before either rule stops anything, [hint] makes a repeated argument mistake hard to miss: the same field of
 * the same tool refused by Locus's own argument checks a second time in a run (sending `"10"` after `"5"` is the
 * same mistake, though not the same call) gets a firm, specific sentence in front of the refusal.
 *
 * [unattended]: the run is a scheduled or triggered task nobody watches, so the stop message points at
 * the task and its model rather than the chat's tools menu ([ToolLoop.message]).
 */
internal class ToolLoopGuard(private val unattended: Boolean = false) {
    private var refusedSteps = 0
    private var cutOffSteps = 0
    /** Each failure (tool, arguments, error) of the last step, with how many steps in a row it has failed. */
    private var streaks: Map<Triple<String, String, String>, Int> = emptyMap()

    /** How many times each (tool, field) was refused by Locus's argument checks in this run. */
    private val fieldMisses = mutableMapOf<Pair<String, String>, Int>()

    /**
     * [results] with a hint in front of each argument refusal whose field already failed the same way on the
     * same tool earlier in this run: what the field must be, what was sent, and the exact fix when the
     * refusal has one. Only Locus's own refusals ([ApprovalDecision.INVALID_INPUT]) count; a server's errors
     * are its own text. Call once per step, before [afterStep].
     */
    fun hint(calls: List<Part.ToolCall>, results: List<Part.ToolResult>): List<Part.ToolResult> {
        val byId = calls.associateBy { it.id }
        return results.map { r ->
            val call = byId[r.callId]
            if (call == null || !r.isError || r.decision != ApprovalDecision.INVALID_INPUT) return@map r
            val tool = target(call)
            val repeated = JsonSchemas.failedFields(r.content).mapNotNull { field ->
                val n = (fieldMisses[tool to field] ?: 0) + 1
                fieldMisses[tool to field] = n
                (field to n).takeIf { n >= 2 }
            }
            if (repeated.isEmpty()) r else r.copy(content = hintText(tool, repeated, r.content) + "\n\n" + r.content)
        }
    }

    /**
     * Records one step's [calls] and their [results]; returns why to stop, or null to carry on. [cutOff]: the reply hit
     * the output limit, so its calls weren't run; only the output-limit rule counts it.
     */
    fun afterStep(calls: List<Part.ToolCall>, results: List<Part.ToolResult>, cutOff: Boolean = false): ToolLoop? =
        if (cutOff) afterCutOff(calls) else afterRanStep(calls, results)

    /** A step whose calls were answered as usual: the refused-steps and repeated-failures rules. */
    private fun afterRanStep(calls: List<Part.ToolCall>, results: List<Part.ToolResult>): ToolLoop? {
        cutOffSteps = 0
        if (results.isEmpty()) return null
        val byId = calls.associateBy { it.id }
        refusedSteps = if (results.all(::refused)) refusedSteps + 1 else 0
        // Successes are ignored; a failure missing from this step ends its streak.
        val failures = results.mapNotNullTo(LinkedHashSet()) { r ->
            byId[r.callId]?.takeIf { r.isError }?.let { call -> Triple(call.name, call.argumentsJson.trim(), sameFailure(unhinted(r.content))) }
        }
        streaks = failures.associateWith { (streaks[it] ?: 0) + 1 }
        val worst = streaks.maxByOrNull { it.value }
        return when {
            refusedSteps >= REFUSED_STEPS -> ToolLoop(ToolLoop.Kind.REFUSED, results.last().toolName, refusedSteps, unattended)
            worst != null && worst.value >= REPEATED_FAILURES -> ToolLoop(ToolLoop.Kind.REPEATED, worst.key.first, worst.value, unattended)
            else -> null
        }
    }

    /** A step whose reply hit the output limit mid-call: only the output-limit rule counts it. */
    private fun afterCutOff(calls: List<Part.ToolCall>): ToolLoop? {
        cutOffSteps++
        return if (cutOffSteps >= OUTPUT_LIMIT_STEPS) ToolLoop(ToolLoop.Kind.OUTPUT_LIMIT, calls.lastOrNull()?.name.orEmpty(), cutOffSteps, unattended) else null
    }

    companion object {
        const val REFUSED_STEPS = 3

        /** Output-limit steps with a call in a row before the run stops. */
        const val OUTPUT_LIMIT_STEPS = 3

        /** A saved output's path in a result (".locus/out/20261101-142233-3fa-web_read.log"), new every time. */
        private val SAVED_PATH = Regex("\\S*" + Regex.escape(SavedOutput.DIR) + "/\\S+?\\.log")

        /** [LongOutput.note]'s count, which follows the output's length. */
        private val CUT_COUNT = Regex("\\[… [\\d,]+ characters cut")

        /** How long a command took, on run_command's status line: "Exit code 1 (12.3 s)." */
        private val TOOK = Regex("^(Exit code -?\\d+) \\([\\d.]+ s\\)")

        /** [content] without what differs between two runs of the same failure: the time it took, where it was saved. */
        internal fun sameFailure(content: String): String =
            content.replace(TOOK, "$1").replace(SAVED_PATH, "<saved output>").replace(CUT_COUNT, "[… characters cut")

        /** How a repeated-mistake hint starts; [afterStep] reads past it, so a hinted failure still counts as the same failure. */
        const val HINT_PREFIX = "Same mistake again: "

        private fun unhinted(content: String): String =
            if (content.startsWith(HINT_PREFIX)) content.substringAfter("\n\n") else content

        /** The tool a call really reaches: an MCP server's tool by connector and name, call_tool's target by its name. */
        private fun target(call: Part.ToolCall): String {
            val args = runCatching { dev.locus.core.llm.LlmJson.parseToJsonElement(call.argumentsJson) as? kotlinx.serialization.json.JsonObject }.getOrNull()
            val named = args?.str("name")?.takeIf { call.name == dev.locus.core.model.DiscoveryTools.CALL_TOOL }
            val mcp = args?.str("tool")?.let { t -> args.str("connector")?.let { "$it · $t" } }?.takeIf { call.name == "mcp_call" }
            return mcp ?: named ?: call.name
        }

        /**
         * "Same mistake again: `limit` on github · list_issues was refused 2 times in this task. It must be integer; you sent
         * string "x". Change only that field, exactly as the line below says, and don't send these arguments again."
         */
        private fun hintText(tool: String, repeated: List<Pair<String, Int>>, content: String): String {
            val lines = content.lines()
            val each = repeated.joinToString(" ") { (field, n) ->
                val line = lines.firstOrNull { "arguments.$field:" in it || "Argument '$field'" in it }.orEmpty()
                val expected = line.substringAfter("expected ", "").substringBefore(", got", "").takeIf { it.isNotBlank() }
                val sent = line.substringAfter(", got ", "").substringBefore(". Send").takeIf { it.isNotBlank() }
                val fix = line.substringAfter(". Send ", "").takeIf { it.isNotBlank() }
                "`$field` on $tool was refused $n times in this task." +
                    (expected?.let { " It must be $it" + (sent?.let { s -> "; you sent $s" }.orEmpty()) + "." }.orEmpty()) +
                    (fix?.let { " Send $it." }.orEmpty())
            }
            return "$HINT_PREFIX$each Change only what the error names, and don't send these arguments again."
        }
        const val REPEATED_FAILURES = 5

        /** Refused before it ran, by a rule rather than by the user or the reviewer. */
        fun refused(r: Part.ToolResult): Boolean =
            r.decision == ApprovalDecision.POLICY_DENIED ||
                (r.decision == ApprovalDecision.INVALID_INPUT && r.content.startsWith(UNKNOWN_TOOL))

        /** How a call of a tool the chat doesn't have is answered (see [AgentLoop]). */
        const val UNKNOWN_TOOL = "Unknown tool"
    }
}

/**
 * Why [ToolLoopGuard] stopped a run: [count] refused steps or identical failures, the last on [tool].
 * [unattended]: a scheduled or triggered task's run, which nobody was watching.
 */
data class ToolLoop(val kind: Kind, val tool: String, val count: Int, val unattended: Boolean = false) {
    enum class Kind { REFUSED, REPEATED, OUTPUT_LIMIT }

    /**
     * What the chat, the receipt and a task's notification show. In a chat: switch model, or turn tools
     * on in the composer's tools menu. A task nobody watched has no menu to reach for: its instructions
     * or its model are what to change.
     */
    val message: String get() = when (kind) {
        Kind.REFUSED -> if (unattended) {
            "Stopped: the model kept calling tools this task can't use, and they were refused $count times in a row. " +
                "Edit the task so it needs fewer tools, or pick a more capable model for it."
        } else {
            "Stopped: this model kept calling tools it can't use in this chat ($count times in a row). " +
                "Switch to a larger model, or turn tools on in the tools menu."
        }
        Kind.OUTPUT_LIMIT -> if (unattended) {
            "Stopped: the model's reply hit its output limit in the middle of a tool call $count times in a row, so nothing ran. " +
                "Edit the task so it does the work in smaller parts, or pick a model with a larger output limit."
        } else {
            "Stopped: the model's reply hit its output limit in the middle of a tool call $count times in a row, so nothing ran. " +
                "Ask for the work in smaller parts (a big file a section at a time), or switch to a model with a larger output limit."
        }
        Kind.REPEATED -> if (unattended) {
            "Stopped: the model kept failing the same call to $tool ($count times in a row). " +
                "Edit the task, or pick a more capable model for it."
        } else {
            "Stopped: this model repeated the same failing call to $tool $count times. " +
                "Rephrase the request, or switch to a larger model."
        }
    }
}
