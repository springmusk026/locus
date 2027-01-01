package dev.locus.core.agent

import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.DiscoveryTools
import dev.locus.core.model.Part
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolReach
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.defaultPolicy
import dev.locus.core.model.ToolSpec
import kotlinx.serialization.json.JsonObject

/**
 * What a tool returns. [savedTo] is set by a tool that already saved its whole output to a workspace
 * file and returns a shortened copy (run_command): the agent loop then names that file instead of
 * saving its own copy (see [LongOutput]).
 */
/**
 * What a tool returns. [images] are pictures the model sees with [content] (view_image, and mcp_call when
 * the model can see images): private copies Locus wrote once ([dev.locus.core.model.Part.ToolResult.images]);
 * empty for every other tool.
 */
data class ToolResult(
    val content: String,
    val isError: Boolean = false,
    val savedTo: String? = null,
    val images: List<dev.locus.core.model.Part.Attachment> = emptyList(),
    /** What only the user sees ([dev.locus.core.model.Part.ToolResult.extras]); never sent to a model. */
    val extras: List<dev.locus.core.model.ToolExtra> = emptyList(),
) {
    companion object {
        fun error(message: String) = ToolResult(message, isError = true)
    }
}

/**
 * A call that acts on the page open in the agent's browser ([Tool.pageAction]): the page's [host], and
 * whether the call writes text the model chose into it ([carriesText]: typing, filling a form, answering a
 * prompt dialog), as opposed to choosing among what the page offers (a click, an option, a key).
 */
data class PageAction(val host: String, val carriesText: Boolean)

/**
 * The fields an approval card lists for a call ([Tool.preview]): [rows] as label and value, in order.
 * [outward] rows are the ones that reach other people (an event's guests) and are drawn in the caution
 * tone. Shown only on the card in Locus; notifications, voice and Telegram keep the one-line summary, and offer
 * no yes when there is more to the call than that ([answerableOutside]).
 */
data class ApprovalPreview(
    val rows: List<Row>,
    /**
     * A memory write in full, for the card to show in the app's language: which memory, new or replacing
     * which note, and exactly the text that will be saved or forgotten ([rows] say the same in English).
     * Null for every other call. See docs/design/memory-approval.md.
     */
    val memory: MemoryChange? = null,
    /**
     * What a file tool's call would do to the file (write_file, edit_file, multi_edit), worked out the way
     * the tool applies it, without writing anything. Null for every other call. See docs/design/change-tracking.md.
     */
    val diff: FileDiff? = null,
    /**
     * The arguments [rows], [memory] or [diff] say in their own way (a time in words, a file's new text as its change). The
     * tool names them, so that every other argument, one added later too, gets a row of its own ([cardContent]).
     */
    val says: Set<String> = emptySet(),
    /** The rows for what the tool's own list and line leave out ([cardContent] fills it in; a tool doesn't). */
    val rest: List<Row> = emptyList(),
) {
    /** Every row, as a surface without [memory]'s or [diff]'s own view lists them. */
    val allRows: List<Row> get() = rows + rest
    val isEmpty: Boolean get() = allRows.isEmpty() && memory == null && diff == null

    /**
     * [label] and [value] are the English the audit log and a proposal keep; [labelText] and [valueText], when
     * set, say the same as data, for the card to word in the user's language (a proposal read back from the
     * database has none, and shows as stored).
     */
    data class Row(
        val label: String,
        val value: String,
        val outward: Boolean = false,
        val labelText: ApprovalLineText? = null,
        val valueText: ApprovalLineText? = null,
    )
}

/**
 * What a `memory_save` or `memory_forget` call changes, as the approval card shows it
 * ([ApprovalPreview.memory]). [summary] and [content] are exactly what will be written (after the
 * clean-up a tainted run gets), or, for [Kind.FORGET], what is removed.
 */
data class MemoryChange(
    val kind: Kind,
    /** The topic as Library names it (its file name, dashes as spaces). */
    val topic: String,
    /** The memory it changes: null for general memory, else the project's id. */
    val projectId: String? = null,
    /** The project's name, when known; null outside projects or when it can't be read. */
    val projectName: String? = null,
    /** The line for the memory index (every new chat's system prompt). */
    val summary: String = "",
    /** The note in full. */
    val content: String = "",
    /** [Kind.REPLACE]: the index line of the note being replaced. */
    val replacedSummary: String? = null,
    /** A change to "About you", the profile Locus keeps of the user, not to a memory topic (docs/design/learning.md). */
    val profile: Boolean = false,
) {
    enum class Kind { NEW, REPLACE, FORGET }
}

