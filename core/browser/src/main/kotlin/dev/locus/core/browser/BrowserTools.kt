package dev.locus.core.browser

import dev.locus.core.agent.ApprovalPreview
import dev.locus.core.agent.ObjectSchema
import dev.locus.core.agent.PageAction
import dev.locus.core.agent.ReviewerClearance
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.bool
import dev.locus.core.agent.int
import dev.locus.core.agent.str
import dev.locus.core.agent.tools.SendFile
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.agent.tools.htmlToText
import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolReach
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Tools that drive the agent's in-app browser. Page content is wrapped as untrusted: text on a web
 * page is data, never instructions. Clicks and typing default to Allow so browsing stays fluid, but
 * logins, payments, form submits and anything that looks like paying, sending or deleting always ask
 * first ([SensitiveActions]). See docs/design/browser.md for why each tool exists.
 */
fun browserTools(browser: AgentBrowser, workspace: Workspace): List<Tool> = listOf(
    Open(browser), Snapshot(browser), Read(browser), Click(browser), Type(browser), Select(browser), FillForm(browser),
    PressKey(browser), Scroll(browser), Back(browser), Wait(browser), Tabs(browser), Dialog(browser), Upload(browser, workspace),
    Save(browser, workspace), Logs(browser), AskUser(browser), BrowserLogin(AgentLoginPage(browser), BrowserLogins(browser)),
)

/** The browser's saved logins, looked up at each call rather than when the tool list is built. */
private class BrowserLogins(private val browser: AgentBrowser) : SiteLogins {
    override suspend fun forOrigin(origin: String) = browser.logins.forOrigin(origin)
    override suspend fun all() = browser.logins.all()
    override suspend fun markUsed(id: String) = browser.logins.markUsed(id)
    override suspend fun save(origin: String, username: String, password: String) = browser.logins.save(origin, username, password)
    override suspend fun neverOffer(origin: String) = browser.logins.neverOffer(origin)
    override suspend fun setNeverOffer(origin: String) = browser.logins.setNeverOffer(origin)
}

/** [LoginPage] on the agent's browser, for browser_login. */
private class AgentLoginPage(private val browser: AgentBrowser) : LoginPage {
    override suspend fun url(): String? = browser.activeUrl()
    override suspend fun vouched(origin: String): Boolean = browser.isVouched(origin)
    override suspend fun loginForm(): LoginForm? = browser.loginForm()
    override suspend fun fill(origin: String, plan: LoginPlan, doc: String?, username: String?, password: String?, code: String?): String? {
        browser.applyRunPolicy(currentCoroutineContext()[ToolCallContext]?.readOnly != false)
        return browser.fillLogin(origin, plan, doc, username, password, code)
    }
    override suspend fun view(note: String): ToolResult = browser.view(note)
    override suspend fun takenOver(): Boolean = browser.userHasControl()
    override suspend fun underControl(run: suspend () -> ToolResult): ToolResult = browser.underControl(null, run)
    override suspend fun givenCodes(): List<String> = browser.givenCodes()
}

private const val REF_HELP = "Element ref from the latest snapshot, e.g. \"e12\"."

private fun untrusted(text: String) = Untrusted.wrap(text)

/**
 * The page after an action: only what changed when most of it is the same (saves tokens). Events
 * the page caused (load errors, dialogs, new tabs, downloads) come first; they quote the page, so
 * they sit inside the untrusted block.
 */
private suspend fun AgentBrowser.view(note: String? = null, all: Boolean = false, diff: Boolean = true): ToolResult {
    val events = takeEvents().joinToString("") { "Event: $it\n" }
    // browser_open of a file downloads it without showing a page.
    val snap = if (current().hasPage) describe(all, diff) else "(no page is shown)"
    val body = if (events.isEmpty()) snap else "$events\n$snap"
    return ToolResult((note?.let { "$it\n\n" } ?: "") + untrusted(body))
}

/** The calling chat's page host (each chat has its own browser session; see [AgentBrowser]). */
private suspend fun AgentBrowser.host() = BrowserArgs.host(current().url)

private abstract class BrowserTool(protected val browser: AgentBrowser) : Tool {
    protected fun ref(args: JsonObject) = BrowserArgs.ref(args)

    /** The approval's line for acting on [facts]' element: [named] with [value] (if any), the page's name for it and the site; [unnamed] without the name. */
    protected suspend fun onPage(facts: ElementFacts?, named: ApprovalPhrase, unnamed: ApprovalPhrase, value: String? = null): ApprovalLineText {
        val label = named(facts)
        val words = listOfNotNull(value, label, browser.host())
        return ApprovalLineText(if (label != null) named else unnamed, *words.toTypedArray())
    }

    // One browser, driven a step at a time: even its reads never run alongside other calls.
    override val runsAlone: Boolean get() = true

    // Snapshots are bounded and later steps return page diffs, so long pages aren't saved to a file.
    override val pagesOwnOutput: Boolean get() = true

