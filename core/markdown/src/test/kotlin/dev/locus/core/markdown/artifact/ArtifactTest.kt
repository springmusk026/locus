package dev.locus.core.markdown.artifact

import dev.locus.core.markdown.FenceKind
import dev.locus.core.markdown.fenceKind
import dev.locus.core.markdown.artifact.ArtifactSandbox.Decision
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ArtifactDetectionTest {
    @Test
    fun `only html and svg fences marked artifact are artifacts`() {
        assertEquals(ArtifactFence(ArtifactKind.Html, null), parseArtifactFence("html artifact"))
        assertEquals(ArtifactFence(ArtifactKind.Svg, null), parseArtifactFence(" SVG  Artifact "))
        assertEquals(ArtifactFence(ArtifactKind.Html, "Sales by month"), parseArtifactFence("html artifact title=\"Sales by month\""))
        assertEquals(ArtifactFence(ArtifactKind.Html, "Clock"), parseArtifactFence("html title=Clock artifact"))
        assertNull(parseArtifactFence("html"))
        assertNull(parseArtifactFence("svg"))
        assertNull(parseArtifactFence("artifact"))
        assertNull(parseArtifactFence("javascript artifact"))
        assertNull(parseArtifactFence("html artifacts"))
        assertNull(parseArtifactFence(null))
        assertNull(parseArtifactFence(""))
    }

    @Test
    fun `fence kind routes artifacts and leaves plain html as code`() {
        assertEquals(FenceKind.Artifact, fenceKind("html artifact"))
        assertEquals(FenceKind.Artifact, fenceKind("svg artifact title=x"))
        assertEquals(FenceKind.Code, fenceKind("html"))
        assertEquals(FenceKind.Mermaid, fenceKind("mermaid"))
    }

    @Test
    fun `artifacts are found in a reply`() {
        val reply = """
            Here is the chart:

            ```html artifact title="Chart"
            <canvas id="c"></canvas>
            <script>draw()</script>
            ```

            And the markup as an example, not to run:

            ```html
            <p>example</p>
            ```

            ~~~~svg artifact
            <svg viewBox="0 0 10 10"><circle r="4"/></svg>
            ```
            still inside
            ~~~~
        """.trimIndent()
        val found = findArtifacts(reply)
        assertEquals(2, found.size)
        assertEquals(ArtifactKind.Html, found[0].kind)
        assertEquals("Chart", found[0].title)
        assertEquals("<canvas id=\"c\"></canvas>\n<script>draw()</script>", found[0].content)
        assertEquals(ArtifactKind.Svg, found[1].kind)
        assertTrue(found[1].content.endsWith("still inside"))
    }

    @Test
    fun `an unclosed artifact fence is not run`() {
        assertTrue(findArtifacts("```html artifact\n<p>half").isEmpty())
        assertTrue(findArtifacts("Text only").isEmpty())
    }

    @Test
    fun `sent files are artifacts by extension`() {
        assertEquals(ArtifactKind.Html, artifactKindForFile("report.HTML"))
        assertEquals(ArtifactKind.Html, artifactKindForFile("a.htm"))
        assertEquals(ArtifactKind.Svg, artifactKindForFile("logo.svg"))
        assertNull(artifactKindForFile("notes.md"))
        assertNull(artifactKindForFile("html"))
    }

    @Test
    fun `key depends on kind and content, not on line endings`() {
        val a = Artifact(ArtifactKind.Html, "<p>a</p>\n<p>b</p>")
        assertEquals(64, a.key.length)
        assertEquals(a.key, Artifact(ArtifactKind.Html, "<p>a</p>\r\n<p>b</p>", title = "other title").key)
        assertNotEquals(a.key, Artifact(ArtifactKind.Svg, a.content).key)
        assertNotEquals(a.key, Artifact(ArtifactKind.Html, "<p>a</p>").key)
    }

    @Test
    fun `file names come from the title`() {
        assertEquals("sales-by-month.html", Artifact(ArtifactKind.Html, "x", "Sales by Month!").fileName())
        assertEquals("artifact.svg", Artifact(ArtifactKind.Svg, "x", "  ").fileName())
        assertEquals("artifact.html", Artifact(ArtifactKind.Html, "x").fileName())
    }

    @Test
    fun `size cap`() {
        assertTrue(withinArtifactCap(1))
        assertTrue(withinArtifactCap(MAX_ARTIFACT_BYTES.toLong()))
        assertFalse(withinArtifactCap(MAX_ARTIFACT_BYTES + 1L))
        assertFalse(withinArtifactCap(0))
        // The cap counts UTF-8 bytes, not characters.
        val wide = Artifact(ArtifactKind.Html, "界".repeat(MAX_ARTIFACT_BYTES / 3 + 1))
        assertFalse(withinArtifactCap(wide.bytes.toLong()))
    }
}