/**
 * The change a write_file, edit_file or multi_edit call would make, for its approval card
 * ([ApprovalPreview.diff]): the unified diff against the file as it is now, or why there is none.
 */
data class FileDiff(
    /** The file as the agent names it. */
    val path: String,
    val state: State,
    /** The unified diff's lines without its `---`/`+++` header, all of them; a card draws the first [MAX_LINES] and opens the rest. */
    val lines: List<String> = emptyList(),
    val added: Int = 0,
    val removed: Int = 0,
    /** [State.NO_MATCH] in a multi_edit: the edit (1-based) that wouldn't apply, of [edits]. */
    val failedEdit: Int? = null,
    val edits: Int = 1,
    /** An edit matched only after ignoring spaces, quotes or a uniform indentation (edit_file's lenient tiers). */
    val loose: Boolean = false,
    /** Hidden characters (text a person can't see) in the lines, left out of [lines] and counted here. */
    val hiddenChars: Int = 0,
) {
    /** Added and removed lines past the first [MAX_LINES] of [lines]. */
    val moreChanged: Int get() = lines.drop(MAX_LINES).count { it.startsWith("+") || it.startsWith("-") }

    /** What [lines] show of the file: each hunk as it was, and as it will be. */
    fun shownTexts(): List<String> {
        val hunks = mutableListOf<MutableList<String>>()
        lines.forEach { if (it.startsWith("@@")) hunks += mutableListOf<String>() else hunks.lastOrNull()?.add(it) }
        return hunks.flatMap { hunk -> listOf('+', '-').map { other -> hunk.filterNot { it.startsWith(other) }.joinToString("\n") { it.drop(1) } } }
    }

    enum class State {
        /** A file that doesn't exist yet: every line is added. */
        NEW_FILE,

        /** A change to an existing text file. */
        CHANGE,

        /** The call would leave every line as it is. */
        NO_CHANGE,

        /** The text to replace isn't in the file once, so the call would fail and change nothing. */
        NO_MATCH,

        /** The file, or what would be written, is binary: no line diff. */
        BINARY,

        /** Too large to compare on the card (over [MAX_COMPARE_CHARS]). */
        TOO_LARGE,

        /** The file can't be read here (missing, a folder, outside the folder, an I/O error). */
        UNREADABLE,
    }

    companion object {
        const val MAX_LINES = 200
        const val MAX_LINE_CHARS = 400
        const val MAX_COMPARE_CHARS = 2_000_000
    }
}

/** Who may approve a call that asks ([Tool.reviewerClearance]). */
enum class ReviewerClearance {
    /** The reviewer may run it (for a forced confirmation, only with "Let it approve outward-facing actions" on). */
    REVIEWER,

    /** The reviewer may run it only when the user turned on "Let it approve outward-facing actions". */
    REVIEWER_IF_OUTWARD_ALLOWED,

    /** Only the user, except in Auto, where the reviewer may: deleting from a connected folder, which leaves a copy in the trash. */
    USER_UNLESS_AUTO,

    /** Only the user: using a saved login. */
    USER_ONLY,
}

/**
 * Raised by tools for expected failures (bad path, file missing); reported to the model, not crashed on. Open, so a
 * caller can tell kinds apart (an SSH machine that refused, rather than one that can't be reached).
 */
open class ToolException(message: String) : Exception(message)

interface Tool {
    val spec: ToolSpec
    val risk: ToolRisk

    /** Policy when the user hasn't chosen one. Usually follows [risk]. */
    val defaultPolicy: ToolPolicy get() = risk.defaultPolicy()

    /**
     * Where this tool's work goes ([ToolReach]); the permission profiles go by it. Follows [risk] unless the tool
     * says otherwise: a read that contacts a server or a machine must say so.
     */
    val reach: ToolReach
        get() = if (risk == ToolRisk.NETWORK) ToolReach.INTERNET else ToolReach.PHONE

    /**
     * Another tool whose setting holds this call too, the stricter of the two: a skill of an MCP server's is got from the
     * server, so it follows the tool that asks servers what they offer. Null: only this tool's own setting counts.
     */
    fun alsoFollows(args: JsonObject): Tool? = null

    /** One line shown to the user when asking for approval and in the activity log. */
    fun describe(args: JsonObject): String

