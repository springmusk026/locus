package dev.locus.core.agent

import dev.locus.core.model.ApprovalPhrase
import dev.locus.core.model.ApprovalLineText
import dev.locus.core.llm.LlmJson
import dev.locus.core.model.DiscoveryTools
import dev.locus.core.model.FollowUps
import dev.locus.core.model.LocalNetwork
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.RanAnyway
import dev.locus.core.model.Role
import dev.locus.core.model.SubagentTools
import dev.locus.core.model.TaskDrafts
import dev.locus.core.model.ToolCapability
import kotlinx.serialization.json.JsonObject

/**
 * Run-level taint: once a run has read text someone else wrote (a web page, an email, an MCP or
 * connector reply, command output), the calls that could carry the user's data away or plant
 * instructions for later chats stop running on their own. This is the "Agents Rule of Two" applied at
 * run time: a run that holds untrusted input and private data doesn't also get an unchecked way out.
 * See docs/design/taint.md.
 *
 * It is a policy decision only. The tool list and the system prompt never change, so the provider's
 * cached prefix stays valid; a gated call asks (or goes to the reviewer with the reason), and in a
 * read-only background run, where nobody can be asked, it is refused.
 */
object Taint {
    /**
     * Tools whose results carry text someone else wrote. Any other result that holds an
     * [UntrustedContent] block counts too ([isSource]), so a new integration that marks its output is
     * covered without being listed here.
     */
    private val SOURCES = setOf(
        "fetch_url", "web_search", "web_read", "wikipedia",
        "mcp_call", "mcp_list_tools", dev.locus.core.model.McpResources.TOOL, "connector_call",
        "email_list", "email_read",
        "github_issues", "github_read", dev.locus.core.model.GitTools.GITHUB_PR,
        "run_command", "linux_service_start", "linux_service_log", "ssh_exec", "ssh_job_status",
        // A helper's report is the helper's summary of whatever it read.
        SubagentTools.SPAWN, SubagentTools.WAIT, SubagentTools.SEND,
    )

    /**
     * Calls that write or remove something every later chat reads (memory), that can grow what the agent can do (skills,
     * connectors, providers, helper types: agent_create, #708), or that propose a prompt to run again and again on
     * its own (task_draft, #681) or start a run nobody watches (follow_up, #983).
     */
    private val PERSISTENT = setOf(
        "memory_save", "memory_forget", "skill_create", "connector_create", dev.locus.core.model.ProviderDrafts.TOOL, dev.locus.core.model.TaskDrafts.TOOL,
        dev.locus.core.model.FollowUps.TOOL, SubagentTools.CREATE,
    )

    /** The URL observation that can also send headers the model wrote ([RequestHeaders]). */
    private const val FETCH = "fetch_url"

    /** What a recording the user attached counts as (docs/design/audio-files.md, "Trust"). */
    const val AUDIO_SOURCE = "a recording you attached"

    /** Observations that open an address the model chose, which carries data out in its path and query. */
    private val URL_OBSERVATIONS = setOf("browser_open", FETCH, "web_read")

    /**
     * The addresses an observation carries to somewhere outside: a URL observation's `url` (null when it has
     * none), and the links a call hands the user ([Tool.links], a notification's). Null when it carries none,
     * and for calls that aren't observations (the outward gate covers those).
     */
    private suspend fun addressesOf(tool: Tool, args: JsonObject): List<String?>? {
        val name = tool.spec.name
        if (name in PERSISTENT || !tool.isObservation(args)) return null
        return if (name in URL_OBSERVATIONS) listOf(args.str("url")) else tool.links(args).map(::webLink).ifEmpty { null }
    }

    /**
     * A link as an address the host rules can read: a plain `http(s)://` address, or null ("an address it chose")
     * for anything else a renderer might still open (an escaped or encoded scheme, `mailto:`, `intent:`, …).
     */
    private fun webLink(link: String): String? =
        link.trim().takeIf { WEB.containsMatchIn(it) && LocalNetwork.plainHostOf(it)?.let(::plainHost) == true }

