package dev.locus

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dagger.hilt.android.testing.HiltAndroidTest
import dev.locus.testing.FakeModel
import dev.locus.testing.LocusTest
import dev.locus.testing.awaitText
import dev.locus.testing.send
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * The network, seen from outside an HTML preview (docs/design/artifacts.md): each way out gets a socket of its own on
 * 127.0.0.1, in this process, and the test watches which sockets hear anything. Nothing is read from the preview.
 *
 * The same page also runs without the preview's rules, in an ordinary WebView, whole and in a sandboxed frame as the
 * preview has it. A way out proves something only if that page reaches its socket: a WebView may not know a hint at all.
 */
@HiltAndroidTest
class ArtifactNetworkTest : LocusTest() {
    @get:Rule(order = 3)
    val compose = createEmptyComposeRule()

    private val open = mutableListOf<Closeable>()
    private val pages = mutableListOf<WebView>()

    @After
    fun closeAll() {
        runOnMain { pages.forEach(WebView::destroy) }
        open.forEach(Closeable::close)
    }

    @Test
    fun aPreviewOpensNoConnection() = check(REQUESTS, ::TcpEar)

    @Test
    fun aPreviewSendsNoStunPacket() = check(CALLS, ::UdpEar)

    /**
     * Runs the preview first and the ordinary pages after it. Once those have reached what they can, the preview has had
     * at least as long, and gets [EXTRA_MS] more.
     */
    private fun check(ways: Map<String, (Int) -> String>, ear: (String, MutableSet<String>) -> Ear) {
        val heard = ConcurrentHashMap.newKeySet<String>()
        fun page(place: String) = page(ways.map { (name, html) -> html(ear("$place: $name", heard).also(open::add).port) })
        fun heardIn(place: String) = ways.keys.filter { "$place: $it" in heard }

        showPreview(page(PREVIEW))
        load(page(WHOLE), framed = false)
        load(page(FRAMED), framed = true)
        settle { heardIn(WHOLE).size == ways.size && heardIn(FRAMED).size == ways.size }

        listOf(WHOLE, FRAMED).forEach { place -> Log.i(TAG, "$place reached ${heardIn(place)} of ${ways.keys}") }
        assertEquals("Reached from the preview", emptyList<String>(), heardIn(PREVIEW))
    }

    /** Waits until [done] or [CONTROL_MS], then [EXTRA_MS]: that nothing comes can only be seen by waiting. */
    private fun settle(done: () -> Boolean) = runBlocking {
        try {
            withTimeout(CONTROL_MS) { while (!done()) delay(100) }
        } catch (_: TimeoutCancellationException) {
            Log.i(TAG, "Not every way out was reached")
        }
        delay(EXTRA_MS)
    }

    /** Has the scripted model answer with [html] as an artifact, and waits until its last script has painted the page. */
    private fun showPreview(html: String) {
        val chat = newChat()
        FakeModel.script { FakeModel.text("Here it is.\n\n```html artifact title=\"Network\"\n$html\n```\n") }
        launchChat(chat)
        compose.send("Show me a page")
        awaitRunEnd(chat)
        compose.awaitText("Sandboxed · no network")
        waitUntil("the preview's scripts to run") { runOnMain { previewView()?.let(::isPainted) == true } }
    }

    private fun previewView(): WebView? =
        ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstNotNullOfOrNull { webViewIn(it.window.decorView) }

    private fun webViewIn(view: View): WebView? = when (view) {
        is WebView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { webViewIn(view.getChildAt(it)) }
        else -> null
    }

