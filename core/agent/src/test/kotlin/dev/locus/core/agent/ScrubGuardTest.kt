package dev.locus.core.agent

import dev.locus.core.model.SplitSecrets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * [SecretScrubber] skips the patterns [ScrubGuard] rules out (#906) and must give exactly what running them all gives.
 * [everyPattern] is the old way, kept here as the reference: every pattern over every text, in order.
 */
class ScrubGuardTest {
    private val vault = listOf("correct-horse-77", "x7#Kp!2q@Lm9", "https://bot:Zq81hunter@db.example.com/x", "482913")
    private val scrubbers = listOf(
        SecretScrubber(),
        SecretScrubber(vault),
        SecretScrubber(vault, vaultLabel = "[redacted: saved secret]"),
        // Labels that hold a pattern's own words, so a replacement can make a later pattern's match.
        SecretScrubber(vault, vaultLabel = "token=", patternLabel = "password: hunter2hunter2 sk-"),
    )
    private val labels = listOf("[secret]", "[secret]", "[redacted: saved secret]", "token=")

    /** [SecretScrubber.scrub] as it was before the guard. */
    private fun everyPattern(scrubber: SecretScrubber, vaultLabel: String, text: String): String {
        val split = scrubber.secrets.any(SplitSecrets::hasInvisible) || SplitSecrets.hasInvisible(text)
        var out = SplitSecrets.values(text, scrubber.secrets, vaultLabel, 6)
        for (s in scrubber.secrets) if (out.contains(s)) out = out.replace(s, vaultLabel)
        for (rule in scrubber.patterns) {
            if (split) out = rule.replaceSplit(out)
            out = rule.replace(out)
        }
        return out
    }

    /** [AuditRedactor.withAddressSecrets] as it was: both address patterns over every text. */
    private fun everyAddress(text: String): String {
        val query = AuditRedactor.QUERY_SECRET.replace(text) { it.groupValues[1] + "[secret]" }
        return AuditRedactor.URL_PASSWORD.replace(everyPattern(scrubbers[0], "[secret]", query)) { it.groupValues[1] + ":[secret]@" }
    }

    /** Whether any scrubber changes [text], having checked that each gives what [everyPattern] gives. */
    private fun assertSame(text: String): Boolean {
        val may = ScrubGuard.mayMatch(text)
        SecretScrubber.RULES.forEachIndexed { i, regex ->
            if (may and (1 shl i) == 0) assertTrue(!regex.containsMatchIn(text), "ruled out, but it matches: ${regex.pattern.take(40)} in $text")
        }
        assertEquals(everyAddress(text), AuditRedactor.withAddressSecrets(text, "[secret]", scrubbers[0]::scrub), text)
        return scrubbers.indices.count { i ->
            val expected = everyPattern(scrubbers[i], labels[i], text)
            assertEquals(expected, scrubbers[i].scrub(text), text)
            expected != text
        } > 0
    }

    private fun escaped(text: String) = Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(text))

    private fun mixedCase(text: String, random: Random) = String(CharArray(text.length) { if (random.nextBoolean()) text[it].uppercaseChar() else text[it].lowercaseChar() })

    /** [key] at the start, in the middle and at the end, beside other scripts, broken over lines, and in JSON. */
    private fun places(key: String): List<String> {
        val half = key.length / 2
        val around = listOf("" to "", "" to " and more", "Use " to " now", "see " to "", "x" to "x", "_" to "_", "数据" to "数据", "é" to "é", "🙂" to "🙂", "\n" to "\r\n", "\"" to "\"", "(" to ");", "a=" to "&b=1", "\u00A0" to "\u3000")
        val plain = around.map { (before, after) -> before + key + after } +
            listOf("\n", "\r\n", "\\n", " ", "\u200B", "\u00AD", "\u2003").map { key.take(half) + it + key.drop(half) } +
            listOf(key + key, "$key $key", key.dropLast(1), key.drop(1), key.replace(" ", "\n"), key.replace(" ", "\t"))
        return plain.flatMap { listOf(it, escaped(it), escaped(escaped(it))) }
    }

    @Test
    fun `there is a bit for each pattern, and only text with its words sets it`() {
        assertTrue(SecretScrubber.RULES.size < Int.SIZE_BITS)
        assertEquals(0, ScrubGuard.mayMatch("The build passed on the first try, see https://example.com/a at 12:30"))
        // Words without a value after them, which made every pattern run before.
        assertEquals(0, ScrubGuard.mayMatch("a token, the key and my password are secret; no authorization, basically"))
        assertNotEquals(0, ScrubGuard.mayMatch("password : x"))
        // Letters Android's regex folds into ASCII: nothing is ruled out.
        val every = (1 shl SecretScrubber.RULES.size) - 1
        AnchorMachine.FOLDED.forEach { assertEquals(every, ScrubGuard.mayMatch("a${it}b"), "U+%04X".format(it.code)) }
    }

    @Test
    fun `every letter outside ASCII that case folding turns into ASCII is known, or can't be part of a match`() {
        val folding = (0x80..0xFFFF).map(Int::toChar).filter { c ->
            !c.isSurrogate() && listOf(c.uppercase(), c.lowercase(), c.uppercase().lowercase()).any { s -> s.all { it.code < 0x80 } }
        }
        // ICU folds the dotless i to itself, and the ligatures to letters no name in a case-insensitive pattern has together.
        val harmless = "\u0131" + "\uFB00\uFB01\uFB02\uFB03\uFB04\uFB05\uFB06"
        assertEquals((AnchorMachine.FOLDED + harmless).toSet(), folding.toSet() + '\u1E9E')
        val names = SecretScrubber.RULES.filter { "(?i)" in it.pattern }.flatMap { ScrubAnchors.BY_PATTERN.getValue(it.pattern) }.map { it.text } + ScrubGuard.CREDENTIAL_NAMES
        assertTrue(names.none { name -> listOf("ff", "fi", "fl", "st").any { it in name } }, names.toString())
    }

    @Test
    fun `every string in the scrubber's and the Activity log's own tests gives the same`() {
        val files = File("src/test/kotlin/dev/locus/core/agent").listFiles { f -> f.name.startsWith("SecretScrubber") || f.name.startsWith("AuditRedactor") }.orEmpty()
        val samples = files.flatMap { KotlinStrings.of(it.readText()) }.distinct()
        assertTrue(samples.size > 300, "only ${samples.size} samples")
        val random = Random(906)
        val changed = samples.count { sample -> listOf(sample, escaped(sample), mixedCase(sample, random), "数$sample\u00A0").count(::assertSame) > 0 }
        assertTrue(changed > 60, "only $changed samples change")
    }

    @Test
    fun `every key shape gives the same wherever it is, in any case, beside any script and in JSON`() {
        val random = Random(906)
        val matched = BooleanArray(SecretScrubber.RULES.size)
        val texts = Fragments.shapes(random).flatMap { key ->
            SecretScrubber.RULES.forEachIndexed { i, regex -> if (regex.containsMatchIn(key)) matched[i] = true }
            listOf(key, key.lowercase(), key.uppercase(), mixedCase(key, random)).flatMap(::places)
        }
        texts.parallelStream().forEach { assertSame(it) }
        val missing = SecretScrubber.RULES.filterIndexed { i, _ -> !matched[i] }
        assertTrue(missing.isEmpty(), "no sample for ${missing.map { it.pattern.take(40) }}")
    }

    @Test
    fun `random texts of key fragments and ordinary words give the same`() {
        val random = Random(906)
        // Made one after the other, so they are the same each time; checked on all cores.
        val changed = List(RANDOM_TEXTS) { Fragments.text(random) }.parallelStream().filter(::assertSame).count()
        // Both kinds: texts with something to take out, and texts without.
        assertTrue(changed in RANDOM_TEXTS / 10..RANDOM_TEXTS * 9 / 10, "$changed of $RANDOM_TEXTS change")
    }

    private companion object {
        const val RANDOM_TEXTS = 40_000
    }
}