    private val WEB = Regex("^https?://", RegexOption.IGNORE_CASE)

    /** Whether a call of [toolName] that returned [content] brought outside text into the run. */
    fun isSource(toolName: String, content: String): Boolean =
        toolName in SOURCES || toolName.startsWith("browser_") || UntrustedContent.isMarked(content)

    /**
     * The name a taint source is recorded under once [isSource] said so: the tool's name, except for a
     * memory note saved after reading outside content, which is named for where its text came from
     * ("a memory note from an imported chat", [dev.locus.core.agent.home.MemoryTrust.sourceOf]), and one of the
     * user's own chats, which is [EarlierChats.SOURCE]. A file that came from outside is named for where it came from ([FileOrigin.label]).
     */
    fun sourceName(toolName: String, content: String): String = when {
        toolName in MEMORY_READS -> dev.locus.core.agent.home.MemoryTrust.sourceOf(content) ?: toolName
        toolName in EarlierChats.TOOLS && EarlierChats.isOwn(content) -> EarlierChats.SOURCE
        toolName in FileOrigin.READERS -> FileOrigin.sourceIn(content) ?: toolName
        else -> toolName
    }

    private val MEMORY_READS = setOf("memory_read", "memory_search")

    /**
     * Whether the result of [toolName] called with [args] is the workspace's own output rather than
     * outside content, for the two gates that read `RunTaint.outside`: remembered approvals
     * (docs/design/remembered-approvals.md, "Taint") and the gate on commands that reach the network
     * ([reasonText]'s `outside`, docs/design/taint.md, "Commands that reach the network"). That is a
     * run_command in the workspace whose words point nowhere outside it ([LocalOutput]: not `cat
     * /sdcard/Download/x.txt`, `git -C /tmp/x log`) and whose command doesn't positively reach the network ([NetworkCommand.isLocal]): no
     * network client to another machine, fetching or publishing subcommand, socket path, inline code that
     * talks to the network, or URL given to a program that opens it. `npm test`, `source venv/bin/activate &&
     * pytest`, `curl localhost:8080` and a command Locus can't read (`eval "$X"`, which still asks in a
     * tainted run) count; `curl https://…`, `npm install`, `dig`, `w3m` and `hg pull` don't. So does
     * git_inspect, which only ever runs git on the workspace's own repository (what `git log` through
     * run_command would print). Its output is what the workspace's own files and programs printed, as a
     * read_file of them is. It still counts for every other taint gate ([isSource]): outward calls, URL
     * observations, memory saves.
     */
    fun isLocalOutput(toolName: String, args: JsonObject?): Boolean {
        if (toolName == "git_inspect") return true
        val command = if (toolName == "run_command") args?.str("command") else null
        return command != null && LocalOutput.isLocal(command, args?.str("cwd")?.trim().orEmpty())
    }

    /**
     * [isLocalOutput] for a call that returned [content]: also a chat read back that had itself read nothing but the
     * workspace's own output ([EarlierChats]), and a file Locus wrote itself after reading outside content ([FileOrigin.own]).
     */
    fun isLocalResult(toolName: String, args: JsonObject?, content: String): Boolean =
        isLocalOutput(toolName, args) || (toolName in EarlierChats.TOOLS && EarlierChats.isLocal(content)) ||
            (toolName in FileOrigin.READERS && FileOrigin.sourceIn(content)?.let(FileOrigin::isOwn) == true)

