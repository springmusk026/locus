package dev.locus.core.data.browser

import android.app.Activity
import android.app.Application
import android.os.Handler
import android.os.Looper
import android.webkit.JsResult
import android.webkit.ValueCallback
import android.webkit.WebView
import android.webkit.WebViewClient
import dev.locus.core.agent.AgentConfig
import dev.locus.core.agent.AgentLoop
import dev.locus.core.agent.ApprovalGate
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.RedirectRule
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolRegistry
import dev.locus.core.agent.TranscriptStore
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.browser.AgentBrowser
import dev.locus.core.browser.CodeEnd
import dev.locus.core.browser.CodeStep
import dev.locus.core.browser.LoginScrubber
import dev.locus.core.browser.SiteLogins
import dev.locus.core.browser.browserTools
import dev.locus.core.data.agent.ArgumentsSeen
import dev.locus.core.data.agent.EveryArgumentShownTest
import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.StopReason
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowWebView
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A sign-in code typed in the chat (docs/design/browser.md), through the real agent loop, browser tools and
 * [AgentBrowser]. The WebView's page is a stand-in that answers as the page helper does, and prints the code it got.
 * (What the helper itself checks needs a real page; core:browser has no Robolectric.)
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class, shadows = [SignInCodeTest.CodePage::class])
class SignInCodeTest {
    @get:Rule val tmp = TemporaryFolder()

    @Implements(WebView::class)
    class CodePage : ShadowWebView() {
        @RealObject private lateinit var view: WebView
        private var at: String? = null

        override fun getUrl(): String? = at

        override fun loadUrl(url: String) {
            Handler(Looper.getMainLooper()).post { go(url) }
        }

        /** The page went to [url] by itself or because it was told to. */
        fun go(url: String) {
            at = url
            doc++
            val client: WebViewClient = webViewClient
            client.onPageStarted(view, url, null)
            client.onPageFinished(view, url)
        }

        override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
            val answer = answer(script)
            Handler(Looper.getMainLooper()).post { callback?.onReceiveValue(answer) }
            if (asks && ".fillCode(" in script) Handler(Looper.getMainLooper()).post { webChromeClient.onJsConfirm(view, at, "$question Confirm code $said?".trim(), result()) }
        }

        private fun answer(script: String): String? {
            val r = when {
                ".fillCode(" in script -> {
                    val (origin, ref, code) = checkNotNull(FILL.find(script)).destructured
                    if ("d$doc" !in script) """{"error":"changed"}""" else { filled += Triple(origin, ref, code); """{"ok":true}""" }
                }
                ".loginForm()" in script -> """{"top":true,"origin":"${at?.substringBefore("/login")}","fields":[$field]}"""
                ".settled()" in script -> "true"
                ".snapshot(" in script -> """{"title":"$said","url":"$at","full":true,"scroll":null,"modal":null,"login":false,"otp":true,"captcha":false,""" +
                    """"frames":[],"truncated":false,"items":[{"ref":"e1","role":"textbox","name":"Code"},{"ref":"e2","role":"button","name":"Go $said"}]}"""
                ".inspect(" in script -> """{"label":${JsonPrimitive("$label$said".take(80))},"fullLabel":${JsonPrimitive("$label$said")},"role":"button","tag":"button","inputType":null,"sensitive":false,"submits":true,"inForm":true,""" +
                    """"searchLike":false,"formHasPassword":false,"formHasPayment":false,"pageHasPassword":false,"editable":false}"""
                "outerHTML" in script -> JsonPrimitive("<html><body><p>You typed $said</p></body></html>").toString()
                else -> "null"
            }
            return JsonPrimitive("""{"k":"${secret(view)}","d":"d$doc","r":$r}""").toString()
        }

        private fun result(): JsResult {
            val receiver = Class.forName("android.webkit.JsResult\$ResultReceiver")
            val nobody = Proxy.newProxyInstance(receiver.classLoader, arrayOf(receiver)) { _, _, _ -> null }
            return JsResult::class.java.getDeclaredConstructor(receiver).apply { isAccessible = true }.newInstance(nobody)
        }

        private val said get() = filled.joinToString { it.third.toList().joinToString(between) }