class ArtifactSandboxTest {
    private val id = "abc123"
    private val base = "https://appassets.androidplatform.net/artifact/$id/"

    @Test
    fun `only this preview's two documents are served`() {
        assertEquals(Decision.Host, ArtifactSandbox.decide(base + "index.html", id))
        assertEquals(Decision.Content, ArtifactSandbox.decide(base + "content.html", id))
        assertEquals(base + "index.html", ArtifactSandbox.hostUrl(id))
    }

    @Test
    fun `data and blob stay local`() {
        assertEquals(Decision.Local, ArtifactSandbox.decide("data:image/png;base64,AAAA", id))
        assertEquals(Decision.Local, ArtifactSandbox.decide("blob:https://appassets.androidplatform.net/1234", id))
    }

    @Test
    fun `everything else is blocked`() {
        listOf(
            "https://cdn.jsdelivr.net/npm/chart.js",
            "http://appassets.androidplatform.net/artifact/$id/index.html",
            "https://appassets.androidplatform.net/artifact/other/index.html",
            "https://appassets.androidplatform.net/assets/mermaid/render.html",
            "https://appassets.androidplatform.net/artifact/$id/other.js",
            "https://appassets.androidplatform.net/artifact/$id/%2e%2e/index.html",
            "https://appassets.androidplatform.net/artifact/$id/./index.html",
            "https://appassets.androidplatform.net:443/artifact/$id/index.html",
            "https://user@appassets.androidplatform.net/artifact/$id/index.html",
            "https://appassets.androidplatform.net/artifact/$id/index.html?x=1",
            "https://appassets.androidplatform.net.evil.com/artifact/$id/index.html",
            "file:///data/data/dev.locus/files/vault",
            "content://dev.locus.workspace/document/a",
            "wss://example.com/socket",
            "javascript:alert(1)",
            "not a url",
            "",
        ).forEach { assertEquals(Decision.Block, ArtifactSandbox.decide(it, id), it) }
    }

    @Test
    fun `links are offered only for http(s) taps`() {
        assertEquals("https://example.com/a", ArtifactSandbox.linkToOffer("https://example.com/a", userGesture = true))
        assertEquals("http://example.com", ArtifactSandbox.linkToOffer("http://example.com", userGesture = true))
        assertNull(ArtifactSandbox.linkToOffer("https://example.com/a", userGesture = false))
        assertNull(ArtifactSandbox.linkToOffer("intent://scan#Intent;end", userGesture = true))
        assertNull(ArtifactSandbox.linkToOffer("javascript:alert(1)", userGesture = true))
        assertNull(ArtifactSandbox.linkToOffer("file:///sdcard/x", userGesture = true))
        assertNull(ArtifactSandbox.linkToOffer("https://appassets.androidplatform.net/artifact/x/index.html", userGesture = true))
        assertNull(ArtifactSandbox.linkToOffer("https://example.com/" + "a".repeat(3000), userGesture = true))
    }

    @Test
    fun `the policy blocks the network and keeps data and blob`() {
        val csp = ArtifactSandbox.CONTENT_CSP
        assertTrue(csp.startsWith("default-src 'none'"))
        assertTrue("connect-src data: blob:" in csp)
        assertTrue("frame-src 'none'" in csp)
        assertTrue("form-action 'none'" in csp)
        assertFalse("http" in csp, "no network source anywhere")
        assertTrue(ArtifactSandbox.CONTENT_HEADER_CSP.endsWith("sandbox allow-scripts"))
        assertEquals("no-store", ArtifactSandbox.headers(csp)["Cache-Control"])
    }

