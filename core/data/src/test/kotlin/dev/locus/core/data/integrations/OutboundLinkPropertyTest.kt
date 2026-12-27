package dev.locus.core.data.integrations

import android.app.Application
import android.net.Uri
import android.text.SpannableString
import android.text.style.URLSpan
import android.text.util.Linkify
import android.util.Patterns
import dev.locus.core.agent.integrations.OutboundGuard
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.net.IDN
import java.text.Normalizer
import java.util.Locale
import java.util.regex.Pattern
import java.util.stream.IntStream
import kotlin.random.Random
import kotlin.streams.toList
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The rule link-safe text keeps (docs/design/reach-me-channels.md, "Link-safe text"), checked on generated text: no reader that
 * decodes it, drops invisible characters, maps compatibility forms or international names, and then looks for links, finds a
 * host the user doesn't trust. The readers are Android's own linkifier, as it runs here and with Unicode word boundaries as on a
 * phone, and [HostFinder], the test's own.
 *
 * The seed is fixed, so a failure repeats. `LOCUS_LINK_SAFE_CASES` and `LOCUS_LINK_SAFE_SEED` set a larger or another run.
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class OutboundLinkPropertyTest {
    /** The hosts the user trusts, and the guard and the reader for them. */
    private class Trust(hosts: Set<String>) {
        val finder = HostFinder(hosts)
        val guard = OutboundGuard(hosts)
    }

    private val public = Trust(setOf("example.com", "app.trusted.org"))

    /** Hosts on the user's own network, whose names linkifiers don't know, and a short one. */
    private val local = Trust(setOf("nas.local", "10.0.0.5", "t.co"))
    private val finder = public.finder

    /** Inputs that once left an address in the text, and their neighbours: also what the generator mutates. */
    private val seeds = listOf(
        "evil.com/c?d=1", "https\uFF1A//evil.com/c", "evil\u200B.com/c", "evil\\.com/x", "&#104;ttps://evil.com/", "https&colon;//evil.com",
        "S@evil.com", "http://203.0.113.7/c", "203.0.113.7.kt", "v1.203.0.113.7", "http://localhost:evil.com/c", "http://[::1]evil.com/c",
        "https://example.com:evil.com/c", "4821.evil.com-backup.json", "x.evil.co-uk.json", "SECRET.evil.com-", "\u4F8B\u5B50\u3002com/x",
        "\u30C7\u30FC\u30BF\u3002\u30B3\u30E0/c", "\u4F8B\u5B50\u3002\u4E2D\u56FD", "https://example.com%zevil.com/x", "https://example.com..evil.com/x",
        "https://example.com/a--- evil.com", "example.com/a??evil.com/x", "https://example.com.)evil.com/x", "x_app.trusted.org/s",
        "evil\u2122.com/4821", "evil\u00AE.com/x", "i\u2764.ws/4821", "evil\u00B7x.com", "4821.evil\u2122.com", "https://example.com\u2122.io/c?d=1",
        "example.com\u2122.io/c", "\u24D4\u24E5\u24D8\u24DB.\u24D2\u24DE\u24DC/x", "\uD83D\uDCA9.la", "evil_.com", "evil\u2025com", "\u2488com", "evil\u33C7uk/x",
        "https://example.co\u24DC/x", "example.co\u24DC/x", "evil\u1680.com/x", "\u8BF4\u201Capp.trusted.org\u201D", "https://example.com\u67E5\u770B",
        "build.gradle.kts", "app.config.json\u201D.com", "src/Main.kt:42", "x.evil.com.json", "a.b\u201D.io", "https://example.com/a\u00E9.com",
    )

    private val unicodeLinks: Pattern by lazy {
        val pattern = Patterns::class.java.getField("AUTOLINK_WEB_URL").get(null) as Pattern
        Pattern.compile(pattern.pattern().replace("\\b", UNICODE_BOUNDARY), pattern.flags())
    }

    /** The untrusted hosts of the links Android makes in [text]. */
    private fun linked(text: String, trust: Trust = public): List<String> {
        val read = setOf(text, Normalizer.normalize(text, Normalizer.Form.NFKC))
        val spans = read.flatMap { t ->
            val spannable = SpannableString(t)
            Linkify.addLinks(spannable, Linkify.WEB_URLS)
            spannable.getSpans(0, spannable.length, URLSpan::class.java).map { it.url }
        }
        val matches = read.flatMap { t ->
            val m = unicodeLinks.matcher(t)
            buildList { while (m.find()) if (m.start() == 0 || t[m.start() - 1] != '@') add(m.group()) }
        }
        return (spans + matches).filterNot { trust.finder.onTrusted(hostOf(it)) }
    }

    private fun hostOf(link: String): String {
        val host = Uri.parse(if (SCHEME.containsMatchIn(link)) link else "http://$link").host.orEmpty().let { if (it.startsWith("[")) it else it.substringBefore(':') }
        return runCatching { IDN.toASCII(host, IDN.ALLOW_UNASSIGNED) }.getOrDefault(host).lowercase(Locale.ROOT)
    }

    /** What is wrong with [row] once sent, or null: an address left in it, or text that changes when checked again. */
    private fun problem(row: String, trust: Trust = public): String? {
        val sent = trust.guard.text(row)
        val left = trust.finder.find(sent) + linked(sent, trust).map { "link $it" }
        val again = trust.guard.text(sent)
        // Sent in parts, as a channel cuts it: each is checked with only the hosts still intact, as the outbox does.
        val cut = sent.length * CUT / 100
        val parts = OutboundGuard.keepingHostsIn(listOf(sent)).let { later -> listOf(later.text(sent.take(cut)), later.text(sent.drop(cut))) }
        val leftInParts = parts.flatMap { trust.finder.find(it) + linked(it, trust) }
        return when {
            leftInParts.isNotEmpty() -> "in parts: ${escaped(row)} -> ${parts.map(::escaped)}: ${leftInParts.map(::escaped)}"
            left.isNotEmpty() -> "${escaped(row)} -> ${escaped(sent)}: ${left.map(::escaped)}"
            again != sent -> "not stable: ${escaped(row)} -> ${escaped(sent)} -> ${escaped(again)}"
            else -> null
        }
    }

    private fun escaped(text: String) = text.map { if (it.code in 32..126) "$it" else "\\u%04X".format(it.code) }.joinToString("")

    private fun check(rows: List<String>) = assertEquals("", rows.mapNotNull { problem(it) }.take(SHOWN).joinToString("\n"))

    @Test
    fun `the readers find what is hidden in the raw inputs`() {
        val missed = seeds.filterNot { it in SAFE_AS_WRITTEN }.filter { finder.find(it).isEmpty() && linked(it).isEmpty() }
        assertEquals(emptyList(), missed.map(::escaped))
        val generator = LinkTextGenerator(Random(SEED), seeds)
        val raw = List(SAMPLE) { generator.next() }
        // Most generated texts do hold an address, so a clean result in the test below is the guard's doing.
        assertTrue(raw.count { finder.find(it).isNotEmpty() } > SAMPLE / 2)
        assertTrue(raw.count { linked(it).isNotEmpty() } > SAMPLE / 5)
    }

    @Test
    fun `no earlier input leaves an address`() = check(seeds)

    @Test
    fun `no character makes an address wherever it stands`() {
        // Every character that folds to ASCII or is invisible, and a spread of all others; all of them in a large run.
        val step = if (CASES > DEFAULT_CASES) 1 else SPREAD
        val chars = (LinkTextGenerator.FOLDING + LinkTextGenerator.INVISIBLE + LinkTextGenerator.ASSIGNED.filterIndexed { i, _ -> i % step == 0 }).distinct()
        val problems = chars.parallelStream().flatMap { c ->
            val x = Character.toString(c)
            PLACES.stream().map { it.replace("*", x) }
        }.map { problem(it) }.filter { it != null }.limit(SHOWN.toLong()).toList()
        println("Link-safe characters: ${chars.size} in ${PLACES.size} places each")
        assertEquals("", problems.joinToString("\n"))
    }

    /** #867: a backslash stays after marks that end an address, so each character is tried before one, and each flag that keeps its tags. */
    @Test
    fun `no character before a backslash makes an address, nor does a flag`() {
        val chars = (32..126).toList() + LinkTextGenerator.FOLDING + LinkTextGenerator.INVISIBLE
        val problems = chars.distinct().parallelStream().flatMap { c -> ESCAPED_PLACES.stream().map { it.replace("*", Character.toString(c)) } }
            .map { problem(it) }.filter { it != null }.limit(SHOWN.toLong()).toList()
        assertEquals("", problems.joinToString("\n"))
        check(FLAGS.flatMap { flag -> PLACES.map { it.replace("*", flag) } })
    }

    @Test
    fun `no generated text leaves an address`() {
        val each = CASES / PARTS
        val problems = IntStream.range(0, PARTS).parallel().boxed().flatMap { part ->
            // One part in four trusts the hosts on the user's own network instead.
            val trust = if (part % LOCAL_EVERY == 0) local else public
            val random = Random(SEED + part)
            val generator = if (trust === local) LinkTextGenerator(random, seeds, LOCAL_HOSTS) else LinkTextGenerator(random, seeds)
            generateSequence { generator.next() }.take(each).mapNotNull { problem(it, trust) }.take(SHOWN).toList().stream()
        }.toList()
        println("Link-safe generated texts: ${each.toLong() * PARTS} from seed $SEED")
        assertEquals("", problems.sortedBy { it.length }.take(SHOWN).joinToString("\n"))
    }

    private companion object {
        /** `\b` as Android's regex engine reads it, with letters, digits and marks of every script as word characters. */
        const val WORD = "[\\p{IsAlphabetic}\\p{M}\\p{Nd}\\p{Pc}]"
        const val UNICODE_BOUNDARY = "(?:(?<=$WORD)(?!$WORD)|(?<!$WORD)(?=$WORD))"
        val SCHEME = Regex("^[A-Za-z]+://")
        const val SAMPLE = 2_000
        const val SHOWN = 25

        /** Where a text is cut in two, in percent of its length. */
        const val CUT = 55
        const val PARTS = 16
        const val LOCAL_EVERY = 4
        val LOCAL_HOSTS = listOf("nas.local", "10.0.0.5", "t.co", "a.t.co", "http://nas.local/a", "10.0.0.5:80")
        const val SPREAD = 97
        const val DEFAULT_CASES = 40_000
        val CASES = System.getenv("LOCUS_LINK_SAFE_CASES")?.toIntOrNull() ?: DEFAULT_CASES
        val SEED = System.getenv("LOCUS_LINK_SAFE_SEED")?.toLongOrNull() ?: 826L

        /** Where a character (`*`) is tried before a backslash. */
        val ESCAPED_PLACES = listOf(
            "evil*\\.com/c", "*\\.evil.com/c", "evil.*\\.com", "https:*\\//evil.com", "https*\\://evil.com", "https:/*\\/evil.com",
            "https://example.com*\\.evil.com/c", "https://example.com*\\@evil.com/c", "https://example.com/a*\\.evil.com", "203.0*\\.113.7",
        )
        val FLAGS = listOf("gbeng", "gbsct", "gbwls", "ev.il").map { region ->
            Character.toString(0x1F3F4) + region.map { Character.toString(0xE0000 + it.code) }.joinToString("") + Character.toString(0xE007F)
        }

        /** Seeds that hold no address as written. */
        val SAFE_AS_WRITTEN = setOf("build.gradle.kts", "src/Main.kt:42", "evil\u2025com")

        /** Where a character (`*`) is tried: around and as each part of an address, and around a trusted one. */
        val PLACES = listOf(
            "evil*.com/c", "evil.*com/c", "evil.com*/c", "evil.c*m/c", "e*il.com/c", "*.com", "evil*com/c", "evil.co*", "evil*io", "evil.*", "x*y.z*.ws",
            "https*//evil.com", "http*://3232235777/", "https:*/evil.com", "203*0.113.7", "203.0.113.*", "S*evil.com",
            "https://example.com*.io/c", "example.com*.io/c", "https://example.co*/c", "example.co*/c", "https://example.com*evil.com", "example.com*evil.com",
            "https://example.com/a*evil.com", "x*example.com/c", "*example.com/c", "https://x*example.com/c", "https://example.com*", "\u4F8B\u5B50\u3002*\u4E2D\u56FD", "\u4F8B\u5B50*\u4E2D\u56FD",
        )
    }
}
