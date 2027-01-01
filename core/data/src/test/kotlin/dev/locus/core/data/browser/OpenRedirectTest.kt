package dev.locus.core.data.browser

import android.app.Application
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.ValueCallback
import android.webkit.WebResourceRequest
import android.webkit.WebView
import dev.locus.core.agent.RunScope
import dev.locus.core.agent.TaintSeed
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.browser.AgentBrowser
import dev.locus.core.browser.SiteLogins
import dev.locus.core.browser.browserTools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowWebView
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * browser_open when the address leads on to another one, through the real tool and [AgentBrowser]. The WebView is a
 * stand-in that asks the browser about each further address, as WebView does, and lists the pages it loaded.
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class, shadows = [OpenRedirectTest.Leading::class])
class OpenRedirectTest {
    @get:Rule val tmp = TemporaryFolder()

    @Implements(WebView::class)
    class Leading : ShadowWebView() {
        @RealObject private lateinit var view: WebView
        private var at: String? = null

        override fun getUrl(): String? = at

        override fun loadUrl(url: String) = later { arrive(url) }

        /** The server sends [url] on, or the page loads and then goes on by itself. */
        private fun arrive(url: String) {
            val next = server[url]
            if (next != null) return goOn(next)
            at = url
            loaded += url
            webViewClient.onPageStarted(view, url, null)
            webViewClient.onPageFinished(view, url)
            page[url]?.let { to -> later { goOn(to) } }
        }

        private fun goOn(to: String) {
            if (!webViewClient.shouldOverrideUrlLoading(view, request(to))) later { arrive(to) }
        }

        override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
            val r = when {
                ".settled()" in script -> "true"
                ".snapshot(" in script -> """{"title":"A page","url":"$at","full":true,"scroll":null,"modal":null,"login":false,"otp":false,"captcha":false,"frames":[],"truncated":false,"items":[]}"""
                else -> "null"
            }
            later { callback?.onReceiveValue(JsonPrimitive("""{"k":"","d":"d1","r":$r}""").toString()) }
        }

        private fun later(run: () -> Unit) {
            Handler(Looper.getMainLooper()).post(run)
        }

        private fun request(to: String) = object : WebResourceRequest {
            override fun getUrl(): Uri = Uri.parse(to)
            override fun isForMainFrame() = true
            override fun isRedirect() = true
            override fun hasGesture() = false
            override fun getMethod() = "GET"
            override fun getRequestHeaders(): Map<String, String> = emptyMap()
        }
    }

    private val main = CoroutineScope(Dispatchers.Main)

    @After
    fun stop() {
        main.cancel()
        listOf(server, page).forEach { it.clear() }
        loaded.clear()
    }

    private fun open(url: String, taint: TaintSeed): Result<ToolResult> {
        loaded.clear()
        val workspace = Workspace(tmp.newFolder(), tmp.newFolder())
        val tool = browserTools(AgentBrowser(RuntimeEnvironment.getApplication(), workspace, SiteLogins.None), workspace).single { it.spec.name == "browser_open" }
        val job = main.async { runCatching { withContext(ToolCallContext("c", "k", 0, null, run = RunScope(taint = taint))) { tool.execute(buildJsonObject { put("url", url) }) } } }
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        assertTrue(job.isCompleted, "still waiting for $url")
        return job.getCompleted()
    }

    private val afterPage = TaintSeed(setOf("web_read"), setOf("named.example"))
    private val afterFile = TaintSeed(emptySet(), setOf("named.example"), privateReads = setOf("read_file"))

    @Test
    fun `a page that leads to another site stops there, and the result names the address`() {
        val other = "https://other.example/in?d=4821"
        for (seed in listOf(afterPage, afterFile)) {
            server["https://named.example/go?to=other.example"] = other
            val sent = open("https://named.example/go?to=other.example", seed)
            assertEquals(emptyList(), loaded.toList())
            assertTrue(other in sent.exceptionOrNull()?.message.orEmpty() && "browser_snapshot" !in sent.exceptionOrNull()?.message.orEmpty(), "$sent")

            page["https://named.example/start?to=other.example"] = other
            val moved = open("https://named.example/start?to=other.example", seed)
            assertEquals(listOf("https://named.example/start?to=other.example"), loaded.toList())
            assertTrue(other in moved.exceptionOrNull()?.message.orEmpty() && "browser_snapshot" in moved.exceptionOrNull()?.message.orEmpty(), "$moved")
        }
    }

    @Test
    fun `ordinary redirects go on`() {
        server["http://named.example/"] = "https://named.example/"
        server["https://named.example/"] = "https://www.named.example/"
        server["https://www.named.example/"] = "https://login.named.example/start"
        for (seed in listOf(afterPage, afterFile)) {
            assertTrue(open("http://named.example/", seed).isSuccess)
            assertEquals(listOf("https://login.named.example/start"), loaded.toList())
        }
        server["https://named.example/go"] = "https://other.example/a"
        assertTrue(open("https://named.example/go", TaintSeed(emptySet(), emptySet())).isSuccess)
        assertEquals(listOf("https://other.example/a"), loaded.toList())
    }

    private companion object {
        /** Where the server, or the page itself, sends each address on to. */
        val server = mutableMapOf<String, String>()
        val page = mutableMapOf<String, String>()
        val loaded = mutableListOf<String>()
    }
}
