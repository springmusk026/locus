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

        /**
         * What happens to a tab whose renderer went away. A real crash closes it, as always. When Locus
         * stopped the renderer itself ([stoppedByLocus]) because one page hung, every tab lost the renderer
         * they share: only the [hungTab] is closed, and the others are reloaded where they were. A tab
         * that was already reloaded after an earlier stop a moment ago ([reloadedLately]) is closed too, so
         * a hung page Locus took for another tab's can't make it reload in a loop. [reloadsThisStop] counts the fresh
         * WebViews this tab already got for this same stop: one made while Chromium was still reporting the death may
         * hear it too, and reloads once more, but not past [MAX_RELOADS_PER_STOP].
         */
        fun afterGone(stoppedByLocus: Boolean, hungTab: Boolean, reloadedLately: Boolean, reloadsThisStop: Int = 0): Gone = when {
            !stoppedByLocus -> Gone.CRASHED
            hungTab || reloadedLately || reloadsThisStop >= MAX_RELOADS_PER_STOP -> Gone.CLOSE
            else -> Gone.RELOAD
        }

        /** Fresh WebViews one tab gets for one stop before it is closed instead ([afterGone]). */
        const val MAX_RELOADS_PER_STOP = 2

        /** How long a hang may last before the renderer is stopped. */
        const val LIMIT_MS = 30_000L

        /** A tab reloaded after a stop and lost again within this long is closed instead ([afterGone]). */
        const val RELOAD_LOOP_MS = 120_000L
    }

    /** A tab's fate after its renderer went away ([afterGone]). */
    enum class Gone {
        /** The renderer crashed or was killed for memory: the tab closes and says so. */
        CRASHED,

        /** Locus stopped the renderer because this tab's page hung: the tab closes. */
        CLOSE,

        /** Locus stopped the renderer because another tab's page hung: a fresh WebView reloads this tab's page. */
        RELOAD,
    }
}