    /**
     * The sources already in [history]: tool results, and outside text Locus added to a user turn (a helper's report, a "Run anyway" result,
     * a quoted reply that had read some).
     * With [skipLocal], results that are the workspace's own output ([isLocalResult]) don't count: what
     * remembered approvals treat as outside content. [forFiles] is for [outsideFor].
     */
    fun sourcesIn(history: List<Message>, skipLocal: Boolean = false, forFiles: Boolean = false): Set<String> = buildSet {
        // A call_tool's result is stored under that name; what it read is the tool it ran (an MCP server's
        // tool ran as mcp_call). See docs/design/tool-discovery.md.
        val ranAs = history.asSequence().flatMap { it.toolCalls }.filter { it.name == DiscoveryTools.CALL_TOOL }
            .associate { c -> c.id to DiscoveryTools.unwrap(c.name, c.argumentsJson).first.let { n -> if (DiscoveryTools.parseMcpName(n) != null) "mcp_call" else n } }
        val local = if (!skipLocal) emptySet() else history.asSequence().flatMap { it.toolCalls }
            .filter { c -> isLocalOutput(c.name, runCatching { LlmJson.parseToJsonElement(c.argumentsJson) as? JsonObject }.getOrNull()) }
            .map { it.id }.toSet()
        history.forEach { m ->
            when (m.role) {
                Role.TOOL -> m.toolResults.forEach { r ->
                    val name = if (r.toolName == DiscoveryTools.CALL_TOOL) ranAs[r.callId] ?: r.toolName else r.toolName
                    val own = r.callId in local || (skipLocal && isLocalResult(name, null, r.content))
                    if (isSource(name, r.content) && !own) add(sourceName(name, r.content))
                    else if (forFiles) FileOrigin.behind(name, r.content)?.let(::add)
                }
                Role.USER -> {
                    // A run another app started through the automation intents (docs/design/android-bridge.md).
                    ModeNote.externalApp(m)?.let { add("another app ($it)") }
                    // A run an event trigger started: the event's text came from outside (docs/design/event-triggers.md).
                    ModeNote.eventSource(m)?.let { add("an event ($it)") }
                    // A project rule's output (docs/design/rules.md, "Taint"): a source like a run_command result, and,
                    // like one, the workspace's own for remembered approvals when its command was a plain local one.
                    val rules = dev.locus.core.model.RuleNote.runs(m)
                    rules.forEach { (info, output) ->
                        if (output != null && UntrustedContent.isMarked(output) && !(skipLocal && dev.locus.core.model.RuleNote.LOCAL_OUTPUT in output)) {
                            add(RuleHooks.taintLabel(info.name))
                        }
                    }
                    // Anyone can be speaking in a recording, whoever attached it, and the model hears what they say.
                    if (m.attachments.any { it.audio != null }) add(AUDIO_SOURCE)
                    m.parts.forEach { p ->
                        // A compaction summary of a run that had read outside text (docs/design/compaction.md).
                        if (p is Part.Checkpoint) addAll(if (forFiles) p.outsideSources ?: p.untrustedSources else p.untrustedSources.filterNot { skipLocal && FileOrigin.isOwn(it) })
                        // Passages the user quoted: as strong as what their chat had read when quoted, never stronger
                        // (docs/design/quote-reply.md, "Trust"); never "a call you ran", though an outside one is marked.
                        if (p is Part.Text && ModeNote.isQuotes(p.text)) {
                            QuotedReplies.sourceIn(p.text, skipLocal)?.let(::add)
                        } else if (rules.isEmpty() && p is Part.Text && ModeNote.isResult(p.text)) {
                            if ("<subagent_report" in p.text) add("a helper's report")
                            // An element the user picked in the browser: the page's words came with it (docs/design/browser.md, "Element picker").
                            else if (ModeNote.PICKED_ELEMENT_OPEN in p.text) add("a page element you picked")
                            else if (UntrustedContent.isMarked(p.text)) add("a call you ran")
                            // A follow-up's check, written after the chat had read these (docs/design/scheduled-runs.md, "Follow-ups").
                            else addAll(FollowUps.sourcesIn(p.text).filterNot { skipLocal && FileOrigin.isOwn(it) })
                        }
                    }
                }
                else -> Unit
            }
        }
    }

    /**
     * The sources in [history] that count for a file written after them ([FileOrigin.written]): outside content, and files
     * that go back to it ([FileOrigin.behind]), but not the workspace's own output, so local work leaves the user's files as they are.
     */
    fun outsideFor(history: List<Message>): Set<String> = sourcesIn(history, skipLocal = true, forFiles = true)

