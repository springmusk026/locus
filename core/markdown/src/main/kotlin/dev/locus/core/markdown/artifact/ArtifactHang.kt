package dev.locus.core.markdown.artifact

import android.os.SystemClock
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewRenderProcess
import androidx.webkit.WebViewRenderProcessClient

/**
 * When an artifact's page has hung long enough to stop its renderer (#568): WebView reports the hang
 * again and again while it lasts, and once it has lasted [limitMs] the renderer is stopped. The card's
 * crashed-renderer path (ArtifactEvents.crashed) then shows "stopped" with Tap to run. Same rule as the
 * agent browser's `RendererHang` (core/browser), which this module can't see. Pure, so it is unit-tested.
 */
internal class ArtifactHang(private val limitMs: Long, private val clock: () -> Long) {
    private var since: Long? = null

    /** WebView says the renderer is unresponsive; true when it is time to stop it. */
    @Synchronized
    fun unresponsive(): Boolean {
        val now = clock()
        val start = since ?: now.also { since = it }
        return now - start >= limitMs
    }

    @Synchronized
    fun responsive() {
        since = null
    }

    companion object {
        const val LIMIT_MS = 10_000L
    }
}

/**
 * Stops [view]'s renderer when an artifact (`while(true){}`, a runaway animation) hangs it. Only when the
 * artifact WebViews have their own profile, and so their own renderer ([ownProfile]): without one they
 * share the app's default renderer with WebViews elsewhere that don't survive it being stopped.
 */
internal fun stopHungArtifacts(view: WebView, ownProfile: Boolean) {
    val supported = ownProfile &&
        WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_CLIENT_BASIC_USAGE) &&
        WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_TERMINATE)
    if (!supported) return
    val hang = ArtifactHang(ArtifactHang.LIMIT_MS, SystemClock::uptimeMillis)
    WebViewCompat.setWebViewRenderProcessClient(
        view,
        object : WebViewRenderProcessClient() {
            override fun onRenderProcessUnresponsive(view: WebView, renderer: WebViewRenderProcess?) {
                if (hang.unresponsive()) runCatching { renderer?.terminate() }
            }

            override fun onRenderProcessResponsive(view: WebView, renderer: WebViewRenderProcess?) = hang.responsive()
        },
    )
}