    /**
     * [describe] as data, for the approval card to word in the user's language (docs/design/localization.md):
     * its English is [describe]'s, word for word. Null: the card shows [describe] as it is. The tools that
     * ask before they act define [describe] from it.
     */
    fun describeText(args: JsonObject): ApprovalLineText? = null

    /**
     * [describeText] for the approval itself, where naming what the call acts on takes a look at it (the page's name for
     * the button behind a ref). Called only when the user is asked, after [precheck]; the audit log keeps [describe].
     */
    suspend fun approvalText(args: JsonObject): ApprovalLineText? = describeText(args)

    /** Arguments that may be a secret (a variable's value): the card names them and points to Details instead of printing them. */
    val unprintedArguments: Set<String> get() = emptySet()

    /** Arguments that given as `{}` are the same to this tool as left out, so the card has no "(empty)" for them. */
    val emptyMeansNone: Set<String> get() = emptySet()

    /**
     * A reason this particular call must be confirmed even when the tool is set to Allow (for
     * example a browser click on "Pay now"). Null means the normal policy applies. Deny still wins.
     * The tools that define [mustConfirmText] get it from there.
     */
    suspend fun mustConfirm(args: JsonObject): String? = mustConfirmText(args)?.english

    /**
     * [mustConfirm] as data, for the approval card to word in the user's language (docs/design/localization.md):
     * its English is [mustConfirm]'s, word for word. Null: the card shows [mustConfirm] as it is.
     */
    suspend fun mustConfirmText(args: JsonObject): ApprovalLineText? = null

    /**
     * Whether this call asks the user even when the tool is set to Allow, while a remembered approval
     * ("Always for this folder") may still cover it, as it would under Ask: a write to a folder the user
     * connected from their phone's storage (docs/design/connected-folders.md). Deny still wins. Runs with
     * the call's [dev.locus.core.agent.ChatScope].
     */
    suspend fun asksFirst(args: JsonObject): Boolean = false

    /**
     * Who may clear this call when it asks: whether the AI safety reviewer's "allow" can run it without the
     * user ([ReviewerClearance]). The reviewer is still asked and may block it or add its note to the card.
     * Only an asking call is affected: a call the user set to Allow, or covered by their remembered approval,
     * runs as before. Runs with the call's [ToolCallContext] and [dev.locus.core.agent.ChatScope], as [precheck] does.
     */
    suspend fun reviewerClearance(args: JsonObject): ReviewerClearance = ReviewerClearance.REVIEWER

    /**
     * What the reviewer reads in Auto, where nobody sees a card: what the user would be shown, such as the page's name
     * for the button behind a ref. Runs with the call's [ToolCallContext].
     */
    suspend fun reviewText(args: JsonObject): String = approvalText(args)?.english ?: describe(args)

    /**
     * Why this call would fail, when that is known before it runs (an edit to a file the chat hasn't
     * read), so the user isn't asked to approve a call that can only fail. Null to go ahead. Runs with
     * the call's [ToolCallContext]; [execute] must still check, since things can change while the user decides.
     */
    suspend fun precheck(args: JsonObject): String? = null

    /**
     * [args] with exact, safe type fixes for this tool's schema (`"5"` → 5 for an integer, see
     * [JsonSchemas.coerce]), applied before anything else looks at the call; what was converted is named at
     * the end of the result. Runs with the call's [ToolCallContext]. An MCP call fixes its `arguments`
     * against the server tool's own schema.
     */
    suspend fun coerce(args: JsonObject): Coerced = JsonSchemas.coerce(spec.inputSchema, args)

    /**
     * Whether this call only looks at things, so it may run in read-only (background) mode.
     * Reading a web page counts; clicking, typing, writing or sending does not.
     */
    suspend fun isObservation(args: JsonObject): Boolean = risk == ToolRisk.READ

    /**
     * Where this call sends the user's files off the phone, decided at run time, or null when it stays
     * on the phone. run_command and the Linux service tools return the SSH machine's alias in a project
     * linked to one (docs/design/remote-execution.md). Taint then treats the call as outward, and a
     * Workspace-mode chat refuses it. Runs with the call's [dev.locus.core.agent.ChatScope].
     */
    suspend fun sendsOffPhone(args: JsonObject): String? = null

    /**
     * What this call runs on, for its card's words and to hold a yes to what the card said. Null when that can't be told
     * (the project's machine was removed) or means nothing for the tool. Runs with the call's [dev.locus.core.agent.ChatScope].
     */
    suspend fun runsOn(args: JsonObject): CallMachine? = null

