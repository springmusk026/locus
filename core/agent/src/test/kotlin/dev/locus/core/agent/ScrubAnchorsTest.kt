package dev.locus.core.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [ScrubAnchors] never says no where [SecretScrubber] or [AuditRedactor] would change a text (#847): over every string
 * in their own tests, and over random texts with planted keys, plain and inside JSON once and twice escaped.
 */
class ScrubAnchorsTest {
    private fun escaped(text: String) = Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(text))

    /** [text] as it is, as a JSON string once and twice, and with slashes escaped as some JSON writers do (`\/`). */
    private fun forms(text: String) = listOf(text, escaped(text), escaped(escaped(text))).flatMap { listOf(it, it.replace("/", "\\/")) }

    /** Whether any of the scrubbers this guards would change [text]. */
    private fun changes(text: String, vault: List<String> = emptyList()): Boolean {
        val redactor = AuditRedactor(vault)
        val arguments = runCatching { Json.parseToJsonElement(redactor.arguments(text)) != Json.parseToJsonElement(text) }.getOrElse { redactor.arguments(text) != text }
        return SecretScrubber(vault).scrub(text) != text || redactor.text(text) != text || arguments
    }

    private fun assertCovered(text: String, vault: List<String> = emptyList()) {
        if (!changes(text, vault)) return
        val anchors = ScrubAnchors(vault)
        forms(text).forEach { assertTrue(anchors.mayHold(it), "said no, but a scrub changes it: $it") }
    }

    @Test
    fun `every pattern the scrubber runs has its anchors, so a new pattern can't be forgotten`() {
        assertEquals(SecretScrubber.RULES.map { it.pattern }.toSet(), ScrubAnchors.BY_PATTERN.keys)
        assertTrue(listOf(AuditRedactor.QUERY_SECRET.pattern, AuditRedactor.URL_PASSWORD.pattern).all { it in ScrubAnchors.REDACTOR })
        // Each word-shaped pattern's anchors are written in lowercase and found in a match.
        SecretScrubber.TOKEN_SHAPES.forEach { regex -> assertTrue(regex.pattern in ScrubAnchors.BY_PATTERN, regex.pattern) }
    }

    @Test
    fun `every sample in the scrubber's and the Activity log's own tests is covered`() {
        val dir = File("src/test/kotlin/dev/locus/core/agent")
        val files = dir.listFiles { f -> f.name.startsWith("SecretScrubber") || f.name.startsWith("AuditRedactor") }.orEmpty()
        assertTrue(files.size >= 6, files.joinToString())
        val samples = files.flatMap { KotlinStrings.of(it.readText()) }.distinct()
        assertTrue(samples.size > 300, "only ${samples.size} samples")
        var changed = 0
        samples.forEach { sample ->
            if (changes(sample)) changed++
            assertCovered(sample)
            assertCovered("{\"value\":${escaped(sample)}}")
        }
        assertTrue(changed > 60, "only $changed samples change")
    }

    @Test
    fun `random texts with planted keys are covered, plain and escaped`() {
        val random = Random(847)
        var planted = 0
        repeat(3000) {
            val key = Keys.any(random)
            val text = Keys.prose(random) + key + Keys.prose(random)
            if (changes(text)) planted++
            assertCovered(text)
        }
        assertTrue(planted > 2700, "only $planted of 3000 planted keys are scrubbed at all")
    }

    @Test
    fun `a vault value is found by its longest plain run, and one without makes every text a yes`() {
        val random = Random(855)
        repeat(500) {
            val value = Keys.vaultValue(random)
            val text = Keys.prose(random) + value + Keys.prose(random)
            assertCovered(text, listOf(value))
            assertTrue(ScrubAnchors(listOf(value)).mayHold(text) || !changes(text, listOf(value)))
        }
        // Only quotes, slashes and backslashes, which JSON may escape: no run to look for, so every text is a yes.
        assertTrue(ScrubAnchors(listOf("\"/\\\"/\\\"/")).mayHold("nothing here"))
        // A password with symbols keeps its run: `x7#Kp!2q@Lm9` is looked for whole.
        assertFalse(ScrubAnchors(listOf("x7#Kp!2q@Lm9")).mayHold("nothing here"))
        assertTrue(ScrubAnchors(listOf("x7#Kp!2q@Lm9")).mayHold("it is X7#KP!2Q@LM9 now"))
        assertFalse(ScrubAnchors(listOf("correct-horse-77")).mayHold("plain words about the weather"))
    }

    @Test
    fun `ordinary text is mostly a no, and escapes or hidden characters are always a yes`() {
        val anchors = ScrubAnchors()
        assertFalse(anchors.mayHold("Here is the summary you asked for. The build passed on the first try."))
        assertFalse(anchors.mayHold("""{"kind":"text","text":"Hello there, how are you?"}"""))
        assertTrue(anchors.mayHold("""{"text":"\u0041 letter"}"""))
        assertTrue(anchors.mayHold("sk-ab\u200Bcd"))
        assertTrue(anchors.mayHold("bot 123456789:"))
        assertFalse(anchors.mayHold("at 12:30 we met"))
        // A whole-key name ends at its quote: `"pin"` is one, `shipping` isn't.
        assertTrue(anchors.mayHold("""{"PIN":"1234"}"""))
        assertTrue(anchors.mayHold("""{\"pin\":\"1234\"}"""))
        assertFalse(anchors.mayHold("shipping and mapping"))
        // Android folds these into `s` and `k` under (?i): always looked at.
        assertTrue(anchors.mayHold("\u017Fecret_key=hunter22xyz"))
        assertTrue(anchors.mayHold("api_\u212Aey=hunter22xyz"))
        assertTrue(anchors.mayHold("""{"url":"https:\/\/admin:hunter22@db.example.com"}"""))
    }
}

