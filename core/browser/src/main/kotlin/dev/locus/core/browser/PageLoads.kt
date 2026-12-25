package dev.locus.core.browser

import dev.locus.core.agent.ToolException
import kotlinx.coroutines.CompletableDeferred

/**
 * The page load a navigation waits for (`browser_open`, `browser_back`), when the tab is reloaded under it in a fresh
 * WebView because another tab's page hung ([RendererHang]): the navigation says so rather than taking the reloaded
 * tab, possibly still at the page before, for the page it asked for.
 */
internal object PageLoads {
    /** The tab of [load] got a fresh WebView: the waiting navigation ends with [AgentBrowser.TAB_RELOADED_LOAD]. */
    fun reloaded(load: CompletableDeferred<Unit>?) {
        load?.completeExceptionally(ToolException(AgentBrowser.TAB_RELOADED_LOAD))
    }

    /**
     * Whether WebView's history update for [url] ends a navigation to history entry [awaited] (null: none is waited for).
     * An entry made by `history.pushState` opens within the page: Chromium then sends no `onPageStarted` or
     * `onPageFinished`, only this (`AwWebContentsObserver.didFinishNavigationInPrimaryMainFrame`). A page that loads
     * starts first, which clears [awaited].
     */
    fun withinPage(awaited: String?, url: String?): Boolean = awaited != null && awaited == url

    /** After the wait for [load]: throws when it ended in a reload; a load that finished or is still going is fine. */
    suspend fun check(load: CompletableDeferred<Unit>) {
        if (load.isCompleted) load.await()
    }
}