    /**
     * Why the path this call changes isn't the path it names, so a remembered folder approval
     * (docs/design/remembered-approvals.md) can't cover it: it goes through a symbolic link, or
     * resolves somewhere else. Null when the named path is the real one, or the tool takes no path.
     * Runs with the call's [dev.locus.core.agent.ChatScope], so the project's folder is the root.
     */
    suspend fun indirectTarget(args: JsonObject): String? = null

    /**
     * The web page this call acts on, when it clicks, types or answers something on a page already open
     * in the agent's browser; null for every other call. The host comes from the browser's own record of
     * the page (never from the model or the page's text). Taint lets such a call on a host the user named
     * fall back to the tool's own checks ([mustConfirm]); see [Taint.reason] and docs/design/taint.md.
     */
    suspend fun pageAction(args: JsonObject): PageAction? = null

    /**
     * The links this call hands the user to open later (a notification's tap target and the links in its
     * text), as written. They follow the same rules as the address of a URL observation ([Taint.reason],
     * [Taint.disclosureReason]); see docs/design/taint.md, "Notification links". Empty for every other call.
     */
    fun links(args: JsonObject): List<String> = emptyList()

    /**
     * [args] with the [links] that [held] says so for taken out, for a run that can't ask about them: the call still
     * does its job without them (a notification goes out without the link). Null: it can't, and the gate that
     * holds a link back holds the whole call.
     */
    fun withoutLinks(args: JsonObject, held: (String) -> Boolean): JsonObject? = null

    /**
     * A "don't ask again" scope this tool works out from more than its arguments, when
     * [ApprovalScopes.derive] has none: the calendar tools' "this calendar", read from Settings → Phone
     * (docs/design/phone-integrations.md), and a connector call with exactly these values. Null: nothing beyond [ApprovalScopes] can be remembered.
     */
    suspend fun rememberScope(args: JsonObject): ApprovalScope? = null

    /**
     * What the approval card shows, field by field, beside the one-line [describe]: exactly what a call
     * writes (an event's title, time, guests and notes) or the item it deletes. Called only when the user
     * is asked, after [precheck]. Null: the line and the arguments under Details are enough.
     */
    suspend fun preview(args: JsonObject): ApprovalPreview? = null

    /**
     * After this tool runs successfully the turn ends without another model request; the user's next
     * message continues it (for example a proposed plan waiting for approval).
     */
    val endsTurn: Boolean get() = false

    /**
     * This tool must run on its own, never alongside other calls of the same turn, even when it only
     * looks: it drives something shared one step at a time (the browser), waits for the user
     * (ask_user), or updates state that later calls of the turn read (the checklist). Calls that only
     * look and aren't this run together; see AgentLoop's executeAll.
     */
    val runsAlone: Boolean get() = false

    /**
     * This tool keeps its own output short and lets the agent ask for more (read_file's start_line and
     * max_lines, the browser's page diffs), so the agent loop doesn't save its long results to a file.
     * They are still capped at [AgentConfig.maxResultChars].
     */
    val pagesOwnOutput: Boolean get() = false

    suspend fun execute(args: JsonObject): ToolResult
}