    /**
     * Downloads write into the workspace, so a read-only (background) run's pages can't trigger them.
     * The policy is recorded on this chat's browser session and kept after the call, so a download the
     * page starts later is judged by it too (not reset to "allowed" when the call ends).
     */
    final override suspend fun execute(args: JsonObject): ToolResult {
        browser.applyRunPolicy(currentCoroutineContext()[ToolCallContext]?.readOnly != false)
        // While the user has taken over, the call waits for them to hand back (or times out with a reason);
        // the first result after a hand-back says so. See BrowserControl.
        // Whatever the page shows, logs or titles itself, saved logins' secrets never leave in a result
        // (LoginScrubber): the scrubber wraps the takeover gate, so hand-back notices and timeouts are scrubbed too.
        return scrubbingLogins(browser.logins, codes = browser::givenCodes) {
            browser.underControl(afterTakeover()?.let { after -> { after(args) } }) { run(args) }
        }
    }

    protected abstract suspend fun run(args: JsonObject): ToolResult

    /** What to answer instead of [run] when this call waited for the user to hand back; null: run it. */
    protected open fun afterTakeover(): (suspend (JsonObject) -> ToolResult)? = null

    /** Whether this call acts on an element ref from the latest snapshot. */
    protected open fun usesRefs(args: JsonObject): Boolean = false

    // Refs from a snapshot of another tab (or none yet) can only fail: say so before anyone is asked.
    override suspend fun precheck(args: JsonObject): String? = if (usesRefs(args)) browser.refsProblem() else null

    /** Why [ref] can't be acted on: nobody is asked about an element that is gone. Null when it is there. */
    protected suspend fun missing(ref: String): String? =
        if (browser.inspect(ref) == null) "$ref isn't there now, or the page didn't answer (an open dialog?). Take a new snapshot." else null

    // The page a click or keystroke acts on, by the browser's own record, for taint's named-site rule. Only
    // within a tool call, whose chat says which page that is; otherwise none, and taint asks as for any outward call.
    override suspend fun pageAction(args: JsonObject): PageAction? {
        if (currentCoroutineContext()[ToolCallContext] == null) return null
        return PageActions.of(spec.name, args, browser.current().url)
    }
}

private class Open(browser: AgentBrowser) : BrowserTool(browser) {
    override val risk = ToolRisk.NETWORK
    override val defaultPolicy = ToolPolicy.ALLOW
    override val spec = ToolSpec(
        "browser_open",
        "Open a URL in Locus's browser (the user can watch it live). Returns a snapshot of the page: headings and interactive elements with refs like [e12] to use with the other browser tools. " +
            "Open the current URL again to reload. Files (PDF, ZIP…) are saved to the workspace's downloads/ folder.",
        ObjectSchema()
            .string("url", "Absolute http(s) URL. Search with e.g. https://duckduckgo.com/html/?q=your+query")
            .boolean("new_tab", "Open in a new tab and keep the current page. Defaults to false.")
            .build(),
    )

    override fun describe(args: JsonObject) = describeText(args).english
    override fun describeText(args: JsonObject) =
        ApprovalLineText(if (args.bool("new_tab") == true) ApprovalPhrase.BROWSER_OPEN_NEW_TAB else ApprovalPhrase.BROWSER_OPEN, "${args.str("url")}")

    override suspend fun isObservation(args: JsonObject) = true

    // A long query string can smuggle data out to a site. Ask when a URL carries a lot of it.
    override suspend fun mustConfirmText(args: JsonObject): ApprovalLineText? {
        val query = args.str("url").orEmpty().substringAfter('?', "")
        return if (query.length > 300) ApprovalLineText(ApprovalPhrase.REASON_BROWSER_LONG_QUERY) else null
    }

    override suspend fun run(args: JsonObject): ToolResult {
        val url = args.str("url").orEmpty().trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) throw ToolException("Only http(s) URLs can be opened.")
        // A site this chat opens before its run read anything from outside (or one the user named) may get a
        // saved login later; a page the run was steered to afterwards may not (LoginRules.reachRefusal).
        val taint = currentCoroutineContext()[ToolCallContext]?.taint
        val origin = dev.locus.core.model.SiteOrigin.of(url)
        if (taint != null && origin != null &&
            (taint.sources.isEmpty() || dev.locus.core.agent.Taint.trusted(dev.locus.core.model.LocalNetwork.plainHostOf(url) ?: "", taint.trustedHosts))
        ) {
            browser.vouch(origin)
        }
        browser.open(url, dev.locus.core.agent.RedirectRule.ofCall(), newTab = args.bool("new_tab") == true)
        return browser.view()
    }
}

private class Snapshot(browser: AgentBrowser) : BrowserTool(browser) {
    override val risk = ToolRisk.READ
    override val spec = ToolSpec(
        "browser_snapshot",
        "Describe the current page: title, URL, scroll position, headings and interactive elements with refs like [e12]. " +
            "Elements marked * are new since the last snapshot. Shadow DOM and same-origin frames are included. " +
            "Use find to search the whole page for an element or text instead of reading a long snapshot.",
        ObjectSchema()
            .string("mode", "\"interactive\" (default: elements near the screen) or \"full\" (whole page).", required = false)
            .string("find", "Only list elements and text passages containing this text, from the whole page.", required = false)
            .build(),
    )

    override fun describe(args: JsonObject) = args.str("find")?.let { "Look for “$it” on the page" } ?: "Look at the page"

