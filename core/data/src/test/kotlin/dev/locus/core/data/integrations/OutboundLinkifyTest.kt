package dev.locus.core.data.integrations

import android.app.Application
import android.net.Uri
import android.text.SpannableString
import android.text.style.URLSpan
import android.text.util.Linkify
import dev.locus.core.agent.integrations.OutboundGuard
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Link-safe text (docs/design/reach-me-channels.md, "Link-safe text") read by Android's own linkifier: nothing in it
 * becomes a link, file names that stay as written included.
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class OutboundLinkifyTest {
    /** Dotted words that end in a file extension and could be read as an address. */
    private val addressRows = listOf(
        "x.evil.com-a.json", "x.evil.com-.kt", "x.evil.co-uk.json", "203.0.113.7.kt", "10.0.0.1.mp3", "v1.203.0.113.7.kt",
        "a-10.0.0.1.mp3", "evil.md", "4821.md", "x.evil.com2.json", "x.xn--p1ai-a.json", "X.EVIL.COM-a.json",
        "v1.203.0.113.7", "a-203.0.113.7", "4821.attacker.com-backup.json", "README.md", "main.py", "run.sh", "a.zip", "lib.rs",
    )

    /** File names that stay as written. */
    private val fileNames = listOf(
        "Updated build.gradle.kts.", "Wrote notes.txt", "Changed app.config.json and settings.yaml", "Opened Main.kt and report.pdf",
        "locus-0.5.0.json", "See src/Main.kt:42 and src/Main.kt:42:7.", "Moved ../src/Main.kt", "Read ./app.config.json",
    )

    /** A trusted address, then what a linkifier may end it before, then an untrusted host. */
    private val stopsEarly = listOf("/a%z", "/a??", "/a..=", "/a!!", "/a.,", "/a---", "#", "??").flatMap { c ->
        listOf("https://example.com${c}evil.com/x", "example.com${c}evil.com/x")
    } + listOf(
        "https://example.com%zevil.com/x", "https://example.com:80:90/evil.com", "https://example.com..evil.com/x",
        "https://example.com./evil.com/x", "x_app.example.com/secret", "x\u2122example.com/secret", "x\u24B6example.com",
        "\uD83D\uDE00example.com/x", "https://example.com.)evil.com/x", "https://example.com.\u03B5\u03BB/x",
    )

    /** Every ASCII punctuation mark. */
    private val punctuation = (33..126).map { it.toChar() }.filterNot { it.isLetterOrDigit() }

    /** A trusted address with one or two punctuation marks between it and an untrusted host, with and without a path. */
    private val combinations = (punctuation.map { "$it" } + punctuation.flatMap { p -> punctuation.map { q -> "$p$q" } }).flatMap { pq ->
        listOf("https://example.com/a", "example.com/a", "https://example.com", "example.com").map { "$it${pq}evil.com/x" }
    }

    /** The host of each link Android makes in [text]. */
    private fun hosts(text: String): List<String?> = links(text).map { Uri.parse(it).host?.lowercase() }

    private fun onExample(host: String?) = host == "example.com" || host?.endsWith(".example.com") == true

    @Test
    fun `a trusted address links only to its own host`() {
        // Raw, some of these do link elsewhere, so a clean result below is the guard's doing.
        assertTrue(combinations.any { row -> hosts(row).any { !onExample(it) } })
        assertTrue(hosts("https://example.com/a%zevil.com/x").any { !onExample(it) })
        val guard = OutboundGuard(setOf("example.com"))
        val wrong = (stopsEarly + combinations).mapNotNull { row ->
            val sent = guard.text(row)
            val others = hosts(sent).filterNot(::onExample)
            if (others.isEmpty()) null else "$row -> $sent: $others"
        }
        assertEquals(emptyList(), wrong)
    }

    private fun links(text: String): List<String> {
        val spannable = SpannableString(text)
        Linkify.addLinks(spannable, Linkify.WEB_URLS)
        return spannable.getSpans(0, spannable.length, URLSpan::class.java).map { it.url }
    }

    @Test
    fun `Android links none of it`() {
        // The linkifier does link raw rows, so a row without links below is the guard's doing.
        assertTrue(links("4821.attacker.com-backup.json").isNotEmpty())
        assertTrue(links("v1.203.0.113.7").isNotEmpty())
        val guard = OutboundGuard(emptySet())
        for (row in addressRows + fileNames) {
            val sent = guard.text(row)
            assertEquals(emptyList(), links(sent), "$row -> $sent")
        }
        for (name in fileNames) assertEquals(name, guard.text(name))
    }
}