    @Test
    fun `the served document puts the policy and prelude before the artifact`() {
        val doc = ArtifactSandbox.contentDocument(Artifact(ArtifactKind.Html, "\uFEFF<!DOCTYPE html><html><body><script>go()</script></body></html>"))
        val csp = doc.indexOf("Content-Security-Policy")
        val prelude = doc.indexOf("RTCPeerConnection")
        val script = doc.indexOf("go()")
        assertTrue(csp in 0 until prelude && prelude < script)
        assertEquals(1, Regex("(?i)<!doctype").findAll(doc).count())
        // The page's colours are its own: nothing forces a color-scheme or paints its root (which would
        // stop its body background from filling the canvas).
        assertFalse("color-scheme" in doc)
        assertFalse(":root" in doc)
    }

    @Test
    fun `the prelude reaches frames' windows, which frame-src doesn't stop (#370)`() {
        val doc = ArtifactSandbox.contentDocument(Artifact(ArtifactKind.Html, "<script>go()</script>"))
        val prelude = doc.substringAfter("<script>").substringBefore("</script>")
        // Every way to a frame's window hardens it first, and empty frames are hardened as they load.
        listOf("contentWindow", "contentDocument", "getSVGDocument", "'load'").forEach { assertTrue(it in prelude, it) }
        // Frames are taken out as they appear, in shadow roots too, before a srcdoc document could run.
        listOf("MutationObserver", "iframe,frame,object,embed", "removeChild", "attachShadow").forEach { assertTrue(it in prelude, it) }
        // Natives captured before the artifact's scripts, called without Function.prototype.call.
        assertTrue("Reflect.apply" in prelude)
        assertFalse(".call(" in prelude)
        // Non-configurable, so the artifact can't undo it.
        assertTrue("configurable:false" in prelude)
        assertFalse("configurable:true" in prelude)
        assertFalse("</" in prelude, "nothing that could close the script tag")
    }

    @Test
    fun `every frame's own document gets the prelude before its scripts, not just the artifact's (#370)`() {
        // A srcdoc or about:blank frame the observer can't see (a declarative shadow root) runs its own scripts
        // in a fresh window: the WebView injects the prelude into every opaque-origin document as it starts.
        assertEquals(setOf("*"), ArtifactSandbox.DOCUMENT_START_ORIGINS, "only * matches the sandbox's opaque origins")
        assertEquals("if(self.origin==='null')" + ArtifactSandbox.PRELUDE, ArtifactSandbox.DOCUMENT_START)
        assertTrue(ArtifactSandbox.PRELUDE.startsWith("(function(){") && ArtifactSandbox.PRELUDE.endsWith("})();"))
        // The host page (a real origin) is skipped: the prelude removes frames, and its only content is the artifact's.
        assertTrue(ArtifactSandbox.hostUrl("x").startsWith("https://"))
        // The served document still carries the same prelude inline, for WebViews without document-start scripts.
        assertTrue(ArtifactSandbox.PRELUDE in ArtifactSandbox.contentDocument(Artifact(ArtifactKind.Html, "<p>x</p>")))
        // CSP3's own switch, inherited by about:blank and srcdoc frames, for when Chromium ships it.
        assertTrue(ArtifactSandbox.CONTENT_CSP.endsWith("webrtc 'block'"))
        assertTrue(ArtifactSandbox.CONTENT_HEADER_CSP.contains("webrtc 'block'; sandbox allow-scripts"))
    }

    @Test
    fun `dns prefetching is turned off before the artifact`() {
        assertEquals("off", ArtifactSandbox.contentHeaders()["X-DNS-Prefetch-Control"])
        val doc = ArtifactSandbox.contentDocument(Artifact(ArtifactKind.Html, "<p>x</p>"))
        assertTrue(doc.indexOf("<meta http-equiv=\"x-dns-prefetch-control\" content=\"off\">") in 0 until doc.indexOf("<p>x</p>"))
    }

    @Test
    fun `the artifact may connect nowhere, and the host page may load it`() {
        assertEquals("()", ArtifactSandbox.contentHeaders()["Connection-Allowlist"])
        assertEquals(ArtifactSandbox.CONTENT_HEADER_CSP, ArtifactSandbox.contentHeaders()["Content-Security-Policy"])
        assertFalse("Connection-Allowlist" in ArtifactSandbox.headers(ArtifactSandbox.HOST_CSP))
    }