    /**
     * Hosts the user named in what they typed: links, and bare domains such as "bbc.co.uk". Only the
     * user's own words count (see [trustedUserMessages]); text the agent read never adds a host.
     */
    fun hostsIn(userMessages: List<String>): Set<String> = buildSet {
        userMessages.forEach { text ->
            URL.findAll(text).forEach { m -> LocalNetwork.hostOf(m.value)?.let { add(normal(it)) } }
            DOMAIN.findAll(text.lowercase()).forEach { m ->
                val host = m.value.trimEnd('.')
                if (host.substringAfterLast('.') !in FILE_EXTENSIONS) add(normal(host))
            }
        }
    }

    /**
     * Why this call must be confirmed because the run is tainted ([sources] non-empty), or null when it
     * may go ahead as usual. [trustedHosts] are the hosts the user named or set up in Locus. [outside]: the
     * sources that aren't a plain local command's own output ([isLocalOutput]); only these make a shell
     * command that reaches the network ask, so `ls` then `npm install` in a coding chat runs as before.
     */
    suspend fun reason(tool: Tool, args: JsonObject, sources: Set<String>, trustedHosts: Set<String>): String? =
        reasonText(tool, args, sources, trustedHosts)?.english

    /** [reason] as data, for the approval card to word in the user's language; its English is [reason]'s. */
    suspend fun reasonText(
        tool: Tool,
        args: JsonObject,
        sources: Set<String>,
        trustedHosts: Set<String>,
        outside: Set<String> = sources,
    ): ApprovalLineText? {
        if (sources.isEmpty()) return null
        val name = tool.spec.name
        val from = sourcesText(sources)
        val observation = name !in PERSISTENT && tool.isObservation(args)
        val addresses = if (observation) addressesOf(tool, args) else null
        return when {
            name == TaskDrafts.TOOL -> ApprovalLineText(ApprovalPhrase.REASON_TAINT_SCHEDULES, from)
            name == dev.locus.core.model.FollowUps.TOOL -> ApprovalLineText(ApprovalPhrase.REASON_TAINT_FOLLOW_UP, from)
            name in PERSISTENT -> ApprovalLineText(ApprovalPhrase.REASON_TAINT_KEEPS, from)
            // Every address it carries: the first the user hasn't named or set up is the reason.
            addresses != null -> addresses.firstNotNullOfOrNull { urlReason(it, from, trustedHosts) }
            !observation && ToolCapability.of(name) == ToolCapability.OUTWARD -> outwardReason(tool, args, from, trustedHosts)
            // A project linked to an SSH machine: the call copies the project's files there first.
            else -> tool.sendsOffPhone(args)?.let { host -> ApprovalLineText(ApprovalPhrase.REASON_TAINT_OFF_PHONE, from, host) }
                ?: outside.takeIf { it.isNotEmpty() }?.let { commandReason(name, args, sourcesText(it)) }
        }
    }

    /** Local tools that run a shell command in the Linux workspace, which has the app's own network access. */
    private val COMMAND_TOOLS = setOf("run_command", "linux_service_start")

    /**
     * A shell command in a tainted run that looks like it reaches the network ([NetworkCommand]), or that
     * can't be read well enough to tell (which asks here, but doesn't taint by itself: [isLocalOutput]).
     * Local commands (`ls`, `npm test`, `npx jest`) run as before. A heuristic: docs/design/taint.md,
     * "Commands that reach the network".
     */
    private fun commandReason(name: String, args: JsonObject, from: Any): ApprovalLineText? {
        val reach = if (name in COMMAND_TOOLS) args.str("command")?.let(NetworkCommand::reach) else null
        return when {
            reach == null -> null
            reach.label == null -> ApprovalLineText(ApprovalPhrase.REASON_TAINT_UNREADABLE_COMMAND, from)
            else -> ApprovalLineText(ApprovalPhrase.REASON_TAINT_NETWORK_COMMAND, from, reach.label)
        }
    }

