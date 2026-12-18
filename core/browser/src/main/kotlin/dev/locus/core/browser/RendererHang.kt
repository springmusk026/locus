package dev.locus.core.browser

/**
 * When to stop a page renderer that stopped responding (#568). Every agent tab shares one renderer
 * process (one per WebView profile), so a page stuck in a loop would block the browser of every chat
 * until Locus restarts. WebView reports the hang ([androidx.webkit.WebViewRenderProcessClient]) again
 * and again while it lasts; once it has lasted [limitMs] the renderer is stopped, and the usual
 * crashed-renderer cleanup (onRenderProcessGone) closes the tabs.
 *
 * Never while a JavaScript dialog is open ([paused]): a page waiting on confirm() or prompt() blocks its
 * renderer on purpose until the user or the agent answers. Pure, so the rule is unit-tested
 * (`RendererHangTest`).
 */
class RendererHang(private val limitMs: Long, private val clock: () -> Long) {
    private var since: Long? = null

    /** WebView says the renderer is unresponsive; true when it is time to stop it. */
    @Synchronized
    fun unresponsive(paused: Boolean): Boolean {
        if (paused) {
            since = null
            return false
        }
        val now = clock()
        val start = since ?: now.also { since = it }
        return now - start >= limitMs
    }

    /** WebView says the renderer answers again: the next hang starts counting from zero. */
    @Synchronized
    fun responsive() {
        since = null
    }

    companion object {
        /**
         * After a page call timed out ([AgentBrowser.JS_TIMEOUT_MS]), whether to stop the renderer: only
         * when even a trivial probe got no answer, no dialog explains the silence, and the renderer is
         * the agent profile's own (stopping the default profile's would also kill WebViews elsewhere in
         * the app that don't survive it).
         */
        fun stopAfterTimeout(probeAnswered: Boolean, dialogOpen: Boolean, ownRenderer: Boolean): Boolean =
            !probeAnswered && !dialogOpen && ownRenderer

        /** How long a hang may last before the renderer is stopped. */
        const val LIMIT_MS = 30_000L
    }
}