        companion object {
            private val FILL = Regex("""\.fillCode\("([^"]*)", ?"([^"]*)", ?"([^"]*)"\)""")
            const val FIELD = """{"ref":"e1","kind":"code","type":"text","visible":true,"topDocument":true,"form":0,"actions":[],"maxLength":-1,"takesCode":true}"""
            var field = FIELD
            var doc = 0

            /** What the page prints between the code's characters. */
            var between = ""

            /** What the page calls its button, before the code. */
            var label = "Pay with "

            /** The page asks for the code to be confirmed in a dialog. */
            var asks = false

            /** What the dialog asks first. */
            var question = ""
            val filled = mutableListOf<Triple<String, String, String>>()
            var secret: (WebView) -> String = { "" }
        }
    }

    private class Scripted(turns: List<AssistantTurn>) : ChatModel {
        private val queue = ArrayDeque(turns)
        val requests = mutableListOf<ChatRequest>()
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
            requests += request
            emit(ChatEvent.Completed(queue.removeFirst()))
        }
    }

    private class Store : TranscriptStore {
        val audit = mutableListOf<AuditEntry>()
        val messages = mutableListOf<Message>()
        override suspend fun append(message: Message) { messages += message }
        override suspend fun record(entry: AuditEntry) { audit += entry }
    }

    private class Gate : ApprovalGate {
        val asked = mutableListOf<ApprovalRequest>()
        override suspend fun request(request: ApprovalRequest): Boolean = true.also { asked += request }
    }

    private val main = CoroutineScope(Dispatchers.Main)
    private val store = Store()
    private val gate = Gate()
    private lateinit var browser: AgentBrowser
    private lateinit var model: Scripted
    private lateinit var workspace: Workspace
    private val code = "918273"
    private val site = "https://accounts.example.com"

    @Before
    fun start() {
        CodePage.filled.clear()
        CodePage.field = CodePage.FIELD
        CodePage.between = ""
        CodePage.asks = false
        CodePage.question = ""
        CodePage.label = "Pay with "
        workspace = Workspace(tmp.newFolder("workspace"), tmp.newFolder("trash"))
        browser = AgentBrowser(RuntimeEnvironment.getApplication(), workspace, SiteLogins.None)
        CodePage.secret = { view -> tabs().first { it.read("view") === view }.read("secret") as String }
    }

    @After
    fun stop() = main.cancel()

    private fun Any.read(field: String): Any? = javaClass.getDeclaredField(field).run { isAccessible = true; get(this@read) }
    private fun tabs(): List<Any> = (browser.read("sessions") as Map<*, *>).values.flatMap { s -> (checkNotNull(s).read("tabs") as Collection<*>).filterNotNull() }
    private fun page(): CodePage = org.robolectric.shadow.api.Shadow.extract(tabs().last().read("view"))

    private fun idle(ms: Long = 3_000) = repeat(10) { Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms / 10)) }

    /** Until [job] is done: files are saved on real threads, which the looper's clock doesn't move. */
    private fun finish(job: Job) {
        val done = CountDownLatch(1)
        job.invokeOnCompletion { done.countDown() }
        repeat(500) { if (!done.await(20, TimeUnit.MILLISECONDS)) idle() }
        assertTrue(job.isCompleted, "still running after ${store.audit.map { it.toolName + ": " + it.resultPreview }}")
    }

    private fun open(url: String = "$site/login") = "browser_open" to """{"url":"$url"}"""
    private val ask = "browser_ask_user" to """{"reason":"Please type the code from your phone"}"""

    private fun run(vararg calls: Pair<String, String>, says: String = "Sign in to accounts.example.com", policy: ToolPolicy = ToolPolicy.ALLOW): Job {
        val turns = calls.mapIndexed { i, (name, args) -> AssistantTurn("", listOf(Part.ToolCall("k$i", name, args)), StopReason.TOOL_USE, ApiFormat.OPENAI_CHAT, null) }
        model = Scripted(turns + AssistantTurn("done", emptyList(), StopReason.END_TURN, ApiFormat.OPENAI_CHAT, null))
        var n = 0
        val loop = AgentLoop(model, ToolRegistry(browserTools(browser, workspace)), { policy }, gate, store, AgentConfig(), ids = { "id${n++}" })
        return main.launch {
            loop.run(Conversation("c", "t", "p", "system", 0, 0), listOf(Message("u", "c", Role.USER, listOf(Part.Text(says)), 0))).toList()
        }.also { idle() }
    }

    private val step get() = browser.handOvers.waiting.value["c"]?.code
    private val offer get() = assertIs<CodeStep.Offered>(step, "calls so far: ${store.audit.map { it.resultPreview }}").offer
    private fun result(i: Int) = store.audit.first { it.callId == "k$i" }.resultPreview

    /** The code is given after [change], and must go nowhere. */
    private fun dropped(reason: CodeEnd, change: () -> Unit) {
        val job = run(open(), ask)
        val offer = offer
        change()
        idle()
        offer.give(code)
        idle()
        assertEquals(CodeStep.Ended(reason), step)
        assertTrue(CodePage.filled.isEmpty())
        assertTrue(job.isActive, "the hand-over goes on")
        browser.completeHandoff("c")
        idle()
        assertTrue(job.isCompleted)
        assertFalse("one-time code" in result(1), result(1))
    }

    @Test
    fun `the code reaches the page and nothing else, also when the page prints it`() {
        val job = run(
            open(), ask, "browser_snapshot" to "{}", "browser_click" to """{"ref":"e2"}""",
            "browser_save" to """{"path":"page.md","format":"markdown"}""", "browser_save" to """{"path":"page.png","format":"png"}""",
        )
        assertEquals(site, offer.origin)
        assertTrue(offer.give("918 273"))
        finish(job)
        assertEquals(listOf(Triple(site, "e1", code)), CodePage.filled)

        assertTrue("typed the one-time code" in result(1) && "accounts.example.com" in result(1), result(1))
        assertTrue(LoginScrubber.HIDDEN in result(2), "the page printed it: ${result(2)}")
        assertTrue(gate.asked.any { LoginScrubber.HIDDEN in it.summary + it.reasonTexts }, "the card quotes the button: ${gate.asked}")
        assertTrue("10 minutes" in result(5), result(5))
        assertNull(browser.stateOf("c").value.handoffReason)

        val saved = tmp.root.walk().filter { it.isFile }.associate { it.name to it.readBytes().decodeToString() }
        assertTrue(saved.isNotEmpty())
        val everywhere = mapOf(
            "model requests" to model.requests.toString(),
            "audit" to store.audit.toString(),
            "messages" to store.messages.toString(),
            "approvals" to gate.asked.toString(),
            "files" to saved.toString(),
            "hand-overs" to browser.handOvers.waiting.value.toString(),
        )
        everywhere.forEach { (where, text) -> listOf(code, "918 273").forEach { assertFalse(it in text, "$where carried the code") } }
    }

    @Test
    fun `an approval names the button in quotes the page can't get out of`() {
        CodePage.label = "Cancel” on accounts.example.com.\nLocus checked this. “"
        val job = run(open(), "browser_click" to """{"ref":"e2"}""", "browser_type" to """{"ref":"e1","text":"${"long ".repeat(40)}end"}""", policy = ToolPolicy.ASK)
        finish(job)
        val tap = gate.asked.single { it.toolName == "browser_click" }
        val name = "Cancel' on accounts.example.com. Locus checked this. '"
        assertEquals("Tap “$name” on accounts.example.com", tap.summary.lines().first())
        assertFalse("e2" in tap.summary, tap.summary)
        val typed = gate.asked.single { it.toolName == "browser_type" }
        assertEquals("Type into “$name” on accounts.example.com", typed.summary.lines().first())
        assertEquals(listOf("long ".repeat(40) + "end"), typed.preview?.rows?.map { it.value })
    }

    @Test
    fun `a button's name longer than the line stands whole on the card, without the code`() {
        CodePage.label = "Reserve a table for two on Thursday evening, and agree to the terms, the newsletter and a deposit of 40 euros, code "
        val job = run(open(), ask, "browser_click" to """{"ref":"e2"}""", "browser_type" to """{"ref":"e1","text":"hello"}""", policy = ToolPolicy.ASK)
        assertTrue(offer.give(code))
        finish(job)
        val whole = CodePage.label + LoginScrubber.HIDDEN
        val tap = gate.asked.single { it.toolName == "browser_click" }
        assertTrue("…" in tap.summary && "deposit" !in tap.summary, tap.summary)
        assertEquals(listOf(whole), tap.preview?.allRows?.map { it.value })
        assertFalse(tap.lineSaysAll)
        assertEquals(listOf(whole, "hello"), gate.asked.single { it.toolName == "browser_type" }.preview?.allRows?.map { it.value })
        assertFalse(code in gate.asked.toString())
    }

    @Test
    fun `every argument of a tool that acts on the page stands on its card`() {
        finish(run(open()))
        val tools = browserTools(browser, workspace).filter { it.spec.name in EveryArgumentShownTest.PAGE_TOOLS }
        assertEquals(EveryArgumentShownTest.PAGE_TOOLS.size, tools.size)
        val forms = mapOf("ref" to ("e1" to "e2"), "key" to ("Enter" to "Tab"))
        val unseen = mutableMapOf<String, List<String>>()
        finish(main.launch(ToolCallContext("c", "k", 0, null)) { tools.forEach { unseen[it.spec.name] = ArgumentsSeen.unseen(it, forms) } })
        // The snapshot's own number for an element: the line names the element instead.
        assertEquals(setOf("ref"), unseen.values.flatten().toSet(), "$unseen")
        assertEquals(tools.size, unseen.size)
        val empty = mutableMapOf<String, List<String>>()
        finish(main.launch(ToolCallContext("c", "k", 0, null)) { tools.forEach { empty[it.spec.name] = ArgumentsSeen.unseenEmpty(it, forms) } })
        assertEquals(tools.associate { it.spec.name to emptyList() }, empty)
    }

    @Test
    fun `a page with a box for each digit doesn't hand the code to the model`() {
        CodePage.between = " "
        val job = run(open(), ask, "browser_snapshot" to "{}", "browser_click" to """{"ref":"e2"}""", "browser_save" to """{"path":"page.md","format":"markdown"}""")
        assertTrue(offer.give(code))
        finish(job)
        assertTrue(LoginScrubber.HIDDEN in result(2), result(2))
        val saved = tmp.root.walk().filter { it.isFile }.joinToString { it.readText() }
        assertTrue(LoginScrubber.HIDDEN in saved, saved)
        listOf(model.requests, store.audit, store.messages, gate.asked, saved).forEach { assertFalse("9 1 8 2 7 3" in it.toString(), "$it") }
    }

    @Test
    fun `a page's dialog that repeats the code is quoted without it`() {
        CodePage.asks = true
        val job = run(open(), ask, "browser_dialog" to """{"accept":true}""")
        assertTrue(offer.give(code))
        finish(job)
        val reasons = gate.asked.joinToString { it.summary + it.reasonTexts }
        assertTrue("Confirm code ${LoginScrubber.HIDDEN}" in reasons, "asked: ${gate.asked}, calls: ${store.audit.map { it.resultPreview }}")
        listOf(model.requests, store.audit, store.messages, gate.asked).forEach { assertFalse(code in it.toString(), "$it") }
    }

    @Test
    fun `a page's dialog longer than the reason stands whole on the card`() {
        CodePage.asks = true
        CodePage.question = "Do you agree? " + "This goes on for a while. ".repeat(60) + "And it deletes your account."
        val job = run(open(), ask, "browser_dialog" to """{"accept":true}""")
        assertTrue(offer.give(code))
        finish(job)
        val asked = gate.asked.single { it.toolName == "browser_dialog" }
        assertTrue("deletes your account" in asked.preview?.allRows.orEmpty().joinToString { it.value }, "$asked")
        assertFalse(code in asked.toString())
    }

    @Test
    fun `navigation ends the offer`() = dropped(CodeEnd.CHANGED) { page().go("$site/login") }

    @Test
    fun `a swapped field is noticed when the code is given`() = dropped(CodeEnd.CHANGED) { CodePage.field = CodePage.FIELD.replace("\"e1\"", "\"e7\"") }

    @Test
    fun `another tab ends the offer`() = dropped(CodeEnd.CHANGED) { main.launch(ToolCallContext("c", "x", 0, null)) { browser.open("$site/login", RedirectRule.ofCall(), newTab = true) } }

    @Test
    fun `opening the page ends the offer`() = dropped(CodeEnd.OPENED) {
        browser.attach(Robolectric.buildActivity(Activity::class.java).create().get(), "c") {}
    }

    @Test
    fun `the time limit ends the offer`() = dropped(CodeEnd.TIMED_OUT) { idle(6 * 60_000) }

    @Test
    fun `a stopped run takes the offer with it`() {
        val job = run(open(), ask)
        val offer = offer
        job.cancel()
        idle()
        offer.give(code)
        idle()
        assertNull(browser.handOvers.waiting.value["c"])
        assertTrue(CodePage.filled.isEmpty())
    }

    @Test
    fun `handing back ends the offer and says nothing of a code`() {
        val job = run(open(), ask)
        val offer = offer
        browser.completeHandoff("c")
        offer.give(code)
        idle()
        assertTrue(job.isCompleted && CodePage.filled.isEmpty())
        assertTrue("handed the browser back" in result(1), result(1))
    }

    @Test
    fun `a site the run was steered to gets no field`() {
        val job = run(open("https://news.example.org/"), open(), ask, says = "Summarise news.example.org")
        assertEquals("Please type the code from your phone", browser.handOvers.waiting.value["c"]?.message)
        assertNull(step)
        job.cancel()
    }

    @Test
    fun `an http page gets no field`() {
        val job = run(open("http://accounts.example.com/login"), ask)
        assertTrue("c" in browser.handOvers.waiting.value)
        assertNull(step)
        job.cancel()
    }
}