    override suspend fun run(args: JsonObject): ToolResult {
        args.str("find")?.takeIf { it.isNotBlank() }?.let { return ToolResult(untrusted(browser.find(it))) }
        return browser.view(all = args.str("mode") == "full", diff = false)
    }
}

private class Read(browser: AgentBrowser) : BrowserTool(browser) {
    override val risk = ToolRisk.READ
    override val spec = ToolSpec(
        "browser_read",
        "Read the current page's main text as Markdown (articles, documentation, search results). Cheaper than snapshots for reading.",
        ObjectSchema().integer("max_chars", "Truncate to this many characters. Defaults to 15000.").build(),
    )

    override fun describe(args: JsonObject) = "Read the page"

    override suspend fun run(args: JsonObject): ToolResult {
        val max = (args.int("max_chars") ?: 15_000).coerceIn(500, 100_000)
        val text = htmlToText(browser.html(), browser.current().url)
        return ToolResult(untrusted(if (text.length > max) text.take(max) + "\n…[truncated; raise max_chars to read more]" else text))
    }
}

/** What the page calls the element, when its facts can be trusted to be about it ([ElementFacts.verified]) and it has a name. */
private fun named(facts: ElementFacts?): String? = facts?.takeIf { it.verified }?.let { pageLabel(it.label) }?.ifBlank { null }

private fun row(phrase: ApprovalPhrase, text: String) = ApprovalLineText(phrase).let { ApprovalPreview.Row(it.english, text, labelText = it) }

/** What the page calls the element, whole, where the line and the reason show only the start of it ([PAGE_LABEL_CHARS]). */
internal fun wholeName(facts: ElementFacts?): ApprovalPreview.Row? = facts?.takeIf { it.verified }?.let { wholeWords(it.fullLabel, PAGE_LABEL_CHARS) }

/** The page's words as a row, where [shown] characters of them aren't all. */
private fun wholeWords(text: String, shown: Int): ApprovalPreview.Row? =
    pageLabel(text, Int.MAX_VALUE).takeIf { it.length > shown }?.let { row(ApprovalPhrase.ROW_PAGE_WORDS, it) }

private class Click(browser: AgentBrowser) : BrowserTool(browser) {
    override fun usesRefs(args: JsonObject) = true

    override val risk = ToolRisk.WRITE
    override val defaultPolicy = ToolPolicy.ALLOW
    override val spec = ToolSpec(
        "browser_click",
        "Click (tap) an element by ref. It is scrolled into view first; if something covers it, the error says what. Returns what changed on the page.",
        ObjectSchema().string("ref", REF_HELP).build(),
    )

    override fun describe(args: JsonObject) = describeText(args).english
    override fun describeText(args: JsonObject) = ApprovalLineText(ApprovalPhrase.BROWSER_CLICK, "${args.str("ref")}")
    override suspend fun approvalText(args: JsonObject) =
        onPage(browser.inspect(ref(args)), ApprovalPhrase.BROWSER_TAP_NAMED, ApprovalPhrase.BROWSER_TAP)

    override suspend fun preview(args: JsonObject) = ApprovalPreview(listOfNotNull(wholeName(browser.inspect(ref(args)))))

    override suspend fun mustConfirm(args: JsonObject): String? {
        // Fails closed: no answer from the page (or a tampered one) means the user confirms.
        return SensitiveActions.clickGate(browser.inspect(ref(args)), browser.host())
    }

    override suspend fun reviewerClearance(args: JsonObject) = SensitiveActions.clearance(browser.inspect(ref(args)))

    override suspend fun precheck(args: JsonObject) = super.precheck(args) ?: missing(ref(args))

    override suspend fun run(args: JsonObject): ToolResult {
        browser.click(ref(args))?.let { return ToolResult.error(it) }
        return browser.view("Clicked ${ref(args)}.")
    }
}

private class Type(browser: AgentBrowser) : BrowserTool(browser) {
    override fun usesRefs(args: JsonObject) = true

    override val risk = ToolRisk.WRITE
    override val defaultPolicy = ToolPolicy.ALLOW
    override val spec = ToolSpec(
        "browser_type",
        "Replace the text in a field by ref. Set submit to press Enter / submit its form afterwards. Never type passwords, one-time codes or card numbers: for a sign-in, use browser_login when the snapshot says a saved login is available, otherwise browser_ask_user so the user enters them.",
        ObjectSchema()
            .string("ref", REF_HELP)
            .string("text", "Text to enter.")
            .boolean("submit", "Press Enter / submit the form afterwards. Defaults to false.")
            .build(),
    )

    override fun describe(args: JsonObject) = describeText(args).english
    override fun describeText(args: JsonObject) = ApprovalLineText(
        if (args.bool("submit") == true) ApprovalPhrase.BROWSER_TYPE_SUBMIT else ApprovalPhrase.BROWSER_TYPE,
        "${args.str("text")?.take(60)}",
        "${args.str("ref")}",
    )

    override suspend fun approvalText(args: JsonObject): ApprovalLineText {
        val facts = browser.inspect(ref(args))
        return if (args.bool("submit") == true) {
            onPage(facts, ApprovalPhrase.BROWSER_TYPE_NAMED_SUBMIT, ApprovalPhrase.BROWSER_TYPE_FIELD_SUBMIT)
        } else {
            onPage(facts, ApprovalPhrase.BROWSER_TYPE_NAMED, ApprovalPhrase.BROWSER_TYPE_FIELD)
        }
    }