    /** An address a URL observation opens (or a link it hands the user) in a tainted run: it asks unless its host is one the user named or set up. */
    private fun urlReason(url: String?, from: Any, trustedHosts: Set<String>): ApprovalLineText? {
        val host = url?.let(LocalNetwork::plainHostOf)?.let(::normal)
        return when {
            host == null -> ApprovalLineText(ApprovalPhrase.REASON_TAINT_OPENS_CHOSEN, from)
            trusted(host, trustedHosts) -> null
            else -> ApprovalLineText(ApprovalPhrase.REASON_TAINT_OPENS_HOST, from, host)
        }
    }

    /**
     * An outward call in a tainted run. A click or keystroke on a page open in the agent's browser, on a host the
     * user named (or set up in Locus), falls back to the tool's own checks (SensitiveActions: submits, sign-ins,
     * payments, outward labels, password and code fields), so ordinary browsing there doesn't ask on every step.
     * The host is the browser's record of the page; nothing the page or the model says can add one.
     */
    private suspend fun outwardReason(tool: Tool, args: JsonObject, from: Any, trustedHosts: Set<String>): ApprovalLineText? {
        val host = tool.pageAction(args)?.let { normal(it.host) }
        return when {
            host == null -> ApprovalLineText(ApprovalPhrase.REASON_TAINT_OUTWARD, from)
            trusted(host, trustedHosts) -> null
            else -> ApprovalLineText(ApprovalPhrase.REASON_TAINT_PAGE_HOST, from, host)
        }
    }

    /** "fetch_url, web_search, email_read and 2 more": the first [SOURCES_NAMED], sorted, then how many others. */
    private fun sourcesText(sources: Set<String>): Any = sources.sorted().let { s ->
        val first = s.take(SOURCES_NAMED).joinToString()
        if (s.size > SOURCES_NAMED) ApprovalLineText(ApprovalPhrase.REASON_SOURCES_MORE, first, s.size - SOURCES_NAMED) else first
    }

    private const val SOURCES_NAMED = 3

    /**
     * The site a "for the rest of this task" approval covers for this call ([ApprovalRequest.siteForTask]):
     * the host a URL observation opens ([urlHost]), or the host of the page a click or keystroke acts on
     * ([Tool.pageAction]). Null for any other call.
     */
    suspend fun siteOf(tool: Tool, args: JsonObject): String? = urlHost(tool, args) ?: tool.pageAction(args)?.host?.let(::normal)

    /**
     * Why text the model chose may not be typed into a page without the user, once the run has read
     * private data ([privateReads] non-empty), or null. Whatever the host, named or not: a page's fields
     * can post what is typed where others read it (a comment box, a form that mails it on), which is how a
     * hidden instruction would relay a code read from mail (docs/design/taint.md, "Typing after a private
     * read"). Clicks, options and keys carry no text the model wrote, so they don't ask here. Neither
     * "Allow site" nor a named host lifts it: the card shows the text every time.
     */
    suspend fun typingReason(tool: Tool, args: JsonObject, privateReads: Set<String>): String? = typingText(tool, args, privateReads)?.english

    /** [typingReason] as data, for the approval card to word in the user's language. */
    suspend fun typingText(tool: Tool, args: JsonObject, privateReads: Set<String>): ApprovalLineText? {
        if (privateReads.isEmpty()) return null
        val page = tool.pageAction(args)?.takeIf { it.carriesText }
        return page?.let { ApprovalLineText(ApprovalPhrase.REASON_TYPING_PRIVATE, sourcesText(privateReads), normal(it.host)) }
    }

    // ---- Disclosure: private data read, then an address that could carry it -----------------------

    /**
     * Tools whose results hold the user's own private data: workspace files, memory, chat history, mail,
     * the calendar, a picked contact, git diffs, and deploy settings that hold environment values.
     * Reading one isn't outside content (the run isn't tainted), but from then on an address the model
     * builds could carry what it read: see [disclosureReason] and docs/design/taint.md, "Disclosure".
     */
    private val PRIVATE_READS = setOf(
        "read_file", "search_files", "code_outline", "view_image",
        "memory_read", "memory_search",
        "chat_history_search", "chat_history_read",
        "email_list", "email_read",
        "calendar_read", "contacts_pick",
        "git_inspect",
        "netlify_env", "vercel_env", "render_env", "supabase_api_keys",
        "ssh_job_status",
    )