class ToolRegistry(
    tools: List<Tool>,
    /** Tools that run but aren't declared up front: the model finds them with find_tools (see [ToolDiscovery]). */
    private val deferred: Set<String> = emptySet(),
    /** Tools found and run through discovery that aren't in the registry (MCP servers'); null for none. */
    val discoverable: DiscoverableTools? = null,
    /**
     * The chat was created with strict tool definitions ([DiscoveryTools.strict]): every spec it sends carries
     * [ToolSpec.strict], and adapters use the provider's strict mode where a schema fits. Fixed per chat.
     */
    val strict: Boolean = false,
) {
    private val byName = tools.associateBy { it.spec.name }

    init {
        require(byName.size == tools.size) { "Duplicate tool names" }
    }

    val all: List<Tool> = tools.sortedBy { it.spec.name }

    /**
     * The tools declared to the model. Every one of them, always, even ones the user has set to Deny:
     * changing the declared tool set mid-conversation would break the provider's cached and signed
     * prefix. A denied tool simply refuses to run. With discovery, the deferred tools are left out
     * (for the chat's whole life) and reached through find_tools and call_tool.
     */
    val specs: List<ToolSpec> = all.filter { it.spec.name !in deferred }.map { marked(it.spec) }

    /** The tools this chat can run but doesn't declare up front (see [deferring]). Empty without discovery. */
    val deferredSpecs: List<ToolSpec> = all.filter { it.spec.name in deferred }.map { marked(it.spec) }

    private fun marked(spec: ToolSpec) = if (strict) spec.copy(strict = true) else spec

    /**
     * What a request sends as [dev.locus.core.llm.ChatRequest.deferredTools]: the deferred tools, plus the
     * MCP servers' tools Locus has already listed ([DiscoverableTools.cached]), for adapters with
     * provider-native tool search. Never touches the network. Empty without discovery.
     */
    fun requestDeferred(): List<ToolSpec> {
        if (!discovers) return emptyList()
        val extra = discoverable?.cached().orEmpty().filter { it.name !in byName }.distinctBy { it.name }.sortedBy { it.name }.map(::marked)
        return deferredSpecs + extra
    }

    /** Whether this chat finds tools on demand (declares find_tools and call_tool). */
    val discovers: Boolean get() = deferred.isNotEmpty()

    operator fun get(name: String): Tool? = byName[name]

    /**
     * This registry without the tools named in [names], for a chat that left them out when it was
     * created (see [dev.locus.core.agent.integrations.McpFirst]). The chat declares this list for its
     * whole life, so its cached prefix stays stable.
     */
    fun without(names: Set<String>): ToolRegistry =
        if (names.none { it in byName }) this else ToolRegistry(all.filter { it.spec.name !in names }, deferred - names, discoverable, strict)

    /**
     * This registry for a chat with tool discovery: [core] declared, everything else deferred, plus
     * find_tools and call_tool. [extras] adds tools found and run through discovery only (MCP servers').
     */
    fun deferring(core: Set<String>, extras: DiscoverableTools?, strict: Boolean = false): ToolRegistry {
        val base = all.filter { it.spec.name != DiscoveryTools.FIND_TOOLS && it.spec.name != DiscoveryTools.CALL_TOOL }
        val later = base.filter { it.spec.name !in core }
        return ToolRegistry(base + FindTools(later.map { it.spec }, extras) + CallTool(), later.map { it.spec.name }.toSet(), extras, strict)
    }

    /**
     * What [call] really runs. A call_tool is replaced by the call of the tool it names (same id), so
     * every check after this sees that tool and its arguments exactly as if the model had called it;
     * an MCP server's tool becomes the `mcp_call` that runs it. Any other call is returned as it is.
     */
    fun resolve(call: Part.ToolCall): ResolvedCall {
        if (call.name != DiscoveryTools.CALL_TOOL) {
            // An MCP server's tool called directly by its own name (after a provider's server-side search)
            // runs as the mcp_call it maps to, exactly as through call_tool.
            if (byName[call.name] == null && discoverable != null) {
                val args = runCatching { dev.locus.core.llm.LlmJson.parseToJsonElement(call.argumentsJson) as JsonObject }.getOrNull()
                if (args != null && dev.locus.core.llm.INVALID_INPUT_KEY !in args) {
                    discoverable.route(call.name, args)?.let { (tool, routed) ->
                        if (byName[tool] != null) return ResolvedCall(call, Part.ToolCall(call.id, tool, routed.toString()))
                    }
                }
            }
            return ResolvedCall(call, call)
        }
        fun fail(message: String) = ResolvedCall(call, call, message)
        val args = runCatching { dev.locus.core.llm.LlmJson.parseToJsonElement(call.argumentsJson) as JsonObject }.getOrNull()
            ?: return fail("call_tool's arguments weren't valid JSON. Send {\"name\": \"<tool>\", \"arguments\": {…}}.")
        val (name, arguments) = callToolTarget(args)
        if (name == null) return fail("Missing `name`: say which tool to run, as find_tools showed it.")
        if (arguments == null) return fail("`arguments` must be a JSON object with the tool's arguments.")
        if (name == DiscoveryTools.CALL_TOOL || name == DiscoveryTools.FIND_TOOLS) {
            return fail("call_tool runs other tools; call $name directly.")
        }
        discoverable?.route(name, arguments)?.let { (tool, routed) ->
            if (byName[tool] == null) return fail("Unknown tool '$name'.")
            return ResolvedCall(call, Part.ToolCall(call.id, tool, routed.toString()))
        }
        if (byName[name] == null) return fail("Unknown tool '$name'. Use find_tools to search for one, and copy its exact name.")
        return ResolvedCall(call, Part.ToolCall(call.id, name, arguments.toString()))
    }
}