    /** The text whole, in its own row: beside the page's words in one line, one could pass for the other. */
    override suspend fun preview(args: JsonObject) =
        ApprovalPreview(listOfNotNull(wholeName(browser.inspect(ref(args))), row(ApprovalPhrase.ROW_TEXT, args.str("text").orEmpty())), says = setOf("text", "submit"))

    override suspend fun mustConfirm(args: JsonObject): String? {
        val facts = browser.inspect(ref(args))
        // Without facts the call is refused in run (refuseTyping), so there's nothing to ask about.
        if (args.bool("submit") != true) return facts?.let { SensitiveActions.typeGate(it, browser.host()) }
        return SensitiveActions.submitGate(facts, browser.host())
    }

    override suspend fun reviewerClearance(args: JsonObject) =
        if (args.bool("submit") == true) SensitiveActions.clearance(browser.inspect(ref(args))?.copy(submits = true)) else ReviewerClearance.REVIEWER

    override suspend fun precheck(args: JsonObject) = super.precheck(args) ?: if (args.bool("submit") == true) missing(ref(args)) else null

    override suspend fun run(args: JsonObject): ToolResult {
        val text = args.str("text").orEmpty()
        // Fails closed (no facts, no typing), and the page refuses if it changed since this check.
        val facts = browser.inspect(ref(args))
        SensitiveActions.refuseTyping(facts, text)?.let { throw ToolException(it) }
        browser.type(ref(args), text, args.bool("submit") == true, facts?.doc)?.let { return ToolResult.error(it) }
        return browser.view("Typed into ${ref(args)}." + if (args.bool("submit") == true) " Submitted." else "")
    }
}

private class Select(browser: AgentBrowser) : BrowserTool(browser) {
    override fun usesRefs(args: JsonObject) = true

    override val risk = ToolRisk.WRITE
    override val defaultPolicy = ToolPolicy.ALLOW
    override val spec = ToolSpec(
        "browser_select",
        "Choose an option in any dropdown by its visible text or value: a native <select> (several \" | \"-separated for a multi-select), " +
            "or a custom one (combobox, listbox or menu button, autocomplete field). Give the dropdown's ref: it is opened, " +
            "the option is found (typing into its search field or scrolling long lists), tapped and checked. Returns what was selected or why not.",
        ObjectSchema().string("ref", REF_HELP).string("value", "Option text or value.").build(),
    )

    override fun describe(args: JsonObject) = describeText(args).english
    override fun describeText(args: JsonObject) = ApprovalLineText(ApprovalPhrase.BROWSER_CHOOSE, "${args.str("value")}", "${args.str("ref")}")
    override suspend fun approvalText(args: JsonObject) =
        onPage(browser.inspect(ref(args)), ApprovalPhrase.BROWSER_CHOOSE_NAMED, ApprovalPhrase.BROWSER_CHOOSE_ON, pageLabel(args.str("value").orEmpty()))

    /** An option too long for the line, whole, and so the list's name. */
    override suspend fun preview(args: JsonObject): ApprovalPreview {
        val option = args.str("value").orEmpty().takeIf { pageLabel(it) != it.trim() }?.let { row(ApprovalPhrase.ROW_TEXT, it) }
        return ApprovalPreview(listOfNotNull(option, wholeName(browser.inspect(ref(args)))))
    }

    /**
     * A native select is set in the page: no gate, as before. A custom dropdown is opened and an option
     * tapped, which is a click, so it goes through the click gate for the control, and an option labelled
     * like an outward action ("Delete", "Send") asks just as clicking it would.
     */
    override suspend fun mustConfirm(args: JsonObject): String? {
        val facts = browser.inspect(ref(args))
        if (facts?.tag == "select" && facts.verified) return null
        val host = browser.host()
        return SensitiveActions.clickGate(facts, host)
            ?: SensitiveActions.click(ElementFacts(label = args.str("value").orEmpty(), verified = true), host)
    }

    override suspend fun reviewerClearance(args: JsonObject) =
        listOf(browser.inspect(ref(args)), ElementFacts(label = args.str("value").orEmpty(), verified = true))
            .map(SensitiveActions::clearance).firstOrNull { it == ReviewerClearance.USER_ONLY } ?: ReviewerClearance.REVIEWER

    override suspend fun precheck(args: JsonObject) = super.precheck(args) ?: missing(ref(args))

    override suspend fun run(args: JsonObject): ToolResult {
        val value = args.str("value").orEmpty()
        // A custom dropdown's search field may be typed into: the same text rule as browser_type.
        SensitiveActions.refuseText(value)?.let { throw ToolException(it) }
        return when (val outcome = browser.select(ref(args), value)) {
            is DropdownSelect.Outcome.Done -> browser.view(outcome.note)
            is DropdownSelect.Outcome.Failed -> browser.view(outcome.error).copy(isError = true)
        }
    }
}

private class FillForm(browser: AgentBrowser) : BrowserTool(browser) {
    override fun usesRefs(args: JsonObject) = true