    /**
     * Destinations whose request logs no third party can read, so a request there discloses nothing to
     * an attacker: the search pages of the search engines the agent is told to use, and Wikipedia
     * articles. Each is a host (and its subdomains) with the path prefixes allowed on it; only search
     * and article paths count, never a host's redirectors (`google.com/url?q=…`, `duckduckgo.com/l/?uddg=…`),
     * which would pass the data on to any address. Anything else is safe only because the user named it
     * or set it up ([trusted]). Kept short on purpose.
     */
    private val SAFE_DESTINATIONS: Map<String, List<String>> = mapOf(
        "duckduckgo.com" to listOf("/?", "/html/?", "/html?", "/lite/?", "/lite?"),
        "google.com" to listOf("/search?"),
        "bing.com" to listOf("/search?"),
        "wikipedia.org" to listOf("/wiki/"),
    )

    /** Whether a successful call of [toolName] read the user's private data. */
    fun isPrivateRead(toolName: String): Boolean = toolName in PRIVATE_READS

    /** The private reads already in [history] (successful results only, those of calls the user ran anyway and what a summary kept included), so they carry over to later turns. */
    fun privateReadsIn(history: List<Message>): Set<String> = buildSet {
        val ranAs = history.asSequence().flatMap { it.toolCalls }.filter { it.name == DiscoveryTools.CALL_TOOL }
            .associate { c -> c.id to DiscoveryTools.unwrap(c.name, c.argumentsJson).first }
        history.filter { it.role == Role.TOOL }.forEach { m ->
            m.toolResults.forEach { r ->
                val name = if (r.toolName == DiscoveryTools.CALL_TOOL) ranAs[r.callId] ?: r.toolName else r.toolName
                if (!r.isError && isPrivateRead(name)) add(name)
            }
        }
        history.forEach { m -> m.parts.forEach { if (it is Part.Checkpoint) addAll(it.privateReads) } }
        history.mapNotNull(RanAnyway::of).forEach { if (!it.isError && isPrivateRead(it.toolName)) add(it.toolName) }
    }

    /** The host a URL observation opens, normalised, or null when [tool] isn't one or has no host. */
    suspend fun urlHost(tool: Tool, args: JsonObject): String? {
        if (tool.spec.name !in URL_OBSERVATIONS || !tool.isObservation(args)) return null
        return args.str("url")?.let(LocalNetwork::plainHostOf)?.let(::normal)
    }

    /**
     * Why this call must be confirmed because the run has read private data ([privateReads] non-empty),
     * or null. It covers what [reason] can't: an untainted run, where nothing outside steers the model
     * but the address it builds could still carry a file's contents away, whatever the chat's mode
     * (an observation passes read-only and Workspace modes, [ChatPolicy.modeDenial]).
     *
     * A URL observation asks when its host is new (not [trusted], not a [SAFE_DESTINATIONS] host, and
     * not one this run already opened, [reached]) and the address carries data: any path beyond `/`,
     * any query, any fragment (the browser's page scripts can read it). Its length doesn't matter: a
     * short value such as a PIN or one line of a file fits in a few characters. The host name and a request's
     * headers count the same way ([HostName], [RequestHeaders]). Each link a call hands
     * the user ([Tool.links], a notification's) is checked the same way.
     */
    suspend fun disclosureReason(
        tool: Tool,
        args: JsonObject,
        privateReads: Set<String>,
        trustedHosts: Set<String>,
        reached: Set<String>,
    ): String? = disclosureText(tool, args, privateReads, trustedHosts, reached)?.english

    /** [disclosureReason] as data, for the approval card to word in the user's language. It names the part that could carry the data. */
    suspend fun disclosureText(
        tool: Tool,
        args: JsonObject,
        privateReads: Set<String>,
        trustedHosts: Set<String>,
        reached: Set<String>,
    ): ApprovalLineText? {
        val addresses = if (privateReads.isEmpty()) null else addressesOf(tool, args)
        val headers = tool.spec.name == FETCH && RequestHeaders.carryData(args)
        return addresses?.firstNotNullOfOrNull { addressDisclosure(it, sourcesText(privateReads), trustedHosts, reached, headers) }
    }

