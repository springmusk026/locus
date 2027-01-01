package dev.locus.core.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.os.Message
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewRenderProcess
import androidx.webkit.WebViewRenderProcessClient
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.agent.RedirectRule
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.tools.SendFile.Companion.readableSize
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.model.SiteOrigin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.roundToInt

data class BrowserState(
    val url: String = "",
    val title: String = "",
    val loading: Boolean = false,
    val progress: Int = 0,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    /** Set while the agent has handed control to the user (log in, solve a CAPTCHA, pay). */
    val handoffReason: String? = null,
    /** The user took the browser (Take over): the agent's browser calls wait until they hand it back. */
    val userControl: Boolean = false,
    /** A browser call of the agent's is waiting for the user to hand back ([userControl]). */
    val agentWaiting: Boolean = false,
    /** Why the active tab's page failed to load, in words for the user; null when it loaded. */
    val error: String? = null,
    val hasPage: Boolean = false,
    val tabs: List<TabInfo> = emptyList(),
    val activeTab: Int = 0,
    /** A JavaScript confirm() or prompt() waiting for an answer, from the agent or the user. */
    val dialog: PendingDialog? = null,
    /** A download from this browser that wasn't saved, to tell the user; cleared once shown ([AgentBrowser.dismissRefusedDownload]). */
    val refusedDownload: RefusedDownload? = null,
)

data class TabInfo(val title: String, val url: String)

/**
 * A page's confirm() or prompt(). [from] is the host of the frame that opened it (blank when it can't be
 * named), [embedded] when that frame is another site inside the page, [tab] the 1-based tab it came
 * from ([DialogSource]).
 */
data class PendingDialog(
    val type: String,
    val message: String,
    val defaultText: String,
    val from: String = "",
    val embedded: Boolean = false,
    val tab: Int = 0,
)

/** A download the browser didn't save ([reason]), named by its [file] name; [id] tells two alike apart. */
data class RefusedDownload(val id: Long, val file: String, val reason: Reason) {
    enum class Reason {
        /** A chat's browser saves files only while its agent's run may change files. */
        NO_WRITE,

        /** Over the per-file size limit ([Transfers.MAX_DOWNLOAD_BYTES]). */
        TOO_BIG,

        /** Too many downloads at once or lately ([DownloadBudget]). */
        LIMIT,
    }
}

/**
 * The agent's own browser: WebViews (one per tab; pop-ups become tabs), created lazily, with their
 * own cookie and storage profile where WebView supports it, so the agent never sees the user's
 * other web sessions.
 *
 * **One session per conversation** (docs/design/browser.md, "One browser per chat"): each chat, and
 * each helper, has its own tabs, active tab, element refs, dialogs, events and download policy, keyed
 * by [ToolCallContext.conversationId]. Chat B's navigation can't move the page chat A is about to click
 * on. [BrowserSessions] holds the bookkeeping (refs, download policy, memory caps); this class holds
 * the WebViews.
 *
 * All WebView calls happen on the main thread; each session's lock serializes that session's actions
 * so two tool calls never interleave on the same page.
 */