/** Pieces of keys, names, separators and prose, put together at random. Built from parts so scanners don't flag the file. */
private object Fragments {
    private const val ALNUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

    private fun run(random: Random, n: Int, chars: String = ALNUM) = String(CharArray(n) { chars[random.nextInt(chars.length)] })

    private val names = listOf(
        "api_key", "api-key", "apiKey", "authorization", "password", "passwd", "secret", "secret_key", "secretKey", "client_secret", "private_key", "private-key-id",
        "privateKeyId", "token", "access_token", "session_token", "sessionToken", "x-amz-security-token", "aws_secret_access_key", "secretAccessKey", "aws_session_token",
        "DB_PASSWORD", "x-api-key", "max_tokens", "--password", "key", "tokens", "pass", "secretary", "monkey",
    )
    private val assigns = listOf("=", ": ", "\": \"", ":", " = ", ":=", "' : '", "==", "        :", "         =", " ", "\n:", "\\\": \\\"", "\u00A0:", "`=`", "")
    private val prefixes = listOf(
        "s" + "k-", "gh" + "p_", "gh" + "s_", "github" + "_pat_", "xo" + "xb-", "xa" + "pp-", "https://hooks.slack" + ".com/services/", "AI" + "za", "ya" + "29.", "123456789" + ":",
        "1234567" + ":", "gs" + "k_", "h" + "f_", "gl" + "pat-", "p" + "k-", "r" + "k-", "s" + "k_live_", "r" + "k_test_", "ey" + "J", "AK" + "IA", "AS" + "IA", "AB" + "SK",
        "bedrock" + "-api-key-", "-----BEGIN " + "PRIVATE KEY-----", "-----BEGIN RSA " + "PRIVATE KEY-----\n", "-----END " + "PRIVATE KEY-----", "Bearer ", "basic ", "bearer\t", "Basic\n",
    )
    private val prose = listOf(
        " ", " ", "\n", "\r\n", "\t", ".", ",", ";", "\"", "'", "\\", "\\n", "\\u0041", "&", "?", "(", ")", "{", "}", "/", "-", "_", "=", ":", "the build passed", "val x: String", "task-list",
        "Asia", "disk-", "basic idea", "café", "数据", "🙂", "\u00A0", "\u200B", "\u00AD", "\u200D", "\u0131", "\u0130", "ſecret", "\u212Aey", "pa\u00DFword", "\uFF1A", "\u2003",
        "[secret]", "[redacted: password]", "correct-horse-77", "correct-horse", "x7#Kp!2q@Lm9", "482913", "Zq81hunter", "$1", "\${NAME}", "%s", "https://a:b@c.d/e?token=f&sig=g",
    )