    /** [html] as an artifact of [kind] is served, without the document around it. */
    private fun served(html: String, kind: ArtifactKind = ArtifactKind.Html) =
        ArtifactSandbox.contentDocument(Artifact(kind, "<p>a</p>$html")).substringAfter("<p>a</p>")

    @Test
    fun `links that only prepare the network become links of no kind`() {
        mapOf(
            "<link rel=\"dns-prefetch\" href=\"//x.example\">" to "<link rel=\"none\" href=\"//x.example\">",
            "<link rel=preconnect href=https://x.example/>" to "<link rel=none href=https://x.example/>",
            "<LINK\n  crossorigin href='https://x.example' REL = 'Prefetch'\n/>" to "<LINK\n  crossorigin href='https://x.example' REL = 'none'\n/>",
            "<link/rel=prerender href=//x.example>" to "<link/rel=none href=//x.example>",
            "<link title=\"a > b\" rel=\"icon preconnect\" href=\"//x.example\">" to "<link title=\"a > b\" rel=\"icon none\" href=\"//x.example\">",
            "<link title=\" rel=icon \" rel=preconnect href=\"//x.example\">" to "<link title=\" rel=icon \" rel=none href=\"//x.example\">",
            "<link rel=preconnect rel=icon href=\"//x.example\">" to "<link rel=none rel=icon href=\"//x.example\">",
            "<link rel=\"pre&#99;onnect\" href=\"//x.example\">" to "<link rel=\"pre&amp;#99;onnect\" href=\"//x.example\">",
            "<link rel=\"icon&Tab;preconnect\" href=\"//x.example\">" to "<link rel=\"icon&amp;Tab;preconnect\" href=\"//x.example\">",
            "<link rel=\"prefetch preconnect\" href=\"//x.example\">" to "<link rel=\"none none\" href=\"//x.example\">",
            "<link title=<link rel=preconnect>" to "<link title=<link rel=none>",
        ).forEach { (hint, none) ->
            assertEquals(none, served(hint))
            assertEquals("$none</body>", served(hint, ArtifactKind.Svg))
        }
    }

    @Test
    fun `a link in pieces or without an end is no way around that`() {
        assertEquals("<li<link rel=none>nk rel=preconnect href=//x.example>", served("<li<link rel=preconnect>nk rel=preconnect href=//x.example>"))
        assertEquals("<link rel=none href=//x.example/ </body>", served("<link rel=preconnect href=//x.example/ ", ArtifactKind.Svg))
        assertEquals("<link rel=none</body>", served("<link rel=preconnect", ArtifactKind.Svg))
        assertEquals("<link rel=none href=\"", served("<link rel=preconnect href=\""))
    }

    @Test
    fun `other links and code are served as they are`() {
        listOf(
            "<link rel=\"stylesheet\" href=\"data:text/css,p{}\">",
            "<link rel=\"preload\" as=\"font\" href=\"data:font/woff2,x\">",
            "<link rel=icon rel=preconnect href=\"data:,\">",
            "<link rel=\"icon\" title=\"preconnect\" href=\"data:,\">",
            "<linkage rel=preconnect>",
            "<link rel",
            "<script>if (a<link && b>c) go()</script>",
            "<script>s = '<link rel=\"' + (a && b) + '\">'</script>",
        ).forEach { kept -> assertEquals(kept, served(kept)) }
    }

    @Test
    fun `a script that writes a link keeps all its code`() {
        val builder = "<script>let s = '<link rel=\"preconnect\" href=\"' + u + '\"';\nif (cors) s += ' crossorigin';\ns += '>';\n" +
            "out.textContent = s;\nbtn.onclick = () => copy(s);</script><p>rest</p>"
        val template = "<script>out.value = `<link rel=\"preconnect\" href=\"\${host}\">`</script>"
        listOf(builder, template).forEach { script -> assertEquals(script.replace("preconnect", "none"), served(script)) }
    }