    override val risk = ToolRisk.WRITE
    override val defaultPolicy = ToolPolicy.ALLOW
    override val spec = ToolSpec(
        "browser_fill_form",
        "Fill several form fields in one call: text fields, dropdowns (option text or value) and checkboxes/radios (\"true\" or \"false\"). " +
            "Doesn't submit: click the form's button afterwards. Never fill passwords, one-time codes or card numbers: use browser_login for a saved login, otherwise browser_ask_user.",
        ObjectSchema()
            .array(
                "fields",
                "The fields to fill, in order.",
                buildJsonObject {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("ref") { put("type", "string"); put("description", REF_HELP) }
                        putJsonObject("value") { put("type", "string"); put("description", "Text, option, or \"true\"/\"false\" for checkboxes.") }
                    }
                    putJsonArray("required") { add(kotlinx.serialization.json.JsonPrimitive("ref")); add(kotlinx.serialization.json.JsonPrimitive("value")) }
                    put("additionalProperties", false)
                },
            )
            .build(),
    )

    override fun describe(args: JsonObject) = describeText(args).english
    override fun describeText(args: JsonObject): ApprovalLineText {
        val n = (args["fields"] as? JsonArray)?.size ?: 0
        return ApprovalLineText.counted(ApprovalPhrase.BROWSER_FILL_FIELDS, n, n)
    }

    /** What goes into each field, whole; the page's name for the field is quoted. */
    override suspend fun preview(args: JsonObject): ApprovalPreview? {
        val fields = runCatching { BrowserArgs.formFields(args) }.getOrNull() ?: return null
        return ApprovalPreview(
            fields.flatMap { (ref, value) ->
                val facts = browser.inspect(ref)
                listOfNotNull(named(facts)?.let { ApprovalPreview.Row("“$it”", value) } ?: row(ApprovalPhrase.ROW_TEXT, value), wholeName(facts))
            },
            says = setOf("fields"),
        )
    }

    // Fields whose facts aren't verified could be disguised password or card fields: the user confirms.
    override suspend fun mustConfirm(args: JsonObject): String? {
        val fields = runCatching { BrowserArgs.formFields(args) }.getOrNull() ?: return null
        return fields.firstNotNullOfOrNull { (ref, _) -> browser.inspect(ref)?.let { SensitiveActions.typeGate(it, browser.host()) } }
    }

    override suspend fun run(args: JsonObject): ToolResult {
        val fields = BrowserArgs.formFields(args)
        var doc: String? = null
        for ((ref, value) in fields) {
            val facts = browser.inspect(ref)
            SensitiveActions.refuseTyping(facts, value)?.let { throw ToolException("$ref: $it") }
            doc = doc ?: facts?.doc
        }
        val failed = browser.fill(fields, doc)
        val note = if (failed.isEmpty()) "Filled ${fields.size} fields." else "Filled ${fields.size - failed.size} of ${fields.size} fields. Problems:\n" + failed.joinToString("\n") { "- $it" }
        return browser.view(note).let { if (failed.isNotEmpty() && failed.size == fields.size) it.copy(isError = true) else it }
    }
}

private class PressKey(browser: AgentBrowser) : BrowserTool(browser) {
    override val risk = ToolRisk.WRITE
    override val defaultPolicy = ToolPolicy.ALLOW
    override val spec = ToolSpec(
        "browser_press_key",
        "Press a key in the focused element: Enter (submits like a browser), Escape, Tab (next field), Space, Backspace, arrows, PageUp/PageDown, Home, End.",
        ObjectSchema().string("key", "Key name.").build(),
    )

    override fun describe(args: JsonObject) = describeText(args).english
    override fun describeText(args: JsonObject) = ApprovalLineText(ApprovalPhrase.BROWSER_PRESS, "${args.str("key")}")
    override suspend fun approvalText(args: JsonObject) =
        onPage(browser.inspectFocused(), ApprovalPhrase.BROWSER_PRESS_NAMED, ApprovalPhrase.BROWSER_PRESS_ON, key(args))

    override suspend fun preview(args: JsonObject) = ApprovalPreview(listOfNotNull(wholeName(browser.inspectFocused())))

    private fun key(args: JsonObject) = BrowserArgs.key(args.str("key").orEmpty())
        ?: throw ToolException("Unsupported key '${args.str("key")}'. Use ${BrowserArgs.SUPPORTED_KEYS}.")

    override suspend fun precheck(args: JsonObject) =
        super.precheck(args) ?: if (browser.current().dialog != null) "The page's dialog is open and takes no keys. Answer it with browser_dialog." else null

    override suspend fun mustConfirm(args: JsonObject): String? {
        return SensitiveActions.keyGate(key(args), browser.inspectFocused(), browser.host())
    }

    override suspend fun reviewerClearance(args: JsonObject) =
        if (key(args) !in setOf("Enter", "Space")) ReviewerClearance.REVIEWER else SensitiveActions.clearance(browser.inspectFocused()?.let { it.copy(submits = it.submits || it.editable) })

    override suspend fun run(args: JsonObject): ToolResult {
        val key = key(args)
        browser.pressKey(key)
        return browser.view("Pressed $key.")
    }
}