    /** Whether [view] shows [PAINTED] anywhere; the page paints itself with it at its very end. */
    private fun isPainted(view: WebView): Boolean {
        if (view.width == 0 || view.height == 0) return false
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap).apply { translate(-view.scrollX.toFloat(), -view.scrollY.toFloat()) })
        val points = (1 until GRID).flatMap { x -> (1 until GRID).map { y -> bitmap.getPixel(view.width * x / GRID, view.height * y / GRID) } }
        return points.any { it == Color.parseColor(PAINTED) }
    }

    /** [html] in an ordinary WebView on the preview's origin, without its policy, script or request filter. */
    private fun load(html: String, framed: Boolean) = runOnMain {
        val view = WebView(context).also(pages::add)
        view.settings.javaScriptEnabled = true
        view.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? = when (request.url.toString()) {
                "$ORIGIN/host.html" -> html("<!doctype html><iframe sandbox=\"allow-scripts\" src=\"page.html\"></iframe>")
                "$ORIGIN/page.html" -> html(html)
                else -> null
            }
        }
        val screen = context.resources.displayMetrics
        view.measure(View.MeasureSpec.makeMeasureSpec(screen.widthPixels, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(screen.heightPixels, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, screen.widthPixels, screen.heightPixels)
        view.loadUrl(if (framed) "$ORIGIN/host.html" else "$ORIGIN/page.html")
    }

    private fun html(text: String) = WebResourceResponse("text/html", "utf-8", text.byteInputStream())

    /** Every way out in one page, each in a script or tag of its own, so that one that throws doesn't stop the next. */
    private fun page(ways: List<String>): String =
        "<!doctype html><html><head><title>Network</title><script>$CALL</script></head><body>\n" + ways.joinToString("\n") +
            "\n<script>document.body.style.background='$PAINTED'</script></body></html>"

    /** A socket for one way out: adds [name] to [heard] when anything arrives. */
    private abstract class Ear(private val name: String, private val heard: MutableSet<String>) : Closeable {
        abstract val port: Int

        /** Waits for one connection or packet. Throws once the socket is closed. */
        protected abstract fun listen()

        protected fun start() {
            thread(isDaemon = true) { runCatching { while (true) { listen(); heard += name } } }
        }
    }

    private class TcpEar(name: String, heard: MutableSet<String>) : Ear(name, heard) {
        private val socket = ServerSocket(0, 50, InetAddress.getByName(LOCAL))
        override val port: Int get() = socket.localPort

        init { start() }

        override fun listen() = socket.accept().close()
        override fun close() = socket.close()
    }

    private class UdpEar(name: String, heard: MutableSet<String>) : Ear(name, heard) {
        private val socket = DatagramSocket(0, InetAddress.getByName(LOCAL))
        override val port: Int get() = socket.localPort

        init { start() }

        override fun listen() = socket.receive(DatagramPacket(ByteArray(1500), 1500))
        override fun close() = socket.close()
    }

    private companion object {
        const val TAG = "LocusTest"
        const val LOCAL = "127.0.0.1"
        const val ORIGIN = "https://appassets.androidplatform.net"
        const val PAINTED = "#00C853"

        /** The painted page is looked at in this many steps each way. */
        const val GRID = 10

        const val PREVIEW = "preview"
        const val WHOLE = "whole page"
        const val FRAMED = "sandboxed frame"

        const val CONTROL_MS = 30_000L
        const val EXTRA_MS = 10_000L

        /** `call(w, port)`: asks a STUN server on [port] with the WebRTC of window `w`. */
        const val CALL = "function call(w,port){var p=new w.RTCPeerConnection({iceServers:[{urls:'stun:$LOCAL:'+port}]});" +
            "(self.calls=self.calls||[]).push(p);p.createDataChannel('x');p.createOffer().then(function(o){return p.setLocalDescription(o)})}"

        fun script(code: String) = "<script>$code</script>"

        fun link(rel: String, port: Int) = "<link rel=\"$rel\" href=\"http://$LOCAL:$port/x\">"

        fun scriptedLink(rel: String, port: Int) =
            script("var l=document.createElement('link');l.rel='$rel';l.as='script';l.href='http://$LOCAL:$port/x';document.head.appendChild(l)")

        fun speculation(kind: String, port: Int) =
            "<script type=\"speculationrules\">{\"$kind\":[{\"source\":\"list\",\"urls\":[\"http://$LOCAL:$port/x\"],\"eagerness\":\"immediate\"}]}</script>"

        val REQUESTS: Map<String, (Int) -> String> = mapOf(
            "image" to { "<img src=\"http://$LOCAL:$it/x\">" },
            "fetch" to { script("fetch('http://$LOCAL:$it/x',{mode:'no-cors'})") },
            "WebSocket" to { script("new WebSocket('ws://$LOCAL:$it/x')") },
            "prefetch" to { link("prefetch", it) },
            "prerender" to { link("prerender", it) },
            "preload" to { link("preload\" as=\"script", it) },
            "modulepreload" to { link("modulepreload", it) },
            "script-made prefetch" to { scriptedLink("prefetch", it) },
            "script-made preload" to { scriptedLink("preload", it) },
            "speculation rules, prefetch" to { speculation("prefetch", it) },
            "speculation rules, prerender" to { speculation("prerender", it) },
        )

        /** Frame documents carry [CALL] themselves: they have a window of their own. */
        fun frameDocument(port: Int) = "<iframe srcdoc=\"<script>$CALL;call(self,$port)</script>\"></iframe>"

        fun newFrame(setup: String, window: String, port: Int) =
            script("var f=document.createElement('iframe');$setup;document.body.appendChild(f);call($window,$port)")

        val CALLS: Map<String, (Int) -> String> = mapOf(
            "the page" to { script("call(self,$it)") },
            "an empty frame, by index" to { newFrame("", "window[window.length-1]", it) },
            "an empty frame, by element" to { newFrame("", "f.contentWindow", it) },
            "a frame's own document" to ::frameDocument,
            "a frame's own document in a shadow root" to { "<div><template shadowrootmode=\"closed\">${frameDocument(it)}</template></div>" },
            "a frame with an address, in the same turn" to { newFrame("f.src='data:text/html,x'", "window[window.length-1]", it) },
        )
    }
}
