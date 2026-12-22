package dev.locus.core.data.integrations

import android.app.Application
import android.text.SpannableString
import android.text.style.URLSpan
import android.text.util.Linkify
import dev.locus.core.agent.integrations.OutboundGuard
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Link-safe text (docs/design/reach-me-channels.md, "Link-safe text") read by Android's own linkifier: nothing in it
 * becomes a link, file names that stay as written included.
 */
@RunWith(RobolectricTestRunner::class)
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