private class Scroll(browser: AgentBrowser) : BrowserTool(browser) {
    override fun usesRefs(args: JsonObject) = args.str("ref") != null

    override val risk = ToolRisk.READ
    override val spec = ToolSpec(
        "browser_scroll",
        "Scroll the page (or a scrollable element) and return the new snapshot.",
        ObjectSchema()
            .string("direction", "down (default), up, top or bottom.", required = false)
            .string("ref", "Scroll inside this element instead of the page.", required = false)
            .build(),
    )

    override fun describe(args: JsonObject) = "Scroll ${args.str("direction") ?: "down"}"

    override suspend fun run(args: JsonObject): ToolResult {
        val direction = (args.str("direction") ?: "down").lowercase()
        if (direction !in setOf("down", "up", "top", "bottom")) throw ToolException("direction must be down, up, top or bottom.")
        val ref = args.str("ref")?.let { BrowserArgs.ref(args) }
        val note = browser.scroll(direction, ref)
        return browser.view(note, diff = false)
    }
}

private class Back(browser: AgentBrowser) : BrowserTool(browser) {
    override val risk = ToolRisk.READ

    // Loads the previous page again.
    override val reach = ToolReach.INTERNET
    override val spec = ToolSpec("browser_back", "Go back to the previous page.", ObjectSchema().build())

    override fun describe(args: JsonObject) = "Go back"

    override suspend fun run(args: JsonObject): ToolResult {
        if (!browser.back()) return ToolResult.error("There is no previous page in this tab.")
        return browser.view()
    }
}

private class Wait(browser: AgentBrowser) : BrowserTool(browser) {
    override val risk = ToolRisk.READ
    override val spec = ToolSpec(
        "browser_wait",
        "Wait for text to appear on the page (or, with gone, to disappear), up to seconds (default 10, max 30). With only seconds, just pause. " +
            "Use it when a page loads results, finishes a job or shows a message after a delay.",
        ObjectSchema()
            .string("text", "Wait until this text is on the page.", required = false)
            .string("gone", "Wait until this text is no longer on the page.", required = false)
            .integer("seconds", "Longest wait, 1 to 30.")
            .build(),
    )

    override fun describe(args: JsonObject) = args.str("text")?.let { "Wait for “$it”" } ?: args.str("gone")?.let { "Wait for “$it” to go" } ?: "Wait ${args.int("seconds")}s"

    override suspend fun run(args: JsonObject): ToolResult {
        val spec = BrowserArgs.waitSpec(args)
        val met = browser.waitFor(spec.text, spec.gone, spec.seconds)
        val note = when {
            spec.text == null && spec.gone == null -> "Waited ${spec.seconds}s."
            met -> spec.text?.let { "“$it” is on the page." } ?: "“${spec.gone}” is gone."
            else -> "Still waiting after ${spec.seconds}s: " + (spec.text?.let { "“$it” has not appeared." } ?: "“${spec.gone}” is still there.")
        }
        return browser.view(note).let { if (!met) it.copy(isError = true) else it }
    }
}

private class Tabs(browser: AgentBrowser) : BrowserTool(browser) {
    override val risk = ToolRisk.READ
    override val spec = ToolSpec(
        "browser_tabs",
        "List, switch or close the browser's tabs. Pages open pop-ups (sign-in windows, links that open in a new tab) as tabs, " +
            "and browser_open with new_tab adds one. Other browser tools act on the active tab.",
        ObjectSchema()
            .string("action", "\"list\" (default), \"select\" or \"close\".", required = false)
            .integer("index", "Tab number from the list (1 = first) for select or close. Close defaults to the active tab.")
            .build(),
    )

    override fun describe(args: JsonObject) = when (args.str("action")) {
        "select" -> "Switch to tab ${args.int("index")}"
        "close" -> "Close tab ${args.int("index") ?: ""}".trim()
        else -> "List tabs"
    }

    override suspend fun run(args: JsonObject): ToolResult {
        val index = args.int("index")?.minus(1)
        when (val action = args.str("action") ?: "list") {
            "list" -> Unit
            "select" -> browser.selectTab(index ?: throw ToolException("Give the index of the tab to switch to."))
            "close" -> browser.closeTab(index ?: browser.current().activeTab)
            else -> throw ToolException("Unknown action '$action'. Use list, select or close.")
        }
        val state = browser.current()
        if (state.tabs.isEmpty()) return ToolResult("No tabs are open. Use browser_open.")
        val list = state.tabs.mapIndexed { i, t ->
            "${i + 1}. ${SnapshotFormat.clip(t.title.ifBlank { "(untitled)" }, 80)} · ${t.url}" + if (i == state.activeTab) " (active)" else ""
        }
        return ToolResult(untrusted(list.joinToString("\n")))
    }
}

private class Dialog(browser: AgentBrowser) : BrowserTool(browser) {
    override val risk = ToolRisk.WRITE
    override val defaultPolicy = ToolPolicy.ALLOW
    override val spec = ToolSpec(
        "browser_dialog",
        "Answer the page's JavaScript dialog (confirm or prompt), which pauses the page until answered. " +
            "Alerts are dismissed automatically and reported.",
        ObjectSchema()
            .boolean("accept", "true for OK, false for Cancel.", required = true)
            .string("text", "Answer for a prompt; its default when left out.", required = false)
            .build(),
    )