@Singleton
class AgentBrowser @Inject constructor(
    @param:ApplicationContext private val appContext: Context,
    private val workspace: Workspace,
    /** The user's saved site logins (docs/design/browser.md, "Saved logins"). */
    val logins: SiteLogins,
    /** What each browser call's page looked like, for "See the page" on a past step (docs/design/browser.md, "The page as it was"). */
    val pages: BrowserPages = BrowserPages(java.io.File(appContext.filesDir, BrowserPages.DIR)),
) {
    /** Clock for login offers; a field so tests can fix it. */
    var clock: () -> Long = System::currentTimeMillis

    /** browser_upload's files, read after the approval through the workspace (#597). Made at the first upload, which clears copies an earlier run left. */
    private val uploads by lazy { UploadSources(workspace, java.io.File(appContext.cacheDir, "browser-uploads")) }

    private val downloadFolder = DownloadFolder(workspace)

    /** "Save this login?" after the user signed in themselves; null when there's nothing to ask. */
    private val offer = MutableStateFlow<LoginOffer?>(null)
    val loginOffer: StateFlow<LoginOffer?> = offer.asStateFlow()

    /**
     * The user saved the offered login, with the username as they left it in the sheet. The offer goes once the login
     * is stored; when that fails it stays, marked [LoginOffer.saveFailed], so they can try again or dismiss it.
     * Whether it was stored.
     */
    suspend fun saveOffer(username: String): Boolean {
        val o = offer.value ?: return false
        val saved = try {
            logins.save(o.origin, username.trim(), o.password)
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        offer.update { if (it?.isSame(o) != true) it else if (saved) null else it.failed(username) }
        return saved
    }

    /** "Not now": the typed password is dropped. */
    fun dismissOffer() {
        offer.value = null
    }

    /** "Never for this site": dropped, and not offered again for its origin. */
    suspend fun neverOfferSite() {
        val o = offer.value ?: return
        offer.value = null
        logins.setNeverOffer(o.origin)
    }

    /** Shows [o] (replacing any earlier offer), and drops it after [LoginCapture.TTL_MS] if still unanswered. */
    fun showOffer(o: LoginOffer) {
        offer.value = o
        io.launch {
            delay(LoginCapture.TTL_MS)
            offer.update { if (it?.isSame(o) == true) null else it }
        }
    }

    private fun offerTyped(typed: LoginCapture.Typed) {
        io.launch {
            val existing = runCatching { logins.forOrigin(typed.origin) }.getOrNull()
            val never = runCatching { logins.neverOffer(typed.origin) }.getOrDefault(false)
            LoginCapture.offer(typed, existing, never, clock())?.let(::showOffer)
        }
    }

    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionsBook = BrowserSessions()

    /** Per-conversation state for the UI; kept apart from [Session] so reading it never creates WebViews. */
    private val states = ConcurrentHashMap<String, MutableStateFlow<BrowserState>>()
    private fun stateFlow(key: String) = states.getOrPut(key) { MutableStateFlow(BrowserState()) }

    /** The chat on screen: what the full-screen browser and UI-driven actions use. */
    private val focused = MutableStateFlow<String?>(null)

    /** Whose browser the full-screen browser shows: a chat's id, [STANDALONE], or null before any. */
    val focusedKey: StateFlow<String?> = focused.asStateFlow()

    /** Who drives each chat's browser: the agent, or the user after Take over. */
    private val control: BrowserControl = BrowserControl(onChange = { key ->
        stateFlow(key).update { it.copy(userControl = control.inControl(key), agentWaiting = control.waiting(key)) }
    })

    /** The hand-overs waiting for the user, and the sign-in code one of them may take ([HandOvers]). */
    val handOvers = HandOvers(SystemClock::elapsedRealtime)

    /** Hosts the user typed in the address bar, per chat: they count as named for taint (see [addressBarHosts]). */
    private val typedHosts = ConcurrentHashMap<String, MutableSet<String>>()

    /** The state of the chat [conversationId]'s browser, for its chat screen. */
    fun stateOf(conversationId: String): StateFlow<BrowserState> = stateFlow(conversationId).asStateFlow()

    /** The browser of the chat on screen ([focus]), for the full-screen browser. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val state: StateFlow<BrowserState> = focused
        .flatMapLatest { stateFlow(it ?: DEFAULT_KEY) }
        .stateIn(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), SharingStarted.Eagerly, BrowserState())

    /** [conversationId]'s chat is on screen: the full-screen browser shows its tabs. */
    fun focus(conversationId: String) {
        focused.value = conversationId
    }

    /**
     * Shows the user's own browsing, which belongs to no chat (the browser opened from the Workspace).
     * Returns whose browser was shown before, to give back with [restoreFocus].
     */
    fun focusStandalone(): String? = focused.value.also { focused.value = STANDALONE }

    fun restoreFocus(previous: String?) {
        if (focused.value == STANDALONE) focused.value = previous
    }

    // ---- Take over, hand back and the address bar (the user drives) ---------------------------------

    /**
     * The user takes the browser of the chat on screen: that chat's browser calls wait (at most
     * [BrowserControl.WAIT_MS]) instead of racing their taps, and nothing on the page reaches the model
     * until they hand it back. Refs from earlier snapshots are void from now on. False with no chat on
     * screen, in the user's own browsing, or when they already have it.
     *
     * [conversationId] is the chat whose browser the caller shows (the focused one when null). The caller keeps
     * it for [handBack]: the focus may move to another chat meanwhile (#340).
     */
    fun takeOver(conversationId: String? = focused.value): Boolean {
        val key = conversationId?.takeIf { it != STANDALONE } ?: return false
        if (!control.takeOver(key)) return false
        handOvers.end(key, CodeEnd.OPENED)
        sessionsBook.begin(key)
        sessionsBook.userTookOver(key)
        return true
    }

    /**
     * The user hands chat [conversationId]'s browser back (the one they took, not whichever chat is focused
     * now, #340). [noted]: they left a note, sent as their own message by the caller before this. Main thread (it resets the tabs' last snapshots, so the next one is shown in full).
     */
    fun handBack(conversationId: String, noted: Boolean) {
        val key = conversationId
        control.handBack(key, noted) ?: return
        sessionsBook.end(key)
        sessionsBook.userTookOver(key)
        sessions[key]?.tabs?.forEach { it.lastBody = null; it.lastUrl = null }
    }

    /**
     * Opens what the user typed in the address bar, in the browser on screen; the hosts it names count
     * as named in that chat ([addressBarHosts]). Returns why when it can't be opened, which the screen words.
     */
    suspend fun userOpen(input: String): AddressRefusal? {
        val target = try {
            AddressInput.parse(input)
        } catch (e: AddressRefusedException) {
            return e.refusal
        }
        target?.let { openTyped(it) }
        return null
    }

    /** Opens [target] from the address bar in the browser on screen, noting the hosts it names. */
    private suspend fun openTyped(target: AddressInput.Target) {
        val key = focused.value ?: DEFAULT_KEY
        if (key != STANDALONE && key != DEFAULT_KEY && target.named.isNotEmpty()) {
            typedHosts.getOrPut(key) { ConcurrentHashMap.newKeySet() } += target.named
        }
        withContext(Dispatchers.Main) {
            val s = session(key)
            val tab = s.active ?: newTab(s, null, force = true).also(::activate)
            tab.view.loadUrl(target.url)
        }
    }

    /** The user's back, forward, reload and stop for the page on screen. */
    suspend fun userNavigate(action: UserNavigation) = withContext(Dispatchers.Main) {
        val view = sessions[focused.value ?: DEFAULT_KEY]?.active?.view ?: return@withContext
        when (action) {
            UserNavigation.BACK -> if (view.canGoBack()) view.goBack()
            UserNavigation.FORWARD -> if (view.canGoForward()) view.goForward()
            UserNavigation.RELOAD -> view.reload()
            UserNavigation.STOP -> view.stopLoading()
        }
    }

    /**
     * Scrolls the page on screen by [dy] pixels for a user who is looking while Locus waits for their
     * answer (an approval or question shown over the full-screen browser). Only the page's own scroll,
     * like the user's finger: no taps reach the page, so nothing the agent planned is raced.
     */
    suspend fun userScroll(dy: Int) = withContext(Dispatchers.Main) {
        val key = focused.value?.takeIf { it != STANDALONE } ?: return@withContext
        sessions[key]?.active?.view?.scrollBy(0, dy)
    }

    /**
     * Hosts the user typed into the address bar while [conversationId]'s browser was on screen. Taint
     * trusts them like hosts typed in the chat (AgentRunner adds them to the run's trusted hosts). Kept
     * in memory, like the tabs themselves.
     */
    fun addressBarHosts(conversationId: String): Set<String> = typedHosts[conversationId]?.toSet().orEmpty()

    /**
     * Runs one browser tool call under the takeover rule ([takeoverGate]): it waits while the user has
     * this chat's browser, and its result carries the hand-back notice.
     */
    internal suspend fun underControl(afterWait: (suspend () -> dev.locus.core.agent.ToolResult)?, run: suspend () -> dev.locus.core.agent.ToolResult) =
        takeoverGate(control, key(), afterWait, run)

    /** Whether the user has taken over the calling chat's browser (browser_login refuses then rather than wait). */
    internal suspend fun userHasControl(): Boolean = control.inControl(key())

    /** Inside a tool call: waits while the user has the calling chat's browser. UI calls never wait. */
    private suspend fun awaitAgentTurn(key: String) {
        if (currentCoroutineContext()[ToolCallContext] != null) control.await(key)
    }

    private val context = MutableContextWrapper(appContext)
    private val agentSource: String by lazy {
        SensitiveWords.forPageScript(appContext.assets.open("locus-agent.js").bufferedReader().use { it.readText() })
    }

    /** The helper as injected after the page's scripts (fallback): it doesn't know any tab's secret. */
    private val fallbackJs: String by lazy { agentSource.replace(PageReply.SECRET_PLACEHOLDER, "").replace(LoginCapture.SECRET_PLACEHOLDER, "") }

    private val refusalIds = java.util.concurrent.atomic.AtomicLong()

    /** Tells apart the page's jobs of two blob downloads started in the same millisecond. */
    private val blobIds = java.util.concurrent.atomic.AtomicLong()

    /** For work after a session's running call ([clearData]). */
    // Lazy: Dispatchers.Main doesn't exist in JVM tests that build the app graph, and only clearData needs it.
    private val main by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

    /** For work on the next pass of the main loop ([reload]). Lazy, like [main]. */
    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    /** When Locus last stopped the agent renderer because a page hung (#568), for the closed tabs' notes. Main thread. */
    private var rendererStoppedAt = 0L

    /** The WebView whose page hung when Locus last stopped the renderer: only its tab closes ([RendererHang.afterGone]). Main thread. */
    private var hungView: WebView? = null

    private val sessions = ConcurrentHashMap<String, Session>()
    private fun session(key: String): Session = sessions.getOrPut(key) { Session(key) }

    // Main thread only.
    private var nextTabId = 1L

    private class Tab(val session: Session, val opener: Tab?, val id: Long) {
        lateinit var view: WebView

        /** Known only to the helper copy registered at document start; see [PageReply]. */
        val secret = PageReply.newSecret()

        /**
         * Proves a "Save this login?" report came from that same copy ([LoginCapture]). Separate from
         * [secret], which every sealed answer carries and so a page can read; this one nothing returns (#571).
         */
        val loginSecret = PageReply.newSecret()
        var hasPage = false
        var pageLoad: CompletableDeferred<Unit>? = null

        /** Where the page browser_open is loading here may redirect to; null when no such call waits for this tab. */
        var redirects: OpenRedirects? = null

        /** The history entry [pageLoad] goes to, until a page starts loading for it ([PageLoads.withinPage]). */
        var awaitedEntry: String? = null

        /** Why the last main-frame load failed, set by the WebViewClient during a navigation. */
        var loadError: String? = null

        /** The same failure for the person looking at the tab; cleared when the next page starts. */
        var shownError: String? = null

        /** The last snapshot's element lines and URL, for describing what an action changed. */
        var lastBody: List<String>? = null
        var lastUrl: String? = null

        /** When this tab last got a fresh WebView after Locus stopped the renderer for another tab's page ([reload]). */
        var reloadedAt = 0L

        /** The stop ([rendererStoppedAt]) it was last reloaded for, and how many fresh WebViews it got for that one. */
        var reloadedForStop = 0L
        var reloadsThisStop = 0

        /** The dead WebView this tab waits to replace ([reload]); its own late gone notices are ignored. */
        var dead: WebView? = null

        val logs = PageLogs()
    }

    private class Dialog(val tab: Tab, val info: PendingDialog, val result: JsResult)

    /** One conversation's browser. Fields are main-thread only unless marked otherwise. */
    private inner class Session(val key: String) {
        val lock = Mutex()
        val state = stateFlow(key)
        val tabs = mutableListOf<Tab>()
        var active: Tab? = null

        /** [active]'s id, readable off the main thread (ref checks before a call). */
        @Volatile var activeId: Long? = null
        var dialog: Dialog? = null
        var handoff: CompletableDeferred<Unit>? = null
        val events = mutableListOf<String>()
        var lastAgentGesture = 0L
        var downloadsInFlight = 0
        var downloadsStarted = 0

        /** What its pages may still download ([DownloadBudget]); a page can start downloads on its own. */
        val downloadBudget = DownloadBudget()

        /**
         * Origins this chat opened with browser_open before its run read anything from outside, or that
         * the user named: a saved login may be filled there ([LoginRules.reachRefusal]). Any thread.
         */
        val vouched: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** Workspace files for the next file chooser the page opens (browser_upload through a button). */
        var pendingChooser: List<File>? = null

        /** The copies this session's file pickers were given, removed when its tabs close (#597). */
        val uploadSets = mutableListOf<File>()
        var chooserAnswered: CompletableDeferred<Unit>? = null

        fun event(text: String) = synchronized(events) {
            events += text
            if (events.size > MAX_EVENTS) events.removeAt(0)
        }
    }

    /** Shows a WebView in the screen that currently displays the browser (see [attach]), for session [displayKey]. */
    private var display: ((WebView) -> Unit)? = null
    private var displayKey: String? = null

    /**
     * The active tab's WebView of chat [conversationId]'s browser (the focused chat's when null, as in
     * the full-screen browser), for display in [activity]. [show] is called with the new view when that
     * session's active tab changes while this display is the latest to attach.
     */
    fun attach(activity: Activity, conversationId: String?, show: (WebView) -> Unit): WebView {
        context.baseContext = activity
        if (conversationId != null) focused.value = conversationId
        val s = session(conversationId ?: focused.value ?: DEFAULT_KEY)
        display = show
        displayKey = s.key
        handOvers.end(s.key, CodeEnd.OPENED)
        // The screen needs something to show even when every other chat is busy: don't refuse here.
        val view = (s.active ?: newTab(s, null, force = true).also(::activate)).view
        (view.parent as? ViewGroup)?.removeView(view)
        return view
    }

    fun detach(show: (WebView) -> Unit) {
        if (display === show) {
            display = null
            displayKey = null
            // No screen shows the browser now: the WebViews must not keep the closed activity alive (#340).
            context.baseContext = appContext
        }
    }

    /** User finished the handoff of chat [conversationId] on the browser screen (or dismissed it); its waiting call continues. */
    fun completeHandoff(conversationId: String) {
        sessions[conversationId]?.handoff?.complete(Unit)
    }

    /** The calling conversation's session key: its id in a tool call, else the chat on screen. */
    private suspend fun key(): String = currentCoroutineContext()[ToolCallContext]?.conversationId ?: focused.value ?: DEFAULT_KEY

    /** The calling conversation's browser state (its URL, tabs, dialog), for tool results and checks. */
    suspend fun current(): BrowserState = stateFlow(key()).value

    /**
     * Records the calling conversation's run policy. Kept after the call: a download its page starts
     * later is judged by it ([BrowserSessions.setReadOnly]).
     */
    suspend fun applyRunPolicy(readOnly: Boolean) = sessionsBook.setReadOnly(key(), readOnly)

    /**
     * Why refs from the caller's latest snapshot can't be used now (another tab is active, or there was
     * no snapshot), or null. Tools check it before asking the user to approve a call that would fail.
     */
    suspend fun refsProblem(): String? {
        val k = key()
        return (sessionsBook.checkRefs(k, sessions[k]?.activeId) as? BrowserSessions.RefCheck.Stale)?.message
    }

    /** browser_open of [origin] in a run that hadn't read outside content: the calling chat may get a saved login there. */
    suspend fun vouch(origin: String) {
        session(key()).vouched += origin
    }

    /** Whether the calling chat vouched for [origin] ([vouch]). */
    suspend fun isVouched(origin: String): Boolean = sessions[key()]?.vouched?.contains(origin) == true

    /** The calling chat's active tab's top-frame URL, by the WebView's own record; null without a page. */
    suspend fun activeUrl(): String? = action { active?.takeIf { it.hasPage }?.view?.url }

    /** What the page's sign-in fields are (never their values), for [LoginRules.plan]; null when the page didn't answer. */
    suspend fun loginForm(): LoginForm? = action {
        ensurePage()
        if (dialog != null) return@action null
        val reply = reply("__locus.loginForm()")
        (reply.value as? JsonObject)?.let { LoginForm.parse(it, reply) }
    }

    /**
     * Fills [plan]'s fields with the saved values, only if the page is still document [doc] on [origin]; the
     * helper checks every field again in the same call and fills all or none. Returns an error, or null.
     * The values are in the script text only; nothing that comes back carries them.
     */
    suspend fun fillLogin(origin: String, plan: LoginPlan, doc: String?, username: String?, password: String?, code: String?): String? = action {
        ensurePage()
        if (doc == null) return@action "Locus couldn't check this page, so it didn't fill anything."
        val planJson = "{username:${plan.usernameRef?.let(::quote) ?: "null"},password:${plan.passwordRef?.let(::quote) ?: "null"},code:${plan.codeRef?.let(::quote) ?: "null"}}"
        val values = "{username:${username?.let(::quote) ?: "null"},password:${password?.let(::quote) ?: "null"},code:${code?.let(::quote) ?: "null"}}"
        orDialog {
            val reply = reply(sameDocument(doc, "__locus.fillLogin(${quote(origin)}, $planJson, $values)"))
            if (!reply.verified) return@orDialog "Locus couldn't verify the page's answer, so the fill may not have happened. Take a new snapshot."
            (reply.value as? JsonObject)?.string("error")?.let { return@orDialog it }
            afterAction()
            null
        }
    }

    /** The codes the user gave the calling chat's page lately: nothing the model reads may carry them. */
    internal suspend fun givenCodes(): List<String> = handOvers.codes(key())

    /** The calling chat's page, for the code its user may type in Locus ([HandOvers]). */
    private val codePage = object : CodePage {
        override suspend fun onScreen(): Boolean = key().let { k -> withContext(Dispatchers.Main) { displayKey == k } }
        override suspend fun url(): String? = activeUrl()
        override suspend fun vouched(origin: String): Boolean = isVouched(origin)
        override suspend fun form(): LoginForm? = loginForm()

        // The offer is looked at on the main thread, where whatever ends it happens, in the pass that sends the script.
        override suspend fun fill(offer: CodeOffer, code: String): Boolean = action {
            val page = active?.takeIf { it.hasPage }?.view?.url
            if (dialog != null || offer.over != null || SiteOrigin.of(page) != offer.origin) return@action false
            val script = sameDocument(offer.doc, "__locus.fillCode(${quote(offer.origin)}, ${quote(offer.ref)}, ${quote(code)})")
            // A dialog the page opens while it takes the code: it's in, and the agent sees the dialog next.
            val filled = orDialog { reply(script).let { it.verified && (it.value as? JsonObject)?.string("ok") == "true" } } ?: true
            // The code is in, also when the page closes its window or crashes while it settles.
            try {
                if (filled) orDialog { afterAction() }
            } catch (_: ToolException) {
                // The agent finds the page as it is.
            }
            filled
        }
    }

    /** Loads [url], in a new tab when [newTab], following redirects as [rule] lets it; throws with an explanation when it can't be loaded. */
    suspend fun open(url: String, rule: RedirectRule, newTab: Boolean = false) = action {
        if (newTab && active?.hasPage == true) {
            if (tabs.size >= MAX_TABS) throw ToolException("$MAX_TABS tabs are open. Close one with browser_tabs first.")
            activate(newTab(this, null))
        }
        val tab = activeTab()
        val redirects = OpenRedirects(url, rule).also { tab.redirects = it }
        try {
            navigate { it.loadUrl(url) }
        } catch (e: ToolException) {
            if (redirects.stopped == null) throw e
        } finally {
            tab.redirects = null
        }
        // A server's redirect, or one the page made itself once it was there: then it can still be read.
        val open = tab.view?.url?.trimEnd('/') == redirects.at.trimEnd('/')
        redirects.stopped?.let { throw ToolException(if (open) "$it\nThe page at ${BrowserArgs.host(redirects.at)} is open: read it with browser_snapshot." else it) }
    }

    /** Whether [request], made while browser_open loads [tab], is a redirect it may not follow; the waiting call then says so. */
    private fun redirectStopped(tab: Tab, request: WebResourceRequest): Boolean {
        val redirects = tab.redirects ?: return false
        val stops = redirects.stops(request.url.toString(), byPerson = request.hasGesture())
        if (stops) {
            tab.loadError = redirects.stopped
            if (tab === tab.session.active) tab.session.state.update { it.copy(loading = false) }
            tab.pageLoad?.complete(Unit)
        }
        return stops
    }

    suspend fun back(): Boolean = action {
        val view = ensure()
        if (!view.canGoBack()) return@action false
        val entries = view.copyBackForwardList()
        val before = entries.getItemAtIndex(entries.currentIndex - 1)?.url
        navigate(toEntry = before) { it.goBack() }
        true
    }

    /** [toEntry]: the history entry's address when going to one, which may be within the page that is open. */
    private suspend fun Session.navigate(toEntry: String? = null, start: (WebView) -> Unit) {
        val tab = activeTab()
        tab.loadError = null
        tab.awaitedEntry = toEntry
        val load = CompletableDeferred<Unit>().also { tab.pageLoad = it }
        val downloads = downloadsStarted
        start(ensure())
        // A dialog shown while loading holds the page, and a file download never finishes loading a
        // page, so stop waiting for the load when either happens.
        withTimeoutOrNull(NAVIGATION_TIMEOUT_MS) { while (!load.isCompleted && dialog == null && downloadsStarted == downloads) delay(50) }
        // Reloaded in a fresh WebView meanwhile (another tab's page hung): not the page it asked for.
        tab.awaitedEntry = null
        PageLoads.check(load)
        tab.loadError?.let { throw ToolException(it) }
        if (tab.hasPage) orDialog { settle() }
        awaitDownloads()
    }

    /**
     * The page as text for the model. With [diff], a page that mostly didn't change since the last
     * snapshot is described by its changes only (see [SnapshotFormat.afterAction]). The refs in it
     * belong to this tab and document from now on ([BrowserSessions.snapshotTaken]).
     */
    suspend fun describe(all: Boolean = false, diff: Boolean = false): String = action {
        ensurePage()
        dialog?.let { return@action dialogNote(it.info) }
        val tab = activeTab()
        val snap = pageSnapshot(all)
        // A saved login for exactly this page's origin, by the WebView's record of the top frame (never the page's word).
        val origin = dev.locus.core.model.SiteOrigin.of(tab.view.url)
        val saved = origin?.takeIf { (snap.loginForm || snap.otpField) && runCatching { logins.forOrigin(it) }.getOrNull() != null }
        val context = context().copy(savedLogin = saved)
        val text = if (diff) {
            SnapshotFormat.afterAction(tab.lastBody, tab.lastUrl, snap, context)
        } else {
            SnapshotFormat.lines(snap, context).joinToString("\n")
        }
        tab.lastBody = SnapshotFormat.body(snap)
        tab.lastUrl = snap.url
        record(tab, snap, context)
        text
    }

    /**
     * Keeps what the page looked like at this call for the user ([BrowserPages]): the whole snapshot (the
     * result may be only its changes) and, when the browser is on screen, a small picture of the viewport.
     * A side record only: what [describe] returns to the model is computed before and isn't touched.
     * Saved-login secrets are taken out of the text as they are from every result; when the logins can't
     * be read, nothing is kept.
     */
    private suspend fun Session.record(tab: Tab, snap: PageSnapshot, context: BrowserContext) {
        val call = currentCoroutineContext()[ToolCallContext] ?: return
        val view = tab.view
        val text = SnapshotFormat.lines(snap, context).joinToString("\n")
        val url = view.url ?: snap.url
        val title = view.title ?: snap.title
        val live = view.isAttachedToWindow && view.isShown && view.windowVisibility == android.view.View.VISIBLE && view.width > 0 && view.height > 0
        val codes = handOvers.codes(key)
        // A picture can't be scrubbed: none while the page may show a code the user typed for it.
        val picture = if (live && codes.isEmpty()) runCatching { painted(view, RECORD_PAINT_MS); smallPicture(view) }.getOrNull() else null
        val at = clock()
        io.launch {
            try {
                val scrubber = runCatching { LoginScrubber.of(logins.all(), at / 1000, codes) }.getOrNull() ?: return@launch
                val jpeg = picture?.let { b ->
                    java.io.ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, BrowserPages.PICTURE_QUALITY, it) }.toByteArray()
                }
                val record = PageRecord(
                    url = scrubber.scrub(url), title = scrubber.scrub(title), at = at, text = scrubber.scrub(text),
                    pictureWidth = picture?.width ?: 0, pictureHeight = picture?.height ?: 0,
                )
                pages.save(call.conversationId, call.callId, record, jpeg)
            } catch (_: Exception) {
                // A record is a convenience for the user; the call's result is already the model's.
            } finally {
                picture?.recycle()
            }
        }
    }

    /** The viewport drawn at most [BrowserPages.PICTURE_WIDTH] pixels wide. */
    private fun smallPicture(view: WebView): Bitmap {
        val scale = minOf(1f, BrowserPages.PICTURE_WIDTH.toFloat() / view.width)
        val w = (view.width * scale).roundToInt().coerceAtLeast(1)
        val h = (view.height * scale).roundToInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        canvas.scale(scale, scale)
        drawViewport(view, canvas)
        return bitmap
    }

    // ---- Element picker (docs/design/browser.md, "Element picker") -----------------------------------

    /** An element the user picked and attached to their next message in a chat, with the note the model gets. */
    data class AttachedPick(val element: PickedElement, val note: String)

    private val picks = MutableStateFlow<Map<String, AttachedPick>>(emptyMap())

    /** Elements attached to each chat's next message, by chat id. In memory only, like the tabs. */
    val attachedPicks: StateFlow<Map<String, AttachedPick>> = picks.asStateFlow()

    /**
     * What the user tapped at ([fx], [fy]), fractions of the page's viewport, in the full-screen browser's
     * page (the focused chat's active tab). A read only: the page helper hit-tests, gives the element a ref
     * in the snapshot's namespace and describes it; nothing is added to the page, no listener stays behind,
     * and the tap itself never reaches the page. Waits for a tool call on that page to finish first.
     */
    suspend fun pickAt(fx: Float, fy: Float): PickOutcome {
        val key = focused.value?.takeIf { it != STANDALONE } ?: return PickOutcome.Failed(PickFailure.NotNow)
        val s = sessions[key] ?: return PickOutcome.Failed(PickFailure.NotNow)
        val x = fx.coerceIn(0f, 1f)
        val y = fy.coerceIn(0f, 1f)
        return s.lock.withLock {
            withContext(Dispatchers.Main) {
                val tab = s.active?.takeIf { it.hasPage } ?: return@withContext PickOutcome.Failed(PickFailure.NotNow)
                if (s.dialog != null) return@withContext PickOutcome.Failed(PickFailure.NoAnswer)
                val reply = try {
                    s.reply("__locus.pickAt($x, $y)", tab)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@withContext PickOutcome.Failed(PickFailure.NoAnswer)
                }
                // Only the helper Locus put in the page at its start may answer: a page's own __locus can't hand over a ref.
                if (!reply.verified) return@withContext PickOutcome.Failed(PickFailure.NoAnswer)
                val obj = reply.value as? JsonObject
                PickedElement.failure(obj)?.let { return@withContext PickOutcome.Failed(it) }
                val element = PickedElement.parse(obj ?: return@withContext PickOutcome.Failed(PickFailure.NoAnswer), tab.view.url.orEmpty(), tab.view.title.orEmpty())
                    ?: return@withContext PickOutcome.Failed(PickFailure.NoAnswer)
                PickOutcome.Picked(element)
            }
        }
    }

    /** The chat the full-screen browser shows, or null in the user's own browsing (no chat to attach to). */
    fun pickChat(): String? = focused.value?.takeIf { it != STANDALONE && it != DEFAULT_KEY }

    /**
     * Attaches [element] to chat [conversationId]'s next message (replacing an earlier one). The note is made
     * now, with saved-login secrets taken out of the page's words; false when the logins can't be read.
     */
    suspend fun attachPick(conversationId: String, element: PickedElement): Boolean {
        val scrubber = runCatching { LoginScrubber.of(logins.all(), clock() / 1000, handOvers.codes(conversationId)) }.getOrNull() ?: return false
        val note = element.forModel(scrubber::scrub)
        picks.update { it + (conversationId to AttachedPick(element, note)) }
        return true
    }

    /** Removes the element attached to [conversationId]'s next message (the composer's ✕, or after sending). */
    fun clearPick(conversationId: String) {
        picks.update { it - conversationId }
    }

    /** Elements and text passages matching [query] anywhere on the page. */
    suspend fun find(query: String): String = action {
        ensurePage()
        val snap = pageSnapshot(all = true)
        val passages = (js("__locus.findText(${quote(query)}, 10)") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        SnapshotFormat.find(snap, query, passages)
    }

    private suspend fun Session.pageSnapshot(all: Boolean): PageSnapshot {
        val reply = reply("__locus.snapshot($all)")
        val obj = reply.value as? JsonObject
            ?: throw ToolException("The page did not return a snapshot (it may still be loading). Try browser_wait, then browser_snapshot.")
        sessionsBook.snapshotTaken(key, activeTab().id, reply.doc)
        return PageSnapshot.parse(obj)
    }

    private fun Session.context(): BrowserContext {
        val view = ensure()
        return BrowserContext(
            backSteps = view.copyBackForwardList().currentIndex.coerceAtLeast(0),
            tabCount = tabs.size,
            activeTab = tabs.indexOf(active).coerceAtLeast(0),
            dialog = dialog?.info?.let { "${it.type} \"${SnapshotFormat.clip(it.message, 120)}\"" },
        )
    }

    /**
     * The document refs from the latest snapshot belong to, after checking they are this tab's; throws
     * with what to do when they aren't. Actions pass it to [sameDocument], so a page that navigated since
     * the snapshot refuses in the same script call. Null on a page whose helper isn't verified.
     */
    private fun Session.refDoc(): String? = when (val check = sessionsBook.checkRefs(key, activeId)) {
        is BrowserSessions.RefCheck.Ok -> check.doc
        is BrowserSessions.RefCheck.Stale -> throw ToolException(check.message)
    }

    /** Facts about [ref] for deciding whether acting on it must be confirmed; null when it's gone or stale. */
    suspend fun inspect(ref: String): ElementFacts? = action {
        ensurePage()
        if (dialog != null) return@action null
        val doc = runCatching { refDoc() }.getOrElse { return@action null }
        val reply = reply(sameDocument(doc, "__locus.inspect(${quote(ref)})"))
        val obj = reply.value as? JsonObject ?: return@action null
        if (obj["error"] != null) null else ElementFacts.parse(obj, reply)?.scrubbed(key)
    }

    /** Its label goes into approval cards, notifications and the audit log: without a code the user gave this page. */
    private fun ElementFacts.scrubbed(key: String): ElementFacts = LoginScrubber(emptyList(), handOvers.codes(key)).let { copy(label = it.scrub(label), fullLabel = it.scrub(fullLabel)) }

    /** Facts about the focused element, for key presses. */
    suspend fun inspectFocused(): ElementFacts? = action {
        ensurePage()
        if (dialog != null) return@action null
        val reply = reply("__locus.inspectFocused()")
        (reply.value as? JsonObject)?.let { ElementFacts.parse(it, reply)?.scrubbed(key) }
    }

    /**
     * Clicks an element. It is scrolled into view and must hold still, be enabled and not be covered.
     * When the browser is on screen a real touch is sent (pages treat it as a trusted event);
     * otherwise the click is dispatched from script.
     */
    suspend fun click(ref: String): String? = action {
        ensurePage()
        clickNow(ref, refDoc())
    }

    private suspend fun Session.clickNow(ref: String, doc: String?): String? {
        val view = ensure()
        val rect = actionable(ref, doc) ?: return "Could not locate $ref. Take a new snapshot."
        rect.string("error")?.let { return it }
        rect.string("covered")?.let {
            val layer = rect.string("layer")
            return when {
                layer == null -> "$ref is covered by $it. Close or answer that first (often a cookie banner, menu or dialog), or scroll, then try again."
                layer == "page" -> "$ref is behind an open menu or overlay ($it). Pick an option in it, or press Escape to close it, then try again."
                else -> "$ref is behind the menu [$layer] opened ($it). Pick an option in it, or press Escape to close it, then try again."
            }
        }
        val onScreen = view.isAttachedToWindow && view.isShown && view.width > 0 && rect.string("outside") != "true"
        markAgentGesture()
        return orDialog {
            if (onScreen) {
                // CSS pixels to view pixels; also right for zoomed-out desktop pages.
                val ratio = view.width / (rect.string("vw")?.toFloatOrNull()?.takeIf { it > 0 } ?: (view.width / view.resources.displayMetrics.density))
                tap(view, (rect.string("x")?.toFloatOrNull() ?: 0f) * ratio, (rect.string("y")?.toFloatOrNull() ?: 0f) * ratio)
            } else {
                (js(sameDocument(doc, "__locus.click(${quote(ref)})")) as? JsonObject)?.string("error")?.let { return@orDialog it }
            }
            afterAction()
            null
        }
    }

    /**
     * Playwright's actionability wait (playwright.dev/docs/actionability): the element must be visible,
     * stable and the hit target at the tap point. A menu still sliding open, an overlay fading out or a
     * list re-rendering usually passes within a moment, so a covered or hidden element is retried for
     * up to [ACTIONABLE_WAIT_MS] before the error is reported.
     */
    private suspend fun Session.actionable(ref: String, doc: String?): JsonObject? {
        var waited = 0L
        while (true) {
            val rect = stableRect(ref, doc) ?: return null
            val retry = rect.string("covered") != null || rect.string("error")?.contains("not visible") == true
            if (!retry || waited >= ACTIONABLE_WAIT_MS) return rect
            delay(ACTIONABLE_STEP_MS)
            waited += ACTIONABLE_STEP_MS
        }
    }

    /** The element's position once it stops moving (animations, lazy layout), up to a few tries. */
    private suspend fun Session.stableRect(ref: String, doc: String?): JsonObject? {
        var last: JsonObject? = null
        repeat(5) {
            val now = js(sameDocument(doc, "__locus.rect(${quote(ref)})")) as? JsonObject ?: return last
            if (now["error"] != null) return now
            val prev = last
            if (prev != null && near(prev, now)) return now
            last = now
            delay(80)
        }
        return last
    }

    private fun near(a: JsonObject, b: JsonObject): Boolean = listOf("x", "y").all { k ->
        val p = a.string(k)?.toFloatOrNull() ?: return false
        val q = b.string(k)?.toFloatOrNull() ?: return false
        kotlin.math.abs(p - q) < 1f
    }

    /**
     * Types into [ref]. The page refuses when it is no longer the document [doc] (the one its facts were
     * checked on), or the latest snapshot's, in the same script call that types.
     */
    suspend fun type(ref: String, text: String, submit: Boolean, doc: String? = null): String? = action {
        ensurePage()
        val expected = refDoc() ?: doc
        if (submit) markAgentGesture()
        orDialog {
            val result = js(sameDocument(expected, "__locus.type(${quote(ref)}, ${quote(text)}, $submit)")) as? JsonObject
            result?.string("error")?.let { return@orDialog it }
            afterAction()
            null
        }
    }

    /**
     * Chooses [value] in the dropdown [ref], native or custom ([DropdownSelect]). A dialog the page opens
     * along the way ends it as done; the snapshot that follows shows the dialog.
     */
    suspend fun select(ref: String, value: String): DropdownSelect.Outcome = action {
        ensurePage()
        val doc = refDoc()
        val session = this
        val page = object : DropdownPage {
            override suspend fun start(ref: String, value: String) = session.js(sameDocument(doc, "__locus.selectStart(${quote(ref)}, ${quote(value)})")) as? JsonObject

            override suspend fun find(ref: String, value: String, fresh: Boolean) =
                session.js(sameDocument(doc, "__locus.selectFind(${quote(ref)}, ${quote(value)}, $fresh)")) as? JsonObject

            override suspend fun click(ref: String) = session.clickNow(ref, doc)

            override suspend fun check(ref: String, text: String) = session.js(sameDocument(doc, "__locus.selectCheck(${quote(ref)}, ${quote(text)})")) as? JsonObject

            override suspend fun settle() = session.afterAction()

            override suspend fun pause(ms: Long) = delay(ms)
        }
        markAgentGesture()
        val outcome = orDialog { DropdownSelect.run(page, ref, value) } ?: DropdownSelect.Outcome.Done("The page opened a dialog.")
        orDialog { afterAction() }
        outcome
    }

    /** Fills several fields; returns one line per field that failed (empty when all worked). [doc]: see [type]. */
    suspend fun fill(fields: List<Pair<String, String>>, doc: String? = null): List<String> = action {
        ensurePage()
        val expected = refDoc() ?: doc
        val failed = mutableListOf<String>()
        orDialog {
            fields.forEach { (ref, value) ->
                (js(sameDocument(expected, "__locus.fill(${quote(ref)}, ${quote(value)})")) as? JsonObject)?.string("error")?.let(failed::add)
            }
            afterAction()
        }
        failed
    }

    suspend fun pressKey(key: String) = action {
        ensurePage()
        markAgentGesture()
        orDialog {
            js("__locus.key(${quote(key)})")
            afterAction()
        }
    }

    /** Returns a note for the model (already at the bottom, …) or throws with what went wrong. */
    suspend fun scroll(direction: String, ref: String?): String? = action {
        ensurePage()
        val expression = "__locus.scroll(${quote(direction)}, ${ref?.let(::quote) ?: "null"})"
        val result = js(if (ref != null) sameDocument(refDoc(), expression) else expression) as? JsonObject
        result?.string("error")?.let { throw ToolException(it) }
        delay(400)
        result?.string("note")
    }

    /**
     * Waits until [text] appears (or, with [gone], disappears), or simply pauses when both are null.
     * Returns whether the condition was met within [seconds].
     */
    suspend fun waitFor(text: String?, gone: String?, seconds: Int): Boolean {
        val target = text ?: gone
        if (target == null) {
            delay(seconds * 1000L)
            return true
        }
        return withTimeoutOrNull(seconds * 1000L) {
            while (true) {
                val present = action {
                    ensurePage()
                    (js("__locus.hasText(${quote(target)})") as? JsonPrimitive)?.contentOrNull == "true"
                }
                if (present == (text != null)) break
                delay(300)
            }
            true
        } ?: false
    }

    /** The current page's HTML, for readable-text extraction. */
    suspend fun html(): String = action {
        ensurePage()
        js("document.documentElement.outerHTML").stringOrEmpty()
    }

    /** The caller's active tab's console messages and failed requests since its page loaded. */
    suspend fun logs(kind: String, errorsOnly: Boolean): String {
        awaitAgentTurn(key())
        val tab = sessions[key()]?.active ?: throw ToolException("No page is open. Use browser_open first.")
        val (entries, dropped) = tab.logs.snapshot()
        return PageLogs.format(entries, dropped, kind, errorsOnly)
    }

    /** Saves the page as an MHTML web archive at [file]. */
    suspend fun saveArchive(file: File) = action {
        ensurePage()
        // WebView writes the archive by path, which would follow a link a Linux program put in the
        // workspace; it writes into Locus's cache instead, and the copy goes in without following one.
        val dir = File(appContext.cacheDir, "archives").apply { mkdirs() }
        val temp = File.createTempFile("page", ".mht", dir)
        try {
            val saved = CompletableDeferred<String?>()
            ensure().saveWebArchive(temp.absolutePath, false) { saved.complete(it) }
            withTimeoutOrNull(SAVE_TIMEOUT_MS) { saved.await() } ?: throw ToolException("The page could not be saved as an archive.")
            withContext(Dispatchers.IO) { workspace.write(file) { out -> temp.inputStream().use { it.copyTo(out) } } }
        } finally {
            temp.delete()
        }
    }

    /**
     * Saves the page as a PNG at [file]: the viewport (what the browser shows), or with [fullPage] the
     * page from the top, scrolled through and stitched, within [CapturePlan]'s caps. Returns what the
     * image shows, for the model.
     */
    suspend fun screenshot(file: File, fullPage: Boolean = false): String = action {
        ensurePage()
        val view = ensure()
        if (view.width <= 0 || view.height <= 0) throw ToolException("The browser has no size yet; open a page first.")
        val (bitmap, summary) = drawable(view) {
            try {
                if (fullPage) captureFullPage(view) else captureViewport(view)
            } catch (_: OutOfMemoryError) {
                throw ToolException("Not enough memory for this screenshot. Try again without full_page.")
            }
        }
        try {
            // Never through a link a Linux program left at the name or on the way (Workspace.write).
            withContext(Dispatchers.IO) { workspace.write(file) { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        } finally {
            bitmap.recycle()
        }
        summary
    }

    /**
     * Runs [block] once the view can draw a current frame. A view on a visible screen draws as it is.
     * Otherwise it's lent an [OffscreenWindow] for the capture: once detached, a WebView only repeats
     * its last frame (and, laid out larger since, leaves the rest blank). A WebView that was never
     * attached does draw off screen, but nothing confirms when a frame is current
     * (postVisualStateCallback answers after a draw in a window), so it goes the same way.
     * Refuses rather than save a stale or blank picture.
     */
    private suspend fun <T> drawable(view: WebView, block: suspend () -> T): T {
        val live = view.isAttachedToWindow && view.isShown && view.windowVisibility == android.view.View.VISIBLE
        if (live) {
            painted(view)
            return block()
        }
        val window = try {
            OffscreenWindow.open(appContext, view)
        } catch (e: Exception) {
            throw ToolException(
                "The browser can't draw while it's off screen on this phone (${e.javaClass.simpleName}). " +
                    "Ask the user to open the browser panel in the chat, then try again.",
            )
        }
        try {
            if (!painted(view, PAINT_TIMEOUT_OFFSCREEN_MS)) {
                throw ToolException("The browser didn't draw the page off screen in time. Ask the user to open the browser panel in the chat, then try again.")
            }
            return block()
        } finally {
            window.close()
        }
    }

    /** Waits until the page's current state has been drawn (WebView.postVisualStateCallback). */
    private suspend fun painted(view: WebView, timeoutMs: Long = PAINT_TIMEOUT_MS): Boolean {
        val done = CompletableDeferred<Unit>()
        view.postVisualStateCallback(
            SystemClock.uptimeMillis(),
            object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) {
                    done.complete(Unit)
                }
            },
        )
        return withTimeoutOrNull(timeoutMs) { done.await() } != null
    }

    private fun captureViewport(view: WebView): Pair<Bitmap, String> {
        val plan = CapturePlan.viewport(view.width, view.height)
        val bitmap = Bitmap.createBitmap(plan.outWidth, plan.outHeight, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        canvas.scale(plan.scale, plan.scale)
        drawViewport(view, canvas)
        return bitmap to plan.describe(view.scrollY)
    }

    /**
     * Scrolls the window through the page a viewport at a time and draws each one into a single
     * bitmap. Fixed and sticky bars (headers, cookie banners) are hidden after the first viewport so
     * they don't repeat down the image; the page's scroll position and styles are restored after.
     */
    private suspend fun Session.captureFullPage(view: WebView): Pair<Bitmap, String> {
        val w = view.width
        val h = view.height
        val metrics = js(
            "({sh: Math.max(document.documentElement.scrollHeight, document.body ? document.body.scrollHeight : 0), " +
                "ih: window.innerHeight, x: window.scrollX, y: window.scrollY})",
        ) as? JsonObject ?: throw ToolException("The page didn't report its size.")
        val innerHeight = metrics.string("ih")?.toDoubleOrNull()?.takeIf { it > 0 } ?: throw ToolException("The page didn't report its size.")
        val cssScrollHeight = metrics.string("sh")?.toDoubleOrNull() ?: innerHeight
        // Physical pixels per CSS pixel, page zoom included.
        val ratio = h / innerHeight
        val plan = CapturePlan.fullPage(w, h, (cssScrollHeight * ratio).toInt())
        val startX = metrics.string("x")?.toDoubleOrNull() ?: 0.0
        val startY = metrics.string("y")?.toDoubleOrNull() ?: 0.0
        val out = Bitmap.createBitmap(plan.outWidth, plan.outHeight, Bitmap.Config.ARGB_8888)
        val viewport = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } catch (e: OutOfMemoryError) {
            out.recycle()
            throw e
        }
        try {
            val canvas = android.graphics.Canvas(out)
            canvas.drawColor(android.graphics.Color.WHITE)
            canvas.scale(plan.scale, plan.scale)
            val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
            val tileCanvas = android.graphics.Canvas(viewport)
            plan.tiles.forEachIndexed { i, target ->
                if (i == 1) js(HIDE_FIXED_JS)
                val at = scrollForCapture(view, target / ratio, ratio)
                if (!painted(view)) throw ToolException("The page didn't redraw while scrolling. Try again, or save without full_page.")
                drawViewport(view, tileCanvas)
                // This viewport covers [at, at + h) of the page; a later one overwrites any overlap.
                val rows = minOf(h, plan.sourceHeight - at)
                if (rows > 0) {
                    canvas.drawBitmap(
                        viewport,
                        android.graphics.Rect(0, 0, w, rows),
                        android.graphics.RectF(0f, at.toFloat(), w.toFloat(), (at + rows).toFloat()),
                        paint,
                    )
                }
            }
        } catch (e: Throwable) {
            out.recycle()
            throw e
        } finally {
            viewport.recycle()
            runCatching { js(RESTORE_FIXED_JS) }
            runCatching { js("(window.scrollTo({left: $startX, top: $startY, behavior: 'instant'}), true)") }
        }
        return out to plan.describe()
    }

    /**
     * Scrolls the window to [cssY] and waits until the view's own scroll offset (what [drawViewport]
     * draws at) has caught up. Returns that offset in physical pixels.
     */
    private suspend fun Session.scrollForCapture(view: WebView, cssY: Double, ratio: Double): Int {
        val reached = js("(window.scrollTo({left: window.scrollX, top: $cssY, behavior: 'instant'}), window.scrollY)")
            .stringOrEmpty().toDoubleOrNull() ?: return view.scrollY
        val expected = (reached * ratio).roundToInt()
        withTimeoutOrNull(SCROLL_SYNC_TIMEOUT_MS) {
            while (abs(view.scrollY - expected) > 2) delay(50)
        }
        delay(TILE_SETTLE_MS)
        return view.scrollY
    }

    /**
     * Draws the viewport at the canvas origin, on white (what a browser shows behind a transparent
     * page; transparent pixels look like an empty area in an image viewer, especially in dark mode).
     *
     * The translate matters: WebView's software draw adds the scroll offset back
     * (SoftwareCanvasHolder translates by it) because the framework translates a child by -scroll
     * before drawing it. Drawing a scrolled WebView without it moves the page down by the scroll
     * offset, leaving the top blank and the rest cut off.
     */
    private fun drawViewport(view: WebView, canvas: android.graphics.Canvas) {
        canvas.drawColor(android.graphics.Color.WHITE)
        canvas.save()
        canvas.translate(-view.scrollX.toFloat(), -view.scrollY.toFloat())
        view.draw(canvas)
        canvas.restore()
    }

    // ---- Files ------------------------------------------------------------------------------------

    /**
     * Gives workspace [files] to the page. A file input (the element, one inside or labelling it, or
     * the form's) gets them directly, which needs no file picker; otherwise [ref] is clicked and the
     * file picker it opens is answered with them. Returns what happened.
     */
    suspend fun upload(ref: String, files: List<File>): String = action {
        ensurePage()
        val doc = refDoc()
        val target = js(sameDocument(doc, "__locus.uploadTarget(${quote(ref)})")) as? JsonObject ?: throw ToolException("Could not reach $ref. Take a new snapshot.")
        target.string("error")?.let { throw ToolException(it) }
        if (target.string("none") == "true") return@action uploadThroughChooser(ref, doc, files)
        val input = target.string("ref") ?: throw ToolException("Could not reach the file input.")
        if (files.size > 1 && target.string("multiple") != "true") {
            throw ToolException("This file input takes one file. Upload them one at a time, or look for another input.")
        }
        // Every step only into the snapshot's document (#571): a page that navigated between files gets none of
        // their bytes. The helper keeps them out of the page's reach, and they are dropped if anything fails.
        val uploadTab = active
        // Read now, after the approval, never through a link (#597).
        val contents = withContext(Dispatchers.IO) { uploads.read(files) }
        val ids = files.indices.map { i -> "up${SystemClock.uptimeMillis()}x$i" }
        val idList = ids.joinToString(",", "[", "]") { quote(it) }
        try {
            val specs = files.mapIndexed { i, file ->
                val id = ids[i]
                uploadStep(sameDocument(doc, "__locus.fileStart(${quote(id)})"))
                val data = withContext(Dispatchers.IO) { android.util.Base64.encodeToString(contents[i], android.util.Base64.NO_WRAP) }
                data.chunked(UPLOAD_CHUNK_CHARS).forEach { uploadStep(sameDocument(doc, "__locus.fileChunk(${quote(id)}, ${quote(it)})")) }
                "{\"id\":${quote(id)},\"name\":${quote(file.name)},\"type\":${quote(mimeOf(file))}}"
            }
            // Same document as the snapshot: a page that navigated meanwhile gets nothing.
            uploadStep(sameDocument(doc, "__locus.fileSet(${quote(input)}, [${specs.joinToString(",")}])"))
        } catch (e: Exception) {
            if (e !is kotlinx.coroutines.CancellationException && uploadTab != null && uploadTab in tabs) {
                runCatching { js("window.__locus && __locus.fileDrop($idList)", uploadTab) }
            }
            throw e
        }
        orDialog { afterAction() }
        "Attached ${files.joinToString { it.name }} to the file input [$input]."
    }

    /** One upload call; the helper's error (the page changed, the input went away) ends the upload. */
    private suspend fun Session.uploadStep(expression: String) {
        (js(expression) as? JsonObject)?.string("error")?.let { throw ToolException(it) }
    }

    private suspend fun Session.uploadThroughChooser(ref: String, doc: String?, files: List<File>): String {
        val answered = CompletableDeferred<Unit>()
        // The picker gets Locus's own copies, read now through the workspace: WebView opens what it's given by path (#597).
        val copies = withContext(Dispatchers.IO) { uploads.copies(files) }
        uploadSets += copies.set
        pendingChooser = copies.files
        chooserAnswered = answered
        try {
            clickNow(ref, doc)?.let { throw ToolException(it) }
            withTimeoutOrNull(CHOOSER_WAIT_MS) { answered.await() }
                ?: throw ToolException(
                    "$ref didn't open a file picker. Look for the page's file input (role file-upload in a full snapshot) or an upload button, and use that ref.",
                )
        } finally {
            pendingChooser = null
            chooserAnswered = null
        }
        orDialog { afterAction() }
        return "Picked ${files.joinToString { it.name }} in the file picker that $ref opened."
    }

    private fun mimeOf(file: File): String =
        android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream"

    /** Why a download of [length] bytes isn't saved (for the model, and the kind for the user), or null when it may be. */
    private fun Session.downloadRefusal(length: Long): Pair<String, RefusedDownload.Reason>? {
        val policy = sessionsBook.downloadRefusal(key, userOwned = key == STANDALONE)
        return when {
            policy != null -> policy to RefusedDownload.Reason.NO_WRITE
            length > Transfers.MAX_DOWNLOAD_BYTES ->
                "it is ${readableSize(length)}, over the ${readableSize(Transfers.MAX_DOWNLOAD_BYTES)} limit" to RefusedDownload.Reason.TOO_BIG
            else -> downloadBudget.refusal(length)?.let { it to RefusedDownload.Reason.LIMIT }
        }
    }

    /**
     * A page started a download (a link, a button, or browser_open of a file): save it into the
     * workspace, if the conversation that owns the tab may write ([BrowserSessions.downloadsAllowed]),
     * judged now, when it starts, not when some tool call began or ended.
     */
    private fun download(tab: Tab, url: String, userAgent: String?, disposition: String?, mime: String?, length: Long) {
        val s = tab.session
        // Counted even when refused: the navigation that led here stops waiting for a page either way.
        s.downloadsStarted++
        var name = Transfers.sanitize(android.webkit.URLUtil.guessFileName(url, disposition, mime))
        if ('.' !in name) name += Transfers.extensionFor(mime.orEmpty())
        val refused = s.downloadRefusal(length)
        if (refused != null) {
            s.event("Didn't download ${SnapshotFormat.clip(url, 120)}: ${refused.first}.")
            // The person looking at this browser hears it too, in their words (#572); the agent may not be running.
            s.state.update { it.copy(refusedDownload = RefusedDownload(refusalIds.incrementAndGet(), name, refused.second)) }
            return
        }
        s.downloadBudget.start()
        val referer = tab.view.url
        // data: and blob: addresses name no site; the page that made them does.
        val site = PickedElement.hostOf(if (url.startsWith("http")) url else referer.orEmpty())
        val cookieManager = cookies()
        s.downloadsInFlight++
        // Given back however the job ends, even cancelled before it ran, so the budget can't leak a slot.
        var written = 0L
        io.launch {
            val result = runCatching {
                downloadFolder.save(name, site) { file ->
                    when {
                        url.startsWith("data:") -> {
                            val bytes = Transfers.decodeDataUrl(url)?.first ?: throw IOException("it isn't valid data")
                            workspace.write(file) { it.write(bytes) }
                        }
                        url.startsWith("blob:") -> readBlob(tab, url, file)
                        else -> fetchTo(url, userAgent, { hop -> cookieManager.getCookie(hop) }, referer, file)
                    }
                }
            }
            written = result.getOrNull()?.length() ?: 0L
            withContext(Dispatchers.Main) {
                s.downloadsInFlight--
                result
                    .onSuccess { s.event("Downloaded ${workspace.relative(it)} (${readableSize(it.length())}) into the workspace. send_file gives it to the user.") }
                    .onFailure { s.event("The download of $name failed: ${it.message}") }
            }
        }.invokeOnCompletion { s.downloadBudget.finish(written) }
    }

    /** Each redirect hop gets its own cookies ([cookiesFor]) and only the page's origin as Referer (Transfers.openDownload). */
    private fun fetchTo(url: String, userAgent: String?, cookiesFor: (String) -> String?, referer: String?, file: File) {
        val connection = Transfers.openDownload(url, userAgent, referer, cookiesFor)
        try {
            connection.inputStream.use { input ->
                workspace.write(file) { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > Transfers.MAX_DOWNLOAD_BYTES) throw IOException("it is over the ${readableSize(Transfers.MAX_DOWNLOAD_BYTES)} limit")
                        output.write(buffer, 0, n)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    /** blob: URLs only exist inside the page that made them, so the page reads them for us. */
    private suspend fun readBlob(tab: Tab, url: String, file: File) {
        val s = tab.session
        val id = "dl${SystemClock.uptimeMillis()}x${blobIds.incrementAndGet()}"
        withContext(Dispatchers.Main) { s.js("__locus.readBlob(${quote(url)}, ${quote(id)})", tab) }
        var length = -1
        withTimeoutOrNull(BLOB_WAIT_MS) {
            while (length < 0) {
                val job = withContext(Dispatchers.Main) { s.js("__locus.job(${quote(id)})", tab) } as? JsonObject
                when (job?.string("state")) {
                    "done" -> length = job.string("length")?.toIntOrNull() ?: 0
                    "running" -> delay(200)
                    else -> throw IOException("the page could not read it (${job?.string("error") ?: "it is gone"}); try clicking the download again")
                }
            }
        } ?: throw IOException("the page took too long to hand it over")
        if (length.toLong() * 3 / 4 > Transfers.MAX_DOWNLOAD_BYTES) throw IOException("it is over the ${readableSize(Transfers.MAX_DOWNLOAD_BYTES)} limit")
        workspace.write(file) { out ->
            var start = 0
            while (start < length) {
                val chunk = withContext(Dispatchers.Main) { s.js("__locus.readChunk(${quote(id)}, $start, $BLOB_CHUNK_CHARS)", tab) }
                val text = (chunk as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (text.isEmpty()) throw IOException("the page stopped handing it over")
                out.write(android.util.Base64.decode(text, android.util.Base64.DEFAULT))
                start += text.length
            }
        }
        withContext(Dispatchers.Main) { runCatching { s.js("__locus.endJob(${quote(id)})", tab) } }
    }

    /** Lets an action's downloads finish, so its result can report them. */
    private suspend fun Session.awaitDownloads() {
        withTimeoutOrNull(DOWNLOAD_WAIT_MS) { while (downloadsInFlight > 0) delay(200) }
    }

    private fun cookies(): CookieManager =
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            androidx.webkit.ProfileStore.getInstance().getOrCreateProfile(PROFILE).cookieManager
        } else {
            CookieManager.getInstance()
        }

    // ---- Tabs -------------------------------------------------------------------------------------

    /** Makes tab [index] (0-based) of the caller's browser the active one. */
    suspend fun selectTab(index: Int) = action {
        val tab = tabs.getOrNull(index) ?: throw ToolException("There is no tab ${index + 1}; ${tabs.size} open.")
        activate(tab)
    }

    /** Closes tab [index] (0-based) of the caller's browser; the opener or the last tab becomes active. */
    suspend fun closeTab(index: Int) = action {
        val tab = tabs.getOrNull(index) ?: throw ToolException("There is no tab ${index + 1}; ${tabs.size} open.")
        close(tab)
    }

    private fun activate(tab: Tab) {
        val s = tab.session
        s.active = tab
        s.activeId = tab.id
        handOvers.end(s.key, CodeEnd.CHANGED)
        val show = display
        if (show != null && displayKey == s.key) {
            (tab.view.parent as? ViewGroup)?.removeView(tab.view)
            show(tab.view)
        }
        s.refreshState()
    }

    /** [tab]'s WebView [view] lost its renderer (onRenderProcessGone): closed or reloaded per [RendererHang.afterGone]. */
    private fun rendererGone(tab: Tab, view: WebView) {
        val s = tab.session
        // A view the tab no longer shows, or the dead one it's about to replace: this death is handled already.
        if (tab.view !== view || tab.dead === view || tab !in s.tabs) return
        if (s.active === tab) handOvers.end(s.key, CodeEnd.CHANGED)
        val now = SystemClock.uptimeMillis()
        val sameStop = tab.reloadedForStop == rendererStoppedAt
        val fate = RendererHang.afterGone(
            stoppedByLocus = now - rendererStoppedAt < RENDERER_STOP_NOTE_MS,
            hungTab = view === hungView,
            reloadedLately = !sameStop && tab.reloadedAt != 0L && now - tab.reloadedAt < RendererHang.RELOAD_LOOP_MS,
            reloadsThisStop = if (sameStop) tab.reloadsThisStop else 0,
        )
        val n = s.tabs.indexOf(tab) + 1
        when (fate) {
            RendererHang.Gone.CRASHED -> s.event("The page in tab $n crashed and its tab was closed. Open the page again.")
            RendererHang.Gone.CLOSE -> s.event("A page stopped responding, so Locus stopped the browser's page process; tab $n was closed. Open the page again.")
            RendererHang.Gone.RELOAD -> {
                reload(tab, view)
                s.event("A page in another tab stopped responding, so Locus restarted the browser's page process and reloaded this tab (tab $n). Take a new snapshot.")
                return
            }
        }
        close(tab)
    }

    /**
     * Another tab's page hung and Locus stopped the renderer they share: [tab] gets a fresh WebView at the page [old]
     * showed, in its place. The dead view goes now; the new one is made on the next pass of the main loop, not inside
     * Chromium's report of the death to every tab ([recreate]). A call waiting on the tab ends saying it was reloaded.
     */
    private fun reload(tab: Tab, old: WebView) {
        val s = tab.session
        val url = runCatching { old.url }.getOrNull()?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
        val stop = rendererStoppedAt
        if (s.dialog?.tab === tab) s.answer(false, null)
        PageLoads.reloaded(tab.pageLoad)
        tab.dead = old
        (old.parent as? ViewGroup)?.removeView(old)
        old.destroy()
        mainHandler.post { recreate(tab, url, stop) }
    }

    /** [reload]'s second half: [tab]'s fresh WebView, loading [url]; a tab whose WebView can't be made now closes. */
    private fun recreate(tab: Tab, url: String?, stop: Long) {
        val s = tab.session
        if (tab.dead == null || tab !in s.tabs) return
        val fresh = runCatching { create(tab) }.getOrNull()
        if (fresh == null) {
            s.event("Locus couldn't reopen tab ${s.tabs.indexOf(tab) + 1} after restarting the browser's page process, so it was closed. Open the page again.")
            close(tab)
            return
        }
        tab.view = fresh
        tab.dead = null
        tab.reloadsThisStop = if (tab.reloadedForStop == stop) tab.reloadsThisStop + 1 else 1
        tab.reloadedForStop = stop
        tab.reloadedAt = SystemClock.uptimeMillis()
        tab.lastBody = null
        tab.lastUrl = null
        tab.shownError = null
        tab.hasPage = url != null
        layoutOffscreen(fresh)
        url?.let(fresh::loadUrl)
        if (s.active === tab) activate(tab) else s.refreshState()
    }

    private fun close(tab: Tab) {
        val s = tab.session
        if (s.dialog?.tab === tab) s.answer(false, null)
        if (!s.tabs.remove(tab)) return
        if (tab.view === hungView) hungView = null
        sessionsBook.tabClosed(s.key)
        tab.pageLoad?.complete(Unit)
        (tab.view.parent as? ViewGroup)?.removeView(tab.view)
        tab.view.destroy()
        if (s.active === tab) {
            handOvers.end(s.key, CodeEnd.CHANGED)
            val next = tab.opener?.takeIf { it in s.tabs } ?: s.tabs.lastOrNull()
            if (next != null) {
                activate(next)
            } else {
                s.active = null
                s.activeId = null
                s.refreshState()
            }
        } else {
            s.refreshState()
        }
    }

    /**
     * Closes every tab of the sessions [BrowserSessions.evictFor] picks so [s] can open one more, or
     * throws when the other chats' tabs are all in use. Bounds memory: each tab is a WebView.
     */
    private fun makeRoom(s: Session) {
        val evict = sessionsBook.evictFor(s.key, 1, focused.value)
            ?: throw ToolException(
                "Locus's browser already has ${BrowserSessions.MAX_LIVE_TABS} tabs open across chats, all in use. " +
                    "Close tabs you no longer need with browser_tabs, or try again when another chat's task has finished.",
            )
        evict.forEach(::closeSession)
    }

    /** Removes the copies [s]'s file pickers were given: its pages are gone. */
    private fun discardUploads(s: Session) {
        val sets = s.uploadSets.toList().also { s.uploadSets.clear() }
        if (sets.isNotEmpty()) io.launch { sets.forEach(uploads::discard) }
    }

    /** Closes [key]'s tabs to free memory; its chat is told on its next browser call. */
    private fun closeSession(key: String) {
        val s = sessions[key] ?: return
        if (s.tabs.isEmpty()) return
        s.tabs.toList().forEach(::close)
        discardUploads(s)
        sessionsBook.closed(key)
        s.event("This chat's browser tabs were closed to free memory while it wasn't using them. Open the page again with browser_open.")
    }

    private fun Session.refreshState() {
        val tab = active
        val view = tab?.view
        state.update {
            it.copy(
                url = view?.url.orEmpty(),
                title = view?.title.orEmpty(),
                canGoBack = view?.canGoBack() == true,
                canGoForward = view?.canGoForward() == true,
                error = tab?.shownError,
                hasPage = tab?.hasPage == true,
                loading = if (tab == null) false else it.loading,
                tabs = tabs.map { t -> TabInfo(t.view.title.orEmpty(), t.view.url.orEmpty()) },
                activeTab = tabs.indexOf(tab).coerceAtLeast(0),
                dialog = dialog?.info,
            )
        }
    }

    // ---- Dialogs ----------------------------------------------------------------------------------

    /**
     * Answers the caller's waiting confirm() or prompt(); [text] is the prompt's answer (its default when
     * null). Called by the agent's browser_dialog and by the user from the browser screen (the focused chat's).
     */
    suspend fun answerDialog(accept: Boolean, text: String?): Boolean {
        val s = sessions[key()] ?: return false
        return withContext(Dispatchers.Main) {
            if (s.dialog == null) return@withContext false
            s.answer(accept, text)
            true
        }
    }

    private fun Session.answer(accept: Boolean, text: String?) {
        val d = dialog ?: return
        dialog = null
        when {
            !accept -> d.result.cancel()
            d.result is JsPromptResult -> d.result.confirm(text ?: d.info.defaultText)
            else -> d.result.confirm()
        }
        refreshState()
    }

    /** A confirm() or prompt() from the frame at [frameUrl] in [tab], named by that frame, not the active tab ([DialogSource]). */
    private fun dialogFrom(tab: Tab, frameUrl: String?, type: String, message: String, default: String): PendingDialog {
        val (from, embedded) = DialogSource.of(frameUrl, tab.view.url)
        return PendingDialog(type, message, default, from, embedded, tab.session.tabs.indexOf(tab) + 1)
    }

    private fun holdDialog(tab: Tab, info: PendingDialog, result: JsResult): Boolean {
        val s = tab.session
        val type = info.type
        val message = info.message
        // One at a time; a page that stacks dialogs gets "Cancel" for the extra ones.
        if (s.dialog != null) {
            result.cancel()
            return true
        }
        s.dialog = Dialog(tab, info, result)
        s.event(
            "A $type dialog opened (from ${DialogSource.describe(info)}): “${SnapshotFormat.clip(message, 200)}”. " +
                "The page waits until it is answered with browser_dialog.",
        )
        s.refreshState()
        return true
    }

    private fun dialogNote(info: PendingDialog) =
        "A JavaScript ${info.type} dialog from ${DialogSource.describe(info)} is open: “${SnapshotFormat.clip(info.message, 300)}”" +
            (if (info.type == "prompt") " (default answer: “${info.defaultText}”)" else "") +
            ". The page is paused until it is answered: use browser_dialog."

    /** Thrown by [js] while a dialog blocks the page. */
    private class DialogOpen : Exception()

    /**
     * Runs an action that may make the page open a dialog. A dialog is a normal outcome, reported in
     * the snapshot that follows, so the action counts as done.
     */
    private suspend fun <T> orDialog(block: suspend () -> T?): T? = try {
        block()
    } catch (_: DialogOpen) {
        null
    }

    // ---- Handoff and data -------------------------------------------------------------------------

    /**
     * Suspends until the user taps Done on the browser screen, or types the sign-in code the page waits for in Locus
     * ([HandOvers]): then returns the site it went to. The caller's session stays busy meanwhile.
     */
    suspend fun handOff(reason: String): String? {
        val s = session(key())
        val done = CompletableDeferred<Unit>().also { s.handoff = it }
        sessionsBook.begin(s.key)
        s.state.update { it.copy(handoffReason = reason) }
        return try {
            handOvers.run(s.key, reason, codePage, done)
        } finally {
            s.handoff = null
            sessionsBook.end(s.key)
            s.state.update { it.copy(handoffReason = null) }
        }
    }

    /**
     * Forgets cookies, storage, the HTTP cache, history and tabs of the agent's browser, in every chat.
     * The cache is cleared even when no tab is open (#570). A chat whose browser call is running keeps
     * its tabs until that call ends: they close as soon as it lets go of the page, never under it.
     */
    suspend fun clearData() = withContext(Dispatchers.Main) {
        sessions.values.forEach { s ->
            if (s.lock.tryLock()) {
                try {
                    s.closeAll()
                } finally {
                    s.lock.unlock()
                }
            } else {
                // Its page may write cookies or storage back meanwhile (a login finishing): cleared again then.
                main.launch { s.lock.withLock { s.closeAll() }; clearProfileData() }
            }
        }
        clearProfileData()
        states.forEach { (key, flow) ->
            // A busy chat's state follows its tabs as they close after its call.
            if (sessions[key]?.lock?.isLocked != true) flow.value = BrowserState(userControl = control.inControl(key), agentWaiting = control.waiting(key))
        }
        sessions.values.forEach { it.vouched.clear() }
        // Hosts typed in the address bar and elements picked from pages are browsing data too (#338).
        typedHosts.clear()
        picks.value = emptyMap()
        offer.value = null
    }

    /** Cookies, web storage and the HTTP cache of the agent profile. */
    private fun clearProfileData() {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            val profile = androidx.webkit.ProfileStore.getInstance().getOrCreateProfile(PROFILE)
            profile.cookieManager.removeAllCookies(null)
            profile.webStorage.deleteAllData()
        } else {
            CookieManager.getInstance().removeAllCookies(null)
            WebStorage.getInstance().deleteAllData()
        }
        clearHttpCache()
    }

    private fun Session.closeAll() {
        tabs.toList().forEach(::close)
        refreshState()
    }

    /**
     * Empties the agent profile's HTTP cache through a WebView made for it: tabs live only in memory, so
     * after a restart there may be none to ask, and cached pages of signed-in sites would stay on disk.
     */
    private fun clearHttpCache() {
        // A WebView that can't be made now (its package updating) leaves the cache, not the rest of the clear.
        val view = runCatching { WebView(appContext) }.getOrNull() ?: return
        try {
            runCatching {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) WebViewCompat.setProfile(view, PROFILE)
                view.clearCache(true)
            }
        } finally {
            view.destroy()
        }
    }

    /** The user saw refused-download notice [id]; cleared from whichever chat's browser it belongs to. */
    fun dismissRefusedDownload(id: Long) {
        states.values.forEach { flow -> flow.update { if (it.refusedDownload?.id == id) it.copy(refusedDownload = null) else it } }
    }

    /**
     * Whether anything of chat [conversationId] is here (tabs, state, a takeover, typed hosts, a picked element): what
     * [forget] would clear. A chat the browser never saw needs no [forget] (and no hop to the main thread) when deleted.
     */
    fun knows(conversationId: String): Boolean =
        sessions.containsKey(conversationId) || states.containsKey(conversationId) || typedHosts.containsKey(conversationId) ||
            conversationId in picks.value || focused.value == conversationId || control.knows(conversationId) || sessionsBook.knows(conversationId)

    /**
     * Chat [conversationId] was deleted (#338): its tabs close, a takeover or handoff of it ends, and nothing about
     * it stays here (its tabs, state, typed hosts, picked element). Its run has been stopped first.
     */
    suspend fun forget(conversationId: String) = withContext(Dispatchers.Main) {
        control.handBack(conversationId, noted = false)
        control.takeNotice(conversationId)
        handOvers.forget(conversationId)
        sessions.remove(conversationId)?.let { s ->
            s.handoff?.complete(Unit)
            s.tabs.toList().forEach(::close)
            discardUploads(s)
        }
        sessionsBook.forget(conversationId)
        typedHosts.remove(conversationId)
        picks.update { it - conversationId }
        states.remove(conversationId)
        if (focused.value == conversationId) focused.value = null
    }

    /** What happened in the caller's browser outside its view since it last asked: load errors, dialogs, downloads, new tabs. */
    suspend fun takeEvents(): List<String> {
        val s = sessions[key()] ?: return emptyList()
        return synchronized(s.events) { s.events.toList().also { s.events.clear() } }
    }

    /** Page script actions carry no user gesture; pop-ups opened right after one are let through. */
    private fun Session.markAgentGesture() {
        lastAgentGesture = SystemClock.uptimeMillis()
    }

    // ---- Plumbing ---------------------------------------------------------------------------------

    private suspend fun <T> action(block: suspend Session.() -> T): T {
        val s = session(key())
        // Nothing on the page is read or touched for the model while the user has the browser, also when they
        // took over while this call waited for the lock behind another one (#340). UI calls never wait.
        val waits = currentCoroutineContext()[ToolCallContext] != null
        return agentTurn(control, s.key, s.lock, waits, Dispatchers.Main) {
            sessionsBook.begin(s.key)
            try {
                s.block()
            } catch (_: DialogOpen) {
                throw ToolException(s.dialog?.let { dialogNote(it.info) } ?: "The page is paused by a dialog. Use browser_dialog.")
            } finally {
                sessionsBook.end(s.key)
            }
        }
    }

    private fun Session.activeTab(): Tab = active ?: newTab(this, null).also(::activate)

    private fun Session.ensure(): WebView = activeTab().view.also(::layoutOffscreen)

    /**
     * When the browser isn't on screen it has no parent to size it. Lay it out at the display size
     * so pages render at a normal phone viewport and element positions stay meaningful.
     */
    private fun layoutOffscreen(view: WebView) {
        if (view.isAttachedToWindow) return
        val metrics = appContext.resources.displayMetrics
        if (view.width == metrics.widthPixels && view.height > 0) return
        val w = android.view.View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, android.view.View.MeasureSpec.EXACTLY)
        val h = android.view.View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, android.view.View.MeasureSpec.EXACTLY)
        view.measure(w, h)
        view.layout(0, 0, metrics.widthPixels, metrics.heightPixels)
    }

    private fun Session.ensurePage() {
        if (active?.hasPage != true) throw ToolException("No page is open. Use browser_open first.")
    }

    /** A new tab in [s]; first closes idle or least recently used other chats' tabs if the cap needs it ([makeRoom]). */
    private fun newTab(s: Session, opener: Tab?, force: Boolean = false): Tab {
        if (force) runCatching { makeRoom(s) } else makeRoom(s)
        val tab = Tab(s, opener, nextTabId++)
        tab.view = create(tab)
        s.tabs += tab
        sessionsBook.tabOpened(s.key)
        layoutOffscreen(tab.view)
        return tab
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun create(tab: Tab): WebView {
        val s = tab.session
        val view = WebView(context)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            WebViewCompat.setProfile(view, PROFILE)
        }
        // The helper goes in before any of the page's own scripts run, on every document this view loads,
        // and then locks window.__locus (see the end of locus-agent.js). Injected after load instead, a page
        // could define its own __locus first and answer the sensitive-action check (inspect) with harmless
        // facts. androidx.webkit: WebViewCompat.addDocumentStartJavaScript, guarded by
        // WebViewFeature.DOCUMENT_START_SCRIPT. The onPageFinished injection below stays as a fallback for
        // WebViews without the feature; the script is idempotent.
        //
        // Whether it did is checked on every answer, not assumed: the document-start copy carries the tab's
        // secret and the fallback copy doesn't, so answers from a page without the early helper (old
        // WebView, failed registration, or a page that got its own __locus in first) are unverified and the
        // sensitive-action gates ask (PageReply, SensitiveActions.untrusted).
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(
                    view,
                    agentSource.replace(PageReply.SECRET_PLACEHOLDER, tab.secret).replace(LoginCapture.SECRET_PLACEHOLDER, tab.loginSecret),
                    setOf("*"),
                )
            }.onFailure { s.event("Locus's page helper couldn't be set up to run first in this tab (${it.javaClass.simpleName}); clicks and typing will ask the user.") }
        }
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = true
            // Pop-ups (OAuth windows, target=_blank) become tabs; see onCreateWindow.
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                // Only web pages; intent://, tel:, market: and the like never leave the agent browser.
                val scheme = request.url.scheme ?: return true
                return (scheme != "http" && scheme != "https") || (request.isForMainFrame && redirectStopped(tab, request))
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                val description = error.description?.toString().orEmpty()
                tab.logs.add(PageLogs.Entry(PageLogs.Kind.NETWORK, "error", "${request.method} ${request.url} failed: $description"))
                if (request.isForMainFrame) {
                    tab.loadError = LoadErrors.explain(request.url.toString(), description)
                    tab.shownError = LoadErrors.forPerson(request.url.toString(), description)
                    s.refreshState()
                }
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: android.webkit.WebResourceResponse) {
                if (response.statusCode < 400) return
                tab.logs.add(PageLogs.Entry(PageLogs.Kind.NETWORK, "error", "${request.method} ${request.url} → ${response.statusCode} ${response.reasonPhrase.orEmpty()}".trim()))
                if (request.isForMainFrame) s.event(LoadErrors.httpStatus(request.url.toString(), response.statusCode, response.reasonPhrase.orEmpty()))
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                if (PageLoads.withinPage(tab.awaitedEntry, url)) tab.pageLoad?.complete(Unit)
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                tab.awaitedEntry = null
                if (tab === s.active) handOvers.end(s.key, CodeEnd.CHANGED)
                tab.logs.clear()
                tab.shownError = null
                tab.hasPage = true
                if (tab === s.active) s.state.update { it.copy(loading = true) }
                s.refreshState()
            }

            /**
             * The page's renderer crashed, was killed for memory, or Locus stopped it because a page hung:
             * a crash drops this tab; after a stop only the hung tab closes and the others reload. The app stays alive.
             */
            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                rendererGone(tab, view)
                return true
            }

            override fun onPageFinished(view: WebView, url: String) {
                view.evaluateJavascript(fallbackJs, null)
                if (tab === s.active) s.state.update { it.copy(loading = false) }
                s.refreshState()
                tab.pageLoad?.complete(Unit)
            }
        }
        view.setDownloadListener { url, userAgent, disposition, mime, length -> download(tab, url, userAgent, disposition, mime, length) }
        watchForHangs(view)
        view.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (tab === s.active) s.state.update { it.copy(progress = newProgress) }
            }

            override fun onReceivedTitle(view: WebView, title: String?) = s.refreshState()

            override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {
                val level = when (message.messageLevel()) {
                    android.webkit.ConsoleMessage.MessageLevel.ERROR -> "error"
                    android.webkit.ConsoleMessage.MessageLevel.WARNING -> "warning"
                    android.webkit.ConsoleMessage.MessageLevel.DEBUG -> "debug"
                    else -> "log"
                }
                val source = message.sourceId()?.substringAfterLast('/')?.takeIf { it.isNotBlank() }?.let { " ($it:${message.lineNumber()})" }.orEmpty()
                tab.logs.add(PageLogs.Entry(PageLogs.Kind.CONSOLE, level, message.message() + source))
                return false
            }

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                // Per the WebView docs, refuse windows nobody asked for. Agent clicks are synthetic and
                // never carry a gesture, so a pop-up right after one counts as asked for.
                val agentAsked = SystemClock.uptimeMillis() - s.lastAgentGesture < POPUP_GRACE_MS
                if (!isUserGesture && !agentAsked) {
                    s.event("Blocked a pop-up window the page tried to open on its own.")
                    return false
                }
                if (s.tabs.size >= MAX_TABS) {
                    s.event("Blocked a new tab: $MAX_TABS tabs are open. Close one with browser_tabs.")
                    return false
                }
                val child = try {
                    newTab(s, tab)
                } catch (e: ToolException) {
                    s.event("Blocked a new tab: ${e.message}")
                    return false
                }
                (resultMsg.obj as WebView.WebViewTransport).webView = child.view
                resultMsg.sendToTarget()
                activate(child)
                s.event("The page opened a new tab (tab ${s.tabs.size} of ${s.tabs.size}); it is now the active tab. browser_tabs lists and switches tabs.")
                return true
            }

            override fun onCloseWindow(window: WebView) {
                s.tabs.firstOrNull { it.view === window }?.let {
                    s.event("The page closed its tab (tab ${s.tabs.indexOf(it) + 1}).")
                    close(it)
                }
            }

            override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
                result.confirm()
                s.event("The page showed an alert: “${SnapshotFormat.clip(message.orEmpty(), 200)}” (dismissed).")
                return true
            }

            override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean =
                holdDialog(tab, dialogFrom(tab, url, "confirm", message.orEmpty(), ""), result)

            override fun onJsPrompt(view: WebView, url: String?, message: String?, defaultValue: String?, result: JsPromptResult): Boolean {
                // The page helper reporting a sign-in the user typed (LoginCapture): answered at once, never shown
                // as a dialog, never reported to the agent. Anything that fails a check is dropped silently.
                if (LoginCapture.isReport(message)) {
                    result.cancel()
                    LoginCapture.read(message, defaultValue, url, view.url, tab.loginSecret)?.let(::offerTyped)
                    return true
                }
                return holdDialog(tab, dialogFrom(tab, url, "prompt", message.orEmpty(), defaultValue.orEmpty()), result)
            }

            // "Leave site? Changes may not be saved": the agent or user already chose to navigate.
            override fun onJsBeforeUnload(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
                result.confirm()
                return true
            }

            // Only files browser_upload armed in this chat (copies of the workspace files the user approved); anything else is cancelled.
            override fun onShowFileChooser(view: WebView, callback: android.webkit.ValueCallback<Array<android.net.Uri>>, params: FileChooserParams): Boolean {
                val files = s.pendingChooser
                if (files == null) {
                    s.event("The page asked for a file. browser_upload can give it files from the workspace.")
                    return false
                }
                val chosen = if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) files else files.take(1)
                callback.onReceiveValue(chosen.map { android.net.Uri.fromFile(it) }.toTypedArray())
                s.pendingChooser = null
                s.chooserAnswered?.complete(Unit)
                return true
            }

            // Camera, microphone, location and the like are never granted to pages in the agent's browser.
            override fun onPermissionRequest(request: PermissionRequest) = request.deny()

            override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback) =
                callback.invoke(origin, false, false)
        }
        return view
    }

    /** Waits until the page stops changing and has no requests in flight, up to a cap. */
    private suspend fun Session.settle() {
        withTimeoutOrNull(SETTLE_TIMEOUT_MS) {
            while (true) {
                val settled = js("(window.__locus && __locus.settled()) === true")
                if ((settled as? JsonPrimitive)?.contentOrNull == "true") break
                delay(250)
            }
        }
        refreshState()
    }

    private suspend fun Session.afterAction() {
        delay(300)
        settle()
        awaitDownloads()
    }

    /**
     * Runs [expression] after making sure the agent script is present, in [target] (default: the active
     * tab). Returns the parsed JSON result. A busy page, or one blocked by a JavaScript dialog, never
     * answers, so this never waits forever.
     */
    private suspend fun Session.js(expression: String, target: Tab? = null): JsonElement = reply(expression, target).value

    /** [js] with whether the answer came from the trusted helper, and from which document ([PageReply]). */
    private suspend fun Session.reply(expression: String, target: Tab? = null): PageReply {
        if (dialog != null) throw DialogOpen()
        val tab = target ?: activeTab()
        val view = if (target != null) target.view else ensure()
        // The 80 KB fallback copy goes along only when the page lacks the helper (#572).
        var raw = evaluate(tab, view, PageReply.guarded(expression))
        if (raw == PageReply.HELPER_MISSING) raw = evaluate(tab, view, "$fallbackJs\n;${PageReply.wrap(expression)}")
        // evaluateJavascript returns the JSON encoding of our JSON string.
        return PageReply.open(raw, tab.secret)
    }

    /** Evaluates [script] in [view] and returns its JSON answer; a page that never answers is checked for a hang ([stopIfHung]). */
    private suspend fun Session.evaluate(tab: Tab, view: WebView, script: String): String? {
        val result = CompletableDeferred<String?>()
        view.evaluateJavascript(script) { result.complete(it) }
        return withTimeoutOrNull(JS_TIMEOUT_MS) {
            while (!result.isCompleted) {
                waitingCheck(tab, view)
                delay(50)
            }
            result.await()
        } ?: throw ToolException(
            if (stopIfHung(view)) {
                "The page stopped responding, so Locus stopped it and closed its tab; the browser's other tabs were reloaded. Open the page again with browser_open, or try another site."
            } else {
                "The page did not respond in time; it may be busy. Try browser_wait, then browser_snapshot."
            },
        )
    }

    /**
     * While a call waits: a dialog that blocks the page, a tab closed under it (its renderer crashed or was
     * stopped), or the tab reloaded in a fresh WebView ([reload]) ends the wait.
     */
    private fun Session.waitingCheck(tab: Tab, view: WebView) {
        if (dialog != null) throw DialogOpen()
        val gone = when {
            tab !in tabs -> TAB_GONE
            tab.view !== view || tab.dead === view -> TAB_RELOADED
            else -> null
        }
        if (gone != null) throw ToolException(gone)
    }

    /** Whether the agent profile has a renderer of its own that Locus can stop ([RendererHang.stopAfterTimeout]). */
    private fun ownRenderer(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_TERMINATE)

    private fun anyDialogOpen(): Boolean = sessions.values.any { it.dialog != null }

    /**
     * After a call got no answer: a page stuck in a loop blocks the one renderer every chat's tabs share
     * (#568), so when even a trivial probe goes unanswered the renderer is stopped: [view]'s tab closes and
     * every other tab reloads ([rendererGone]). Returns whether it was stopped.
     */
    private suspend fun stopIfHung(view: WebView): Boolean {
        val probe = CompletableDeferred<String?>()
        view.evaluateJavascript("1") { probe.complete(it) }
        val answered = withTimeoutOrNull(PROBE_TIMEOUT_MS) { probe.await() } != null
        val stop = RendererHang.stopAfterTimeout(answered, anyDialogOpen(), ownRenderer()) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.GET_WEB_VIEW_RENDERER)
        return stop && stopRenderer(WebViewCompat.getWebViewRenderProcess(view), view)
    }

    /** Stops [renderer] because [hung]'s page hung; only that tab will close ([rendererGone]). */
    private fun stopRenderer(renderer: WebViewRenderProcess?, hung: WebView): Boolean {
        if (renderer == null) return false
        // Set first: terminate() may report the loss to the tabs before it returns.
        val before = rendererStoppedAt to hungView
        rendererStoppedAt = SystemClock.uptimeMillis()
        hungView = hung
        val stopped = runCatching { renderer.terminate() }.getOrDefault(false)
        if (!stopped) {
            rendererStoppedAt = before.first
            hungView = before.second
        }
        return stopped
    }

    /** WebView's own hang reports for [view] (#568): a renderer unresponsive for [RendererHang.LIMIT_MS] is stopped. */
    private fun watchForHangs(view: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_CLIENT_BASIC_USAGE)) return
        val hang = RendererHang(RendererHang.LIMIT_MS, SystemClock::uptimeMillis)
        // Without an executor the client is called on the main thread, where the dialogs live.
        WebViewCompat.setWebViewRenderProcessClient(
            view,
            object : WebViewRenderProcessClient() {
                override fun onRenderProcessUnresponsive(view: WebView, renderer: WebViewRenderProcess?) {
                    if (hang.unresponsive(paused = anyDialogOpen()) && ownRenderer()) stopRenderer(renderer, view)
                }

                override fun onRenderProcessResponsive(view: WebView, renderer: WebViewRenderProcess?) = hang.responsive()
            },
        )
    }

    /** [expression], run only if the page is still document [doc] (when given); otherwise an error for the model. */
    private fun sameDocument(doc: String?, expression: String): String =
        if (doc == null) expression else "((window.__locus && __locus.doc === ${quote(doc)}) ? ($expression) : {error: ${quote(PAGE_CHANGED)}})"

    private fun tap(view: WebView, x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0).also { view.dispatchTouchEvent(it); it.recycle() }
        MotionEvent.obtain(down, down + 60, MotionEvent.ACTION_UP, x, y, 0).also { view.dispatchTouchEvent(it); it.recycle() }
    }

    private fun quote(s: String) = Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(s))

    private fun JsonElement.stringOrEmpty(): String = (this as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    /** The user's back, forward, reload and stop ([userNavigate]). */
    enum class UserNavigation { BACK, FORWARD, RELOAD, STOP }

    companion object {
        /** The session of the user's own browsing (the browser opened from the Workspace): no chat, no agent. */
        const val STANDALONE = "browser:you"

        private const val PROFILE = "locus-agent"

        /** The session for UI actions before any chat was on screen, and calls without a conversation. */
        const val DEFAULT_KEY = ""
        const val PAGE_CHANGED = "The page changed since the last snapshot (it navigated or reloaded), so its refs no longer apply. Take a new snapshot."
        const val NAVIGATION_TIMEOUT_MS = 20_000L
        const val ACTIONABLE_WAIT_MS = 1_500L
        const val ACTIONABLE_STEP_MS = 150L
        const val SETTLE_TIMEOUT_MS = 8_000L
        const val JS_TIMEOUT_MS = 10_000L

        /** After a call timed out, how long a trivial probe may take before the page counts as hung. */
        const val PROBE_TIMEOUT_MS = 10_000L
        const val TAB_GONE = "The tab closed while Locus waited for the page (its page process stopped). Open the page again with browser_open."
        const val TAB_RELOADED_LOAD = "A page in another tab stopped responding, so Locus restarted the browser's page process and reloaded this tab before the page loaded. Open it again with browser_open."
        const val TAB_RELOADED = "A page in another tab stopped responding, so Locus restarted the browser's page process and reloaded this tab while waiting for it. Take a new snapshot."

        /** Closed tabs within this long of Locus stopping a hung renderer are explained as that, not as a crash. */
        const val RENDERER_STOP_NOTE_MS = 10_000L
        const val MAX_EVENTS = 20
        const val MAX_TABS = 6
        const val POPUP_GRACE_MS = 2_000L
        const val DOWNLOAD_WAIT_MS = 30_000L
        const val BLOB_WAIT_MS = 30_000L
        const val CHOOSER_WAIT_MS = 3_000L
        const val SAVE_TIMEOUT_MS = 20_000L
        const val PAINT_TIMEOUT_MS = 1_500L
        const val PAINT_TIMEOUT_OFFSCREEN_MS = 5_000L

        /** How long a step waits for the on-screen page to draw before its picture is kept ([record]). */
        const val RECORD_PAINT_MS = 300L
        const val SCROLL_SYNC_TIMEOUT_MS = 1_000L

        // After a scroll, a moment for lazy images and scroll-triggered content to appear.
        private const val TILE_SETTLE_MS = 250L

        // Fixed and sticky elements shorter than 40% of the viewport (headers, banners, chat
        // buttons) are hidden for full-page tiles after the first; taller ones are page layout.
        private const val HIDE_FIXED_JS = "(function(){var n=0,lim=window.innerHeight*0.4;" +
            "document.querySelectorAll('body *').forEach(function(e){var p=getComputedStyle(e).position;" +
            "if((p==='fixed'||p==='sticky')&&e.getBoundingClientRect().height<lim){" +
            "e.setAttribute('data-locus-capture',e.style.getPropertyValue('visibility')+'|'+e.style.getPropertyPriority('visibility'));" +
            "e.style.setProperty('visibility','hidden','important');n++;}});return n;})()"
        private const val RESTORE_FIXED_JS = "(function(){document.querySelectorAll('[data-locus-capture]').forEach(function(e){" +
            "var v=e.getAttribute('data-locus-capture').split('|');e.removeAttribute('data-locus-capture');" +
            "if(v[0])e.style.setProperty('visibility',v[0],v[1]);else e.style.removeProperty('visibility');});return true;})()"

        // Base64 text per script call; multiples of 4 so each chunk decodes on its own.
        private const val BLOB_CHUNK_CHARS = 1_048_576
        private const val UPLOAD_CHUNK_CHARS = 524_288
    }
}