    @Test
    fun `a page's declared color-scheme is read from its meta tag or css, and nothing else`() {
        assertEquals("normal", ArtifactSandbox.pageColorScheme("<html><body class=\"bg-white\">Invoice</body></html>"))
        // Styling for a dark phone isn't a declaration; such a page paints its own dark colours.
        assertEquals("normal", ArtifactSandbox.pageColorScheme("<style>@media (prefers-color-scheme: dark){body{background:#000}}</style>"))
        assertEquals("light", ArtifactSandbox.pageColorScheme("<meta name=\"color-scheme\" content=\"light\">"))
        assertEquals("light dark", ArtifactSandbox.pageColorScheme("<meta content='light dark' name='color-scheme'>"))
        assertEquals("dark", ArtifactSandbox.pageColorScheme("<style>:root { color-scheme: dark; }</style>"))
        assertEquals("only light", ArtifactSandbox.pageColorScheme("<style>html{color-scheme:only light}</style>"))
        // The meta wins over CSS, as the first declaration the frame needs.
        assertEquals("light", ArtifactSandbox.pageColorScheme("<meta name=color-scheme content=light><style>:root{color-scheme:dark}</style>"))
    }

    @Test
    fun `only color-scheme keywords reach the host page`() {
        assertEquals("normal", ArtifactSandbox.sanitizeScheme("}</style><script>alert(1)</script>"))
        assertEquals("light dark", ArtifactSandbox.sanitizeScheme("light dark;background:url(https://x)"))
        val host = ArtifactSandbox.hostDocument("t", "#101010", "dark}iframe{background:red")
        assertTrue("color-scheme:dark;background:Canvas" in host)
        assertFalse("red" in host)
    }

    @Test
    fun `the frame is painted the canvas a browser gives the page, never the app's surface`() {
        // The black preview: a page without dark styling on a dark phone. Its frame is the white Canvas
        // of a light page, not the dark card, so its default black text stays readable.
        val plain = Artifact(ArtifactKind.Html, "<html><body class=\"bg-gray-100\"><h1 class=\"text-gray-800\">INVOICE</h1></body></html>")
        val host = ArtifactSandbox.hostDocument("Invoice", "#1C1B1F", ArtifactSandbox.frameScheme(plain))
        assertTrue("iframe{border:0;display:block;width:100%;height:100%;color-scheme:normal;background:Canvas}" in host)
        // A page that declares only light stays light even if it styles a dark mode somewhere.
        val light = Artifact(ArtifactKind.Html, "<meta name=\"color-scheme\" content=\"light\"><style>body{color:#1f2937}</style>")
        assertEquals("light", ArtifactSandbox.frameScheme(light))
        assertEquals("light", ArtifactSandbox.frameScheme(Artifact(ArtifactKind.Svg, "<svg/>")))

        assertEquals(ArtifactSandbox.LIGHT_CANVAS, ArtifactSandbox.canvasColor("normal", phoneDark = true))
        assertEquals(ArtifactSandbox.LIGHT_CANVAS, ArtifactSandbox.canvasColor("light", phoneDark = true))
        assertEquals(ArtifactSandbox.LIGHT_CANVAS, ArtifactSandbox.canvasColor("light dark", phoneDark = false))
        assertEquals(ArtifactSandbox.DARK_CANVAS, ArtifactSandbox.canvasColor("light dark", phoneDark = true))
        assertEquals(ArtifactSandbox.DARK_CANVAS, ArtifactSandbox.canvasColor("dark", phoneDark = false))
        assertEquals(0xFFFFFFFF.toInt(), ArtifactSandbox.LIGHT_CANVAS)
        assertEquals(0xFF121212.toInt(), ArtifactSandbox.DARK_CANVAS)
    }