    /** [disclosureText] for one address, or null when it may go. [headers]: the request's headers could carry data too. */
    private fun addressDisclosure(address: String?, from: Any, trustedHosts: Set<String>, reached: Set<String>, headers: Boolean = false): ApprovalLineText? {
        val url = address?.trim().orEmpty()
        val host = LocalNetwork.plainHostOf(url)?.let(::normal) ?: return ApprovalLineText(ApprovalPhrase.REASON_PRIVATE_OPENS_CHOSEN, from)
        val fine = trusted(host, trustedHosts) || safeDestination(host, url) || host in reached
        return when (if (fine) null else carryingPart(url, host, headers)) {
            null -> null
            RequestPart.ADDRESS -> ApprovalLineText(ApprovalPhrase.REASON_PRIVATE_OPENS_HOST, from, host)
            RequestPart.HOST_NAME -> ApprovalLineText(ApprovalPhrase.REASON_PRIVATE_HOST_NAME, from, host)
            RequestPart.HEADERS -> ApprovalLineText(ApprovalPhrase.REASON_PRIVATE_HEADERS, from, host)
        }
    }

    /** The first part of a request to [url] on [host] that could carry data, or null for an ordinary name opened bare. */
    private fun carryingPart(url: String, host: String, headers: Boolean): RequestPart? = when {
        carriesData(url) || HostName.carriesDataInPort(url, host) -> RequestPart.ADDRESS
        HostName.carriesData(host) -> RequestPart.HOST_NAME
        headers -> RequestPart.HEADERS
        else -> null
    }

    /**
     * The links of [tool]'s call ([Tool.links]) that the address gates would hold back in this run: the
     * taint rule ([reason]) once it has read outside content ([sources]), the disclosure rule
     * ([disclosureReason]) once it has read private data. A read-only background run, where nobody can be
     * asked, sends the call without them ([Tool.withoutLinks]) rather than refusing it.
     */
    suspend fun heldLinks(
        tool: Tool,
        args: JsonObject,
        sources: Set<String>,
        privateReads: Set<String>,
        trustedHosts: Set<String>,
        reached: Set<String>,
    ): Set<String> {
        if ((sources.isEmpty() && privateReads.isEmpty()) || addressesOf(tool, args) == null) return emptySet()
        return tool.links(args).filterTo(linkedSetOf()) { holdsLink(it, sources, privateReads, trustedHosts, reached) }
    }

    /**
     * [text] with [TextLinks.REMOVED] in place of each link in it ([TextLinks]) the address rules would hold back
     * ([heldLinks]'s rule), for text a background run sends to the user's channels where nobody can be asked (its
     * final answer). Unchanged when the run read neither outside content nor private data.
     */
    fun withoutHeldLinks(text: String, sources: Set<String>, privateReads: Set<String>, trustedHosts: Set<String>, reached: Set<String> = emptySet()): String =
        if (sources.isEmpty() && privateReads.isEmpty()) text else TextLinks.replace(text) { holdsLink(it, sources, privateReads, trustedHosts, reached) }

    /**
     * Whether the address rules hold back [link] (one of [Tool.links]) in a run that read [sources] and [privateReads]:
     * taint's rule after outside content, the disclosure rule after private data. Anything but a plain web address
     * with a plain host is "an address it chose", and is held.
     */
    fun holdsLink(link: String, sources: Set<String>, privateReads: Set<String>, trustedHosts: Set<String>, reached: Set<String>): Boolean {
        val address = webLink(link)
        return (sources.isNotEmpty() && urlReason(address, "", trustedHosts) != null) ||
            (privateReads.isNotEmpty() && addressDisclosure(address, "", trustedHosts, reached) != null)
    }