/** Made-up keys of every shape the scrubber knows, and prose to plant them in. Built from pieces so scanners don't flag the file. */
internal object Keys {
    private const val ALNUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    private const val UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    private const val B64 = ALNUM + "+/"

    private fun run(random: Random, chars: String, n: Int) = String(CharArray(n) { chars[random.nextInt(chars.length)] })

    private val shapes: List<(Random) -> String> = listOf(
        { "s" + "k-" + run(it, ALNUM, 24) },
        { "gh" + "p_" + run(it, ALNUM, 30) },
        { "github" + "_pat_" + run(it, ALNUM, 30) },
        { "xo" + "xb-1234567890-" + run(it, ALNUM, 12) },
        { "xa" + "pp-1-A" + run(it, ALNUM, 20) },
        { "https://hooks.slack" + ".com/services/T0/B0/" + run(it, ALNUM, 24) },
        { "AI" + "za" + run(it, ALNUM, 35) },
        { "ya" + "29." + run(it, ALNUM, 30) },
        { "123456789" + ":" + run(it, ALNUM, 35) },
        { "gs" + "k_" + run(it, ALNUM, 30) },
        { "h" + "f_" + run(it, ALNUM, 30) },
        { "gl" + "pat-" + run(it, ALNUM, 20) },
        { "p" + "k-" + run(it, ALNUM, 20) },
        { "s" + "k_live_" + run(it, ALNUM, 24) },
        { "ey" + "J" + run(it, ALNUM, 12) + "." + run(it, ALNUM, 12) + "." + run(it, ALNUM, 12) },
        { "AK" + "IA" + run(it, UPPER, 16) },
        { "AB" + "SK" + run(it, B64, 80) },
        { "-----BEGIN " + "PRIVATE KEY-----\n" + run(it, B64, 64) + "\n-----END " + "PRIVATE KEY-----" },
        { "Authorization: Bearer " + run(it, ALNUM, 24) },
        { "password=" + run(it, ALNUM, 12) },
        { "\"api_key\": \"" + run(it, ALNUM, 16) + "\"" },
        { "DB_PASSWORD='" + run(it, ALNUM, 10) + "'" },
        { "aws_secret_access_key = " + run(it, B64, 40) },
        { "https://admin:" + run(it, ALNUM, 10) + "@db.example.com/x" },
        { "https://cb.example/done?code=" + run(it, ALNUM, 12) + "&state=1" },
        { "{\"name\":\"PIN\",\"value\":\"" + run(it, UPPER, 6) + "\"}" },
        { "{\"password\":\"" + run(it, ALNUM, 8) + "\"}" },
    )