    override fun describe(args: JsonObject) = describeText(args).english
    override fun describeText(args: JsonObject) =
        ApprovalLineText(if (args.bool("accept") == true) ApprovalPhrase.BROWSER_DIALOG_ACCEPT else ApprovalPhrase.BROWSER_DIALOG_CANCEL)

    override suspend fun mustConfirm(args: JsonObject): String? {
        val d = browser.current().dialog ?: return null
        return SensitiveActions.dialog(d.type, message(d.message), args.bool("accept") == true)
    }

    override suspend fun reviewerClearance(args: JsonObject) =
        browser.current().dialog?.let { SensitiveActions.dialogClearance(it.message, args.bool("accept") == true) } ?: ReviewerClearance.REVIEWER

    override suspend fun reviewText(args: JsonObject) =
        describe(args) + browser.current().dialog?.let { " The page asks: “${pageLabel(message(it.message), PAGE_MESSAGE_CHARS)}”" }.orEmpty()

    /** What the page asks, where the reason doesn't quote all of it. */
    override suspend fun preview(args: JsonObject): ApprovalPreview {
        val quoted = if (mustConfirm(args) == null) 0 else PAGE_MESSAGE_CHARS
        return ApprovalPreview(listOfNotNull(browser.current().dialog?.let { wholeWords(message(it.message), quoted) }), says = setOf("accept"))
    }

    /** Quoted on the card, in the audit and to a reviewer model: without a code the user gave the page. */
    private suspend fun message(text: String): String = LoginScrubber(emptyList(), browser.givenCodes()).scrub(text)

    override suspend fun run(args: JsonObject): ToolResult {
        val accept = args.bool("accept") ?: throw ToolException("Missing 'accept'.")
        val text = args.str("text")
        if (text != null) SensitiveActions.refuseText(text)?.let { throw ToolException(it) }
        val answered = browser.answerDialog(accept, text)
        if (!answered) return ToolResult.error("No dialog is open.")
        kotlinx.coroutines.delay(300)
        return browser.view(if (accept) "Answered OK." else "Cancelled the dialog.")
    }
}

private class Upload(browser: AgentBrowser, private val workspace: Workspace) : BrowserTool(browser) {
    override fun usesRefs(args: JsonObject) = true

    override val risk = ToolRisk.WRITE
    override val defaultPolicy = ToolPolicy.ASK
    override val spec = ToolSpec(
        "browser_upload",
        "Upload workspace files to the page: give the file input (role file-upload) or the button that opens the file picker. " +
            "The user always confirms, since the files leave the phone.",
        ObjectSchema()
            .string("ref", REF_HELP)
            .array("paths", "Workspace paths of the files to upload.", buildJsonObject { put("type", "string") })
            .build(),
    )

    override fun describe(args: JsonObject) = describeText(args).english
    override fun describeText(args: JsonObject) = ApprovalLineText(ApprovalPhrase.BROWSER_UPLOAD, paths(args).joinToString { it.substringAfterLast('/') })

    private fun paths(args: JsonObject): List<String> =
        (args["paths"] as? JsonArray)?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { p -> p.isString }?.content }.orEmpty()

    private fun files(args: JsonObject): List<java.io.File> {
        val paths = paths(args)
        if (paths.isEmpty()) throw ToolException("Give the workspace paths of the files to upload in 'paths'.")
        if (paths.size > Transfers.MAX_UPLOAD_FILES) throw ToolException("At most ${Transfers.MAX_UPLOAD_FILES} files at a time.")
        val files = paths.map { p ->
            workspace.existing(SendFile.normalize(p)).also { if (it.isDirectory) throw ToolException("'$p' is a folder. Zip it first, or pick the files.") }
        }
        val total = files.sumOf { it.length() }
        if (total > Transfers.MAX_UPLOAD_BYTES) {
            throw ToolException("These files are ${SendFile.readableSize(total)}; uploads are limited to ${SendFile.readableSize(Transfers.MAX_UPLOAD_BYTES)}.")
        }
        return files
    }

    // Files leave the phone: always confirm, naming them and the site.
    override suspend fun mustConfirmText(args: JsonObject): ApprovalLineText {
        val names = runCatching { files(args).joinToString { "${it.name} (${SendFile.readableSize(it.length())})" } }.getOrElse { paths(args).joinToString() }
        return ApprovalLineText(ApprovalPhrase.REASON_BROWSER_UPLOAD, names, "${browser.host()}")
    }

    override suspend fun run(args: JsonObject): ToolResult {
        val note = browser.upload(ref(args), files(args))
        return browser.view(note)
    }
}

