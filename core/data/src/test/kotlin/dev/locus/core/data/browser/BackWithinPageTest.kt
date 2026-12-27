package dev.locus.core.data.browser

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import android.webkit.WebViewClient
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.browser.AgentBrowser
import dev.locus.core.browser.SiteLogins
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Going back to an entry made by `history.pushState`: WebView then reports only the history update, never a page load,
 * and [AgentBrowser.back] must end with that instead of waiting out its limit. (Core:browser has no Robolectric.)
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class, shadows = [BackWithinPageTest.WithinPage::class])
class BackWithinPageTest {
    @get:Rule val tmp = TemporaryFolder()

    /** A WebView whose going back stays within the page. */
    @Implements(WebView::class)
    class WithinPage : ShadowWebView() {
        @RealObject private lateinit var view: WebView
        var update: String? = null

        init {
            last = this
        }

        override fun goBack() {
            super.goBack()
            val client: WebViewClient = webViewClient
            // Not view.post: a view outside a window holds that back.
            Handler(Looper.getMainLooper()).post { client.doUpdateVisitedHistory(view, update, false) }
        }

        fun entries(vararg urls: String) = urls.forEach { pushEntryToHistory(it) }

        companion object {
            var last: WithinPage? = null
        }
    }

    private val main = CoroutineScope(Dispatchers.Main)

    @After
    fun stop() {
        main.cancel()
        WithinPage.last = null
    }

    private fun idle(ms: Long) = Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun back(browser: AgentBrowser): Deferred<Boolean> = main.async { browser.back() }.also { idle(1_000) }

    @Test
    fun `going back within a page ends with WebView's history update`() {
        val browser = AgentBrowser(RuntimeEnvironment.getApplication(), Workspace(tmp.newFolder("workspace"), tmp.newFolder("trash")), SiteLogins.None)
        // Makes the tab; nothing to go back to yet.
        val first = back(browser)
        assertTrue(first.isCompleted)
        assertFalse(first.getCompleted())

        val view = assertNotNull(WithinPage.last)
        view.entries("https://app.example/list", "https://app.example/item")
        view.update = "https://app.example/list"
        val second = back(browser)
        assertTrue(second.isCompleted, "still waiting for a page load")
        assertTrue(second.getCompleted())
        assertEquals(1, view.goBackInvocations)

        // An update for some other address isn't the end of it.
        view.entries("https://app.example/item")
        view.update = "https://app.example/elsewhere"
        assertFalse(back(browser).isCompleted)
    }
}