    private val words = listOf(
        "the", "build", "passed", "café", "数据", "keyboard", "mapping", "token", "count", "see", "https://example.com/a",
        "{", "}", "\"", "\\", "\n", "\t", ":", "=", "12:30", "x", "émoji 🙂", "$", "%s", "[secret]",
    )

    fun any(random: Random): String = shapes[random.nextInt(shapes.size)](random)

    fun prose(random: Random): String = (0 until random.nextInt(1, 8)).joinToString(" ", " ", " ") { words[random.nextInt(words.size)] }

    /** A vault value: letters, digits and symbols, sometimes without any long plain run. */
    fun vaultValue(random: Random): String = run(random, "$ALNUM!#%&*_-.~\"\\/ ", random.nextInt(6, 30)).trim().ifEmpty { "fallback-77" }
}

/** The string literals in Kotlin source, with literals joined by `+` read as one string, and `${…}` kept as written. */
internal object KotlinStrings {
    fun of(source: String): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        var pending: StringBuilder? = null
        while (i < source.length) {
            when {
                source.startsWith("//", i) && pending == null -> i = source.indexOf('\n', i).let { if (it < 0) source.length else it }
                source.startsWith("\"\"\"", i) -> {
                    val end = source.indexOf("\"\"\"", i + 3).let { if (it < 0) source.length else it }
                    pending = (pending ?: StringBuilder()).append(source, i + 3, end)
                    i = joined(source, end + 3) ?: run { out += pending.toString(); pending = null; end + 3 }
                }
                // A character literal ('"', '\''), not the start of a string.
                source[i] == '\'' -> i = Regex("""\G'(?:\\.|[^'\\])'""").find(source, i)?.range?.last?.plus(1) ?: (i + 1)
                source[i] == '"' -> {
                    val (text, end) = quoted(source, i + 1)
                    pending = (pending ?: StringBuilder()).append(text)
                    i = joined(source, end) ?: run { out += pending.toString(); pending = null; end }
                }
                else -> i++
            }
        }
        return out
    }

    /** The index of the next literal after `+`, or null when none follows. */
    private fun joined(source: String, from: Int): Int? {
        val m = Regex("""\G\s*\+\s*(?=")""").find(source, from) ?: return null
        return m.range.last + 1
    }

    private fun quoted(source: String, from: Int): Pair<String, Int> {
        val sb = StringBuilder()
        var i = from
        while (i < source.length && source[i] != '"' && source[i] != '\n') {
            val c = source[i]
            when {
                c == '\\' && i + 1 < source.length -> {
                    val e = source[i + 1]
                    if (e == 'u' && i + 5 < source.length) {
                        sb.append(source.substring(i + 2, i + 6).toInt(16).toChar())
                        i += 6
                    } else {
                        sb.append(mapOf('n' to '\n', 't' to '\t', 'r' to '\r', 'b' to '\b').getOrDefault(e, e))
                        i += 2
                    }
                }
                c == '$' && source.getOrNull(i + 1) == '{' -> {
                    var depth = 0
                    val start = i
                    do {
                        if (source[i] == '{') depth++ else if (source[i] == '}') depth--
                        i++
                    } while (depth > 0 && i < source.length)
                    sb.append(source, start, i)
                }
                else -> {
                    sb.append(c)
                    i++
                }
            }
        }
        return sb.toString() to i + 1
    }
}