    @Test
    fun `styles, scripts and files from the web are found in the source`() {
        val invoice = """
            <script src="https://cdn.tailwindcss.com"></script>
            <link href="https://fonts.googleapis.com/css2?family=Inter" rel="stylesheet">
            <style>@import url('https://cdn.example.com/a.css'); .logo{background:url(https://img.example.com/l.png)}</style>
            <img src="//img.example.com/x.png"><img src="data:image/png;base64,AAAA"><script src="app.js"></script>
            <link rel="icon" href="https://example.com/favicon.ico">
        """.trimIndent()
        val found = ArtifactSandbox.webResources(invoice)
        assertEquals(ArtifactSandbox.WebResources(styles = 2, scripts = 1, other = 2), found)
        assertEquals("Styles and scripts from the web are blocked here", ArtifactSandbox.blockedNotice(found))

        assertEquals("Styles from the web are blocked here", ArtifactSandbox.blockedNotice(ArtifactSandbox.webResources("<link rel='stylesheet' href='https://x/y.css'>")))
        assertEquals("Scripts from the web are blocked here", ArtifactSandbox.blockedNotice(ArtifactSandbox.webResources("<script type=module src=https://esm.sh/react></script>")))
        assertEquals("Images and fonts from the web are blocked here", ArtifactSandbox.blockedNotice(ArtifactSandbox.webResources("<style>@font-face{src:url(\"https://f/x.woff2\")}</style>")))
        // A self-contained page wants nothing: no notice.
        val local = "<style>body{background:url(data:image/png;base64,AA)}</style><script>draw()</script><a href=\"https://example.com\">link</a>"
        assertEquals(ArtifactSandbox.WebResources(), ArtifactSandbox.webResources(local))
        assertNull(ArtifactSandbox.blockedNotice(ArtifactSandbox.webResources(local)))
    }

    @Test
    fun `svg drops its prologue and sits on white`() {
        val doc = ArtifactSandbox.contentDocument(Artifact(ArtifactKind.Svg, "<?xml version=\"1.0\"?>\n<!DOCTYPE svg>\n<svg/>"))
        assertFalse("<?xml" in doc)
        assertTrue("<body><svg/></body>" in doc)
    }

    @Test
    fun `the host page frames the artifact in a scripts-only sandbox`() {
        val host = ArtifactSandbox.hostDocument("<b>\"x\"</b>", "#101010")
        assertTrue("<iframe sandbox=\"allow-scripts\" src=\"content.html\"" in host)
        assertFalse("allow-same-origin" in host)
        assertFalse("<b>" in host)
        assertTrue("background:#101010" in host)
        assertTrue("color-scheme:normal;background:Canvas" in host, "a page that declares nothing sits on white")
    }
}

class ArtifactLiveTest {
    @Test
    fun `one live preview at a time, evicting the holder first`() {
        val slot = ArtifactLiveSlot()
        val evicted = mutableListOf<String>()
        assertTrue(slot.claimIfFree("a") { evicted += "a" })
        assertFalse(slot.claimIfFree("b") { evicted += "b" })
        assertTrue(slot.isLive("a"))
        // A tap on b takes over; a is told first, so it can take its snapshot.
        assertEquals("a", slot.claim("b") { evicted += "b" })
        assertEquals(listOf("a"), evicted)
        assertTrue(slot.isLive("b"))
        // Releasing someone else's slot does nothing; releasing your own doesn't evict you.
        slot.release("a")
        assertEquals("b", slot.owner)
        slot.release("b")
        assertNull(slot.owner)
        assertEquals(listOf("a"), evicted)
    }

    @Test
    fun `claiming again keeps the slot without evicting yourself`() {
        val slot = ArtifactLiveSlot()
        var evictions = 0
        slot.claim("a") { evictions++ }
        assertNull(slot.claim("a") { evictions++ })
        assertEquals(0, evictions)
        slot.claim("b") {}
        assertEquals(1, evictions)
    }

    @Test
    fun `snapshots are bounded by bytes, least recently used out`() {
        val cache = SnapshotCache<ByteArray>(100) { it.size.toLong() }
        cache.put("a", ByteArray(40))
        cache.put("b", ByteArray(40))
        cache.get("a") // a is now the most recently used
        cache.put("c", ByteArray(40))
        assertEquals(listOf("a", "c"), cache.keys())
        assertEquals(80, cache.totalBytes)
        // Replacing an entry recounts it.
        cache.put("a", ByteArray(10))
        assertEquals(50, cache.totalBytes)
        // Too big for the whole budget: not kept, and nothing else is pushed out for it.
        cache.put("huge", ByteArray(101))
        assertNull(cache.get("huge"))
        assertEquals(2, cache.size)
        cache.remove("c")
        assertEquals(10, cache.totalBytes)
        cache.clear()
        assertEquals(0, cache.totalBytes)
    }

    @Test
    fun `snapshots are kept per theme`() {
        assertNotEquals(snapshotKey("k", dark = true), snapshotKey("k", dark = false))
    }
}
