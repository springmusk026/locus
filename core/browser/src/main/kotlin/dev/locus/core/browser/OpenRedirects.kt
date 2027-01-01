package dev.locus.core.browser

import dev.locus.core.agent.RedirectRule

/**
 * Where a page may send the tab while browser_open loads it ([AgentBrowser.open]): a server's redirect, or one its page
 * makes before it has settled. The call was let go for the address it named, so each further one is held to the run's
 * [rule], as fetch_url's redirects are. What the person taps meanwhile is their own choice. Main thread only.
 */
internal class OpenRedirects(private var start: String, private val rule: RedirectRule) {
    /** The last address the tab was let go on to. */
    var at = start
        private set

    /** What the call answers once a redirect was stopped. */
    var stopped: String? = null
        private set

    /** Whether the tab mustn't go on to [to]. */
    fun stops(to: String, byPerson: Boolean): Boolean {
        val goes = byPerson || rule.follows(start, at, to)
        if (byPerson) start = to
        if (goes) at = to else stopped = RedirectRule.stopped("${BrowserArgs.host(at)} redirects to another site, and this task has read outside content or private data.", to)
        return !goes
    }
}