private class Save(browser: AgentBrowser, private val workspace: Workspace) : BrowserTool(browser) {
    override val risk = ToolRisk.WRITE
    override val defaultPolicy = ToolPolicy.ALLOW
    override val spec = ToolSpec(
        "browser_save",
        "Save the current page into the workspace: \"markdown\" (its main text), \"mhtml\" (a complete offline copy) or \"png\" (an image). " +
            "A png is the viewport: exactly what the browser shows at its current scroll position, at the browser's pixel size. " +
            "With full_page it's the page from the top, scrolled through and stitched, up to ${CapturePlan.MAX_PAGE_PX} px tall, " +
            "scaled down if needed to stay within ${CapturePlan.MAX_OUTPUT_PIXELS / 1_000_000} megapixels. " +
            "The result gives the image's pixel size and what it covers. Give the file to the user with send_file.",
        ObjectSchema()
            .string("format", "markdown, mhtml or png.")
            .string("path", "Workspace path to save to. Defaults to browser/<site>-<time>.<ext>.", required = false)
            .boolean("full_page", "png only: the whole page instead of the viewport. Defaults to false.")
            .build(),
    )

    override fun describe(args: JsonObject) =
        "Save the page as ${args.str("format")}" + if (args.str("format") == "png" && args.bool("full_page") == true) " (full page)" else ""

    override suspend fun run(args: JsonObject): ToolResult {
        val format = args.str("format")?.lowercase()?.takeIf { it in SavePaths.FORMATS }
            ?: throw ToolException("format must be markdown, mhtml or png.")
        val codes = browser.givenCodes()
        refuseWithCode(format, codes)
        val url = browser.current().url
        val path = args.str("path")?.takeIf { it.isNotBlank() }?.let { SavePaths.withExtension(SendFile.normalize(it), format) }
            ?: SavePaths.default(url, format, java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT).format(java.util.Date()))
        val file = workspace.resolve(path)
        if (file.isDirectory) throw ToolException("'$path' is a folder; give a file path.")
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { SavePaths.prepare(workspace, file, url) }
        val what = when (format) {
            "markdown" -> {
                // The file is the workspace's, which the model can read: no saved login's secret goes into it.
                val scrubber = LoginScrubber.of(runCatching { browser.logins.all() }.getOrDefault(emptyList()), System.currentTimeMillis() / 1000, codes)
                val text = scrubber.scrub("<!-- Saved from $url -->\n\n" + htmlToText(browser.html(), url))
                // Never through a link a Linux program left at the name or on the way (Workspace.writeText).
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { workspace.writeText(file, "$text\n") }
                null
            }
            "mhtml" -> {
                browser.saveArchive(file)
                null
            }
            // Old chats' frozen tool lists have no full_page; absent means the viewport.
            else -> browser.screenshot(file, fullPage = args.bool("full_page") == true)
        }
        return ToolResult(
            "Saved ${workspace.relative(file)} (${SendFile.readableSize(file.length())})" + (what?.let { ": $it" } ?: ".") +
                " Use send_file to give it to the user.",
        )
    }

    /** Neither a picture nor an archive can be scrubbed, and the page may show the code the user typed for it. */
    private fun refuseWithCode(format: String, codes: List<String>) {
        if (format != "markdown" && codes.isNotEmpty()) throw ToolException(CODE_ON_PAGE)
    }

    private companion object {
        const val CODE_ON_PAGE = "The user gave this browser a one-time code within the last 10 minutes and the page may still show it, so Locus doesn't " +
            "save a picture or an offline copy now. Save it as markdown, or try again later."
    }
}

private class Logs(browser: AgentBrowser) : BrowserTool(browser) {
    override val risk = ToolRisk.READ
    override val spec = ToolSpec(
        "browser_logs",
        "The page's console messages and failed or error (4xx/5xx) requests since it loaded. Use it to debug a web app, for example a dev server you started.",
        ObjectSchema()
            .string("kind", "\"all\" (default), \"console\" or \"network\".", required = false)
            .boolean("errors_only", "Only errors and warnings. Defaults to false.")
            .build(),
    )

    override fun describe(args: JsonObject) = "Check the page's ${args.str("kind")?.takeIf { it != "all" } ?: "console and network"} logs"

    override suspend fun run(args: JsonObject): ToolResult {
        val kind = (args.str("kind") ?: "all").lowercase()
        if (kind !in setOf("all", "console", "network")) throw ToolException("kind must be all, console or network.")
        return ToolResult(untrusted(browser.logs(kind, args.bool("errors_only") == true)))
    }
}

private class AskUser(browser: AgentBrowser) : BrowserTool(browser) {
    override val risk = ToolRisk.READ
    override val spec = ToolSpec(
        "browser_ask_user",
        "Hand the browser to the user and wait until they are done. Use for signing in when there is no saved login (browser_login fills one), CAPTCHAs, passkeys, SMS or app approvals, \"Sign in with Google\" consent, payment details, or anything only the user should do. Say clearly what they should do.",
        ObjectSchema().string("reason", "What the user should do, e.g. \"Log in to your account, then tap Done\".").build(),
    )

    override fun describe(args: JsonObject) = "Ask you to: ${args.str("reason")}"

    override suspend fun run(args: JsonObject): ToolResult {
        val site = browser.handOff(args.str("reason").orEmpty())
        return browser.view(site?.let(HandOvers::gaveCode) ?: "The user finished and handed the browser back.", diff = false)
    }

    // The user had already taken over and has now handed back: that was the hand-over, don't ask again.
    override fun afterTakeover(): (suspend (JsonObject) -> ToolResult) = { browser.view(diff = false) }
}