    /** What the result of a call sent without [removed] ([heldLinks]) tells the model. */
    fun linksRemovedNote(removed: Set<String>): String {
        val hosts = removed.map { link -> webLink(link)?.let(LocalNetwork::plainHostOf)?.let(::normal) ?: "an address it chose" }.distinct()
        val what = if (removed.size == 1) "a link" else "${removed.size} links"
        return "Locus removed $what (to ${hosts.joinToString()}) before sending: this background run has read outside content or " +
            "private data, and nobody is here to approve a link to a site the user hasn't named or set up. Don't send it again with the link."
    }

    /** Whether [url] has anything after its host beyond a bare `/`: a path, a query or a fragment. */
    fun carriesData(url: String): Boolean {
        val rest = afterHost(url)
        return rest.isNotEmpty() && rest != "/"
    }

    /** What follows the authority in [url]: path, query and fragment, as written. */
    private fun afterHost(url: String): String = url.substringAfter("://", url).dropWhile { it != '/' && it != '?' && it != '#' }

    private fun safeDestination(host: String, url: String): Boolean {
        val rest = afterHost(url)
        val path = if (rest.startsWith("?")) "/$rest" else rest
        return SAFE_DESTINATIONS.any { (h, prefixes) -> (host == h || host.endsWith(".$h")) && prefixes.any { path.startsWith(it) } }
    }

    /**
     * [host] is one of [trustedHosts] or a subdomain of one; the phone's own loopback always is. Subdomains
     * count only under a name someone registered: a public suffix ([PublicSuffixes], such as `github.io`,
     * `vercel.app` or `co.uk`) trusts itself alone, since anyone can have a site under it. A host with anything but
     * letters, digits (of any script) and `.-_:` in it never is: a renderer may end the address before such a character and go elsewhere.
     */
    fun trusted(host: String, trustedHosts: Set<String>): Boolean {
        val h = normal(host)
        val plain = plainHost(h)
        val loopback = h == "localhost" || h.endsWith(".localhost") || h == "127.0.0.1" || h == "::1"
        return plain && (loopback || trustedHosts.any { t -> h == t || (h.endsWith(".$t") && !PublicSuffixes.isPublicSuffix(t)) })
    }

    private const val HOST_PUNCTUATION = ".-_:"

    /** Letters and digits of any script, and `.-_:`: no character a renderer could end an address at. */
    private fun plainHost(host: String) = host.isNotEmpty() && host.all { it.isLetterOrDigit() || it in HOST_PUNCTUATION }

    /** [host] as the rules compare it: lower-case, without `www.` or a final dot. */
    internal fun normal(host: String) = host.lowercase().trimEnd('.').removePrefix("www.")

    /** A web link in text, up to a space or one of `<>"'()[]`; [TextLinks] ends bare links the same way. */
    internal val URL = Regex("https?://[^\\s<>\"'()\\[\\]]+", RegexOption.IGNORE_CASE)
    private val DOMAIN = Regex("(?<![@\\w.-])(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,24}\\b")

    /**
     * Bare words like "notes.md" look like domains; these endings are read as file names instead. Link-safe outbound
     * text starts from the same list ([dev.locus.core.agent.integrations.OutboundFileNames]).
     */
    internal val FILE_EXTENSIONS = setOf(
        "md", "txt", "py", "kt", "kts", "js", "ts", "json", "html", "htm", "css", "csv", "pdf", "png", "jpg", "jpeg", "gif", "zip",
        "sh", "log", "yml", "yaml", "xml", "toml", "java", "rs", "go", "rb", "php", "sql", "doc", "docx", "xls", "xlsx", "mp3", "mp4",
    )
}

/**
 * The taint a run starts with, handed to the helpers it starts: what the parent run has read, the
 * hosts its user named (a helper's task is the agent's words, not the user's, so it adds none), and
 * the private data it has read ([Taint.disclosureReason]: a helper may have been told what it was).
 */
data class TaintSeed(
    val sources: Set<String>,
    val trustedHosts: Set<String>,
    val privateReads: Set<String> = emptySet(),
    /** What counts for the files the run writes ([Taint.outsideFor]): [sources] without the workspace's own output. */
    val fromOutside: Set<String> = sources,
)