    fun shapes(r: Random): List<String> = prefixes.flatMap { listOf(it + run(r, 70), it + run(r, 16, "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789")) } +
        ("ey" + "J" + run(r, 12) + "." + run(r, 12) + "." + run(r, 12)) +
        ("-----BEGIN RSA " + "PRIVATE KEY-----\nProc-Type: 4,ENCRYPTED\n\n" + run(r, 64) + "\n" + run(r, 20) + "\n-----END RSA " + "PRIVATE KEY-----") +
        ("-----BEGIN " + "PRIVATE KEY-----\\n" + run(r, 64) + "\\n" + run(r, 9)) +
        listOf("https://a.example/cb?code=", "http://a.example/x&TOKEN=", "?sig=", "postgres://admin:hunter22@db.example/", "ftp://u:p@h").map { it + run(r, 20) } +
        names.flatMap { name -> assigns.take(3).map { name + it + run(r, 40) } }

    private fun cased(random: Random, text: String) = when (random.nextInt(4)) {
        0 -> text.uppercase()
        1 -> text.lowercase()
        else -> text
    }

    private fun piece(r: Random): String = when (r.nextInt(8)) {
        0 -> cased(r, names[r.nextInt(names.size)])
        1 -> cased(r, names[r.nextInt(names.size)]) + assigns[r.nextInt(assigns.size)] + run(r, r.nextInt(4, 44))
        2 -> assigns[r.nextInt(assigns.size)]
        3 -> cased(r, prefixes[r.nextInt(prefixes.size)])
        4 -> prefixes[r.nextInt(prefixes.size)] + run(r, r.nextInt(8, 70), "$ALNUM-_")
        5 -> run(r, r.nextInt(1, 45), "$ALNUM+/=.-_")
        else -> prose[r.nextInt(prose.size)]
    }

    fun text(r: Random): String = (0 until r.nextInt(1, 9)).joinToString(if (r.nextBoolean()) "" else " ") { piece(r) }
}
