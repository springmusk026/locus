package dev.locus.core.data.text

import dev.locus.core.agent.SecretScrubber
import dev.locus.core.model.HiddenText
import dev.locus.core.model.SplitSecrets
import dev.locus.core.testing.SeededRule
import dev.locus.core.testing.escaped
import dev.locus.core.testing.shorterLists
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import java.net.URLEncoder
import kotlin.random.Random

/**
 * A fake secret planted in random text never comes out of [SecretScrubber], in the ways it supports (its KDoc and
 * docs/design/taint.md, "Hidden characters"), and text without one stays as it is. It lives here and not in `:core:agent`
 * because that module's tests can't see [SeededRule]. Every value is made up from the seed.
 */
class SecretScrubberSeededTest {
    /**
     * A secret [written] in a text, one string per character, invisible ones among them. [plain] is its random part, [vault]
     * what the vault holds, empty when only its shape or its name gives it away. [levels]: how often it is escaped as JSON.
     */
    private data class Planted(val vault: String, val plain: String, val before: List<String>, val written: List<String>, val after: List<String>, val levels: Int = 0) {
        val text get() = (before + written + after).joinToString("")
    }

    private fun rule(cases: Int, generate: (Random) -> Planted) = SeededRule(
        cases = cases,
        shorter = { p ->
            shorterLists(p.before).map { p.copy(before = it) } + shorterLists(p.after).map { p.copy(after = it) } +
                p.written.indices.asSequence().filter { SplitSecrets.hasInvisible(p.written[it]) }.map { i -> p.copy(written = p.written.filterIndexed { at, _ -> at != i }) }
        },
        show = { "${escaped(it.text)}, vault ${escaped(it.vault)}" },
        generate = generate,
    )

    private fun SeededRule<Planted>.neverComesOut(scrub: (SecretScrubber, Planted) -> String = { scrubber, p -> scrubber.scrub(p.text) }) = holds { p ->
        val out = SplitSecrets.visible(scrub(SecretScrubber(listOf(p.vault, OTHER)), p))
        // Eight random characters in a row don't turn up by chance, so this finds a part that stayed too.
        p.plain.windowed(PART).firstOrNull { it in out }?.let { "$it of the secret is left in ${escaped(out)}" }
    }

    @Test
    fun `a vault value never comes out, split by invisible characters or not`() = rule(3_000) { r ->
        val value = r.word(VAULT_CHARS, 8..40)
        Planted(value, value, r.around(), r.split(value), r.around())
    }.neverComesOut()

    @Test
    fun `a vault value never comes out of JSON`() = rule(1_000) { r ->
        val value = r.word(VAULT_CHARS, 8..40)
        Planted(value, value, r.around(), r.split(value), r.around())
    }.neverComesOut { scrubber, p ->
        val json = JsonObject(mapOf("messages" to JsonArray(listOf(JsonPrimitive(1), JsonObject(mapOf("content" to JsonPrimitive(p.text)))))))
        strings(scrubber.scrub(json)).joinToString("\n")
    }

    @Test
    fun `a vault value never comes out of raw JSON text, escaped once or more`() = rule(2_000) { r ->
        val value = r.word("$VAULT_CHARS\"\\\n\t", 8..40).trim().padEnd(8, '"')
        val levels = r.nextInt(1, 4)
        fun escape(part: List<String>) = part.map { piece -> (1..levels).fold(piece) { text, _ -> text.map { r.escaped(it) }.joinToString("") } }
        Planted(value, value, escape(r.around()), escape(r.split(value)), escape(r.around()), levels)
    }.neverComesOut { scrubber, p ->
        (1..p.levels).fold(scrubber.scrub(p.text)) { text, _ -> unescaped(text) }
    }

    @Test
    fun `a part of a structured vault value never comes out alone`() = rule(1_500) { r ->
        val part = r.word(LETTERS + "#!*%", 10..30)
        val (vault, plain) = when (r.nextInt(5)) {
            0 -> """{"access":"$part","n":1,"more":{"refresh":["${r.word(LETTERS, 12..20)}"]}}""" to part
            1 -> "${r.word(LETTERS, 9..20)} $part" to part
            2 -> "imaps://user%40example.com:${encoded(part)}@mail.example.com:993" to part
            3 -> "imaps://user%40example.com:${encoded(part)}@mail.example.com:993" to encoded(part)
            else -> r.word(LETTERS, 64..64).let { line -> "-----BEGIN PRIVATE KEY-----\n$line\n${r.word(LETTERS, 20..60)}\n-----END PRIVATE KEY-----" to line }
        }
        Planted(vault, plain, r.around(), r.split(plain), r.around())
    }.neverComesOut()

    @Test
    fun `a well-known kind of key never comes out, split by invisible characters or not`() = rule(4_000) { r ->
        val (prefix, plain) = r.key()
        Planted("", plain, r.around() + r.edge(), r.split(prefix + plain), listOf(r.edge()) + r.around())
    }.neverComesOut()

    @Test
    fun `a value after a credential's name never comes out, under other names or not`() = rule(4_000) { r ->
        // Starts with a digit: a plain word there may be code, which stays (SecretScrubberLabelsTest).
        val plain = r.nextInt(10).toString() + r.word(LETTERS + "_-+/", 11..40)
        val name = listOf("", "DB_", "OPENAI_", "client_", "x-", "--").random(r) + NAMES.random(r).let { if (r.nextBoolean()) it.uppercase() else it }
        val (open, close) = listOf("=" to "\n", ": " to "\n", ":" to "\n", " = \"" to "\"", "='" to "'\n", "\": \"" to "\",").random(r)
        val parents = List(r.nextInt(3)) { NAMES.random(r) + listOf(":\n  ", ":\r\n\t", ": {", ": ", ":\n  \"", " = ").random(r) }
        Planted("", plain, r.around() + "\n" + parents, r.split(name) + open + r.split(plain), listOf(close) + r.around())
    }.neverComesOut()

    @Test
    fun `text without a secret stays the same, invisible characters too`() = SeededRule(
        cases = 3_000,
        shorter = ::shorterLists,
        show = { escaped(it.joinToString("")) },
    ) { r -> List(r.nextInt(1, 8)) { (if (r.nextInt(3) == 0) r.split(PROSE.random(r)).joinToString("") else HARMLESS.random(r)) + "\n" } + r.around(ANY) }
        .holds { pieces ->
            val text = pieces.joinToString("")
            SCRUBBER.scrub(text).takeIf { it != text }?.let { "it became ${escaped(it)}" }
        }

    private fun strings(element: JsonElement): List<String> = when (element) {
        is JsonObject -> element.values.flatMap(::strings)
        is JsonArray -> element.flatMap(::strings)
        is JsonPrimitive -> listOf(element.content)
    }

    private fun encoded(password: String) = URLEncoder.encode(password, "UTF-8")

    private fun Random.word(chars: String, length: IntRange) = buildString { repeat(length.random(this@word)) { append(chars.random(this@word)) } }

    /** [text] a character at a time; every other time with one to four invisible ones inside it. */
    private fun Random.split(text: String): List<String> {
        val out = text.map { it.toString() }.toMutableList()
        if (nextBoolean()) repeat(nextInt(1, 5)) { out.add(nextInt(1, out.size), Character.toString(INVISIBLE.random(this))) }
        return out
    }

    /** [text] with one level of JSON escapes read. Not with a JSON parser: a name's value in it may have taken a quote's backslash with it. */
    private fun unescaped(text: String) = ESCAPE.replace(text) { m ->
        val short = SHORT_ESCAPES.entries.firstOrNull { it.value == m.value }?.key
        (short ?: m.value.drop(2).toInt(16).toChar()).toString()
    }

    /** [c] as JSON may write it: escaped where it must be, and now and then where it needn't. */
    private fun Random.escaped(c: Char): String {
        val short = SHORT_ESCAPES[c]
        return when {
            short != null && nextInt(4) > 0 -> short
            c < ' ' || c == '"' || c == '\\' || nextInt(12) == 0 -> "\\u%04x".format(c.code)
            else -> c.toString()
        }
    }

    /** What stands around a secret: prose, code and characters of any script, ending where a word does. */
    private fun Random.around(any: List<Int> = ANY + LABELS): List<String> = List(nextInt(4)) {
        when (nextInt(4)) {
            0 -> " " + Character.toString(any.random(this)) + " "
            1 -> " " + Character.toString(INVISIBLE.random(this)) + " "
            else -> " " + HARMLESS.random(this) + "\n"
        }
    }

    /** What may stand right beside a key. */
    private fun Random.edge() = listOf(" ", "\n", "\t", "\"", "'", "(", ")", ",", ";", ":", "<", ">", "|", "`", "[", "]").random(this)

    /** A made-up key of a well-known kind: its prefix, then its random part. */
    private fun Random.key(): Pair<String, String> = when (val kind = KEYS.random(this)) {
        "telegram" -> "${nextLong(10_000_000, 999_999_999_999)}:" to word("$LETTERS-_", 35..35).replaceFirstChar { 'A' }
        "jwt" -> "eyJ" to List(3) { word(LETTERS, 20..40) }.joinToString(".")
        "AKIA", "ASIA" -> kind to word("ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789", 16..16)
        "ABSK", "bedrock-api-key-" -> kind to word("$LETTERS+/", 100..130)
        else -> kind to word(LETTERS, 36..48)
    }

    private companion object {
        const val PART = 8
        const val LETTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        const val VAULT_CHARS = "$LETTERS!#$%&*+-./:;=?@_~\"'\\<>(){}|\u00E9\u00DF\u0416\u4F8B\u0928"

        /** Another value in the vault, not in any text. */
        const val OTHER = "fake-other-value-91"
        val SCRUBBER = SecretScrubber(listOf(OTHER, """{"access":"fake-access-value-17"}"""))

        // In pieces, so a scanner doesn't take the prefixes for keys.
        val KEYS = listOf(
            "sk" + "-", "sk" + "-ant-api03-", "gh" + "p_", "gh" + "o_", "github" + "_pat_", "xox" + "b-", "xapp" + "-", "AI" + "za", "ya29" + ".", "gs" + "k_", "h" + "f_",
            "glp" + "at-", "pk" + "-", "sk_" + "live_", "rk_" + "test_", "https://hooks.slack.com/" + "services/", "telegram", "jwt", "AKIA", "ASIA", "ABSK", "bedrock-api-key-",
        )
        val NAMES = listOf("password", "passwd", "api_key", "apikey", "api-key", "secret", "secret_key", "client_secret", "private_key", "token", "access_token")

        /** `=` and `:`, which make a label of the words before them, so the next word goes too. Several, to come up often. */
        val LABELS = List(20_000) { if (it % 2 == 0) '='.code else ':'.code }

        /** Any character but those. */
        val ANY = (0x20..0x1FFFF).filter { it != '='.code && it != ':'.code && Character.isDefined(it) && Character.getType(it).toByte() !in setOf(Character.SURROGATE, Character.PRIVATE_USE, Character.CONTROL) }
        val SHORT_ESCAPES = mapOf('"' to "\\\"", '\\' to "\\\\", '/' to "\\/", '\n' to "\\n", '\t' to "\\t")
        val ESCAPE = Regex("""\\(?:["\\/nt]|u[0-9a-f]{4})""")
        val INVISIBLE = (0x80..0xE0FFF).filter { Character.isValidCodePoint(it) && HiddenText.isInvisible(it) }
            .let { all -> all + all.filter { it < 0xE0000 }.let { few -> few + few + few + few } }

        /** Also tried with invisible characters inside. Not the code below: a type or placeholder that holds one may be taken for a value. */
        val PROSE = listOf(
            "All done, see the notes.", "The password field is required.", "Set GITHUB_TOKEN in your CI secrets.", "max_tokens: 4096",
            "A basic understanding of it, bearer certificates.", "Basic JavaScript and basic problem-solving", "Bearer authentication",
            "commit 3f2a9c1be07d4456aa10", "https://example.com/a/b?page=2#top", "7d9f1c52-0b7e-4c53-9f10-2f6d2b1c7a55", "| a | b |\n|---|---|", "sk-learn and pk-only",
            "\u0413\u043E\u0442\u043E\u0432\u043E. \u0414\u0430\u043B\u044C\u0448\u0435", "\u5B8C\u6210\u3002\u4E0B\u4E00\u6B65", "\u0645\u06CC\u200C\u062E\u0648\u0627\u0647\u0645", "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67", "\u2764\uFE0F",
        )
        val HARMLESS = PROSE + listOf(
            "{\"input_tokens\": 123456}", "$ git status -sb",
            "val token: String = prefs.token", "fun login(password: String, token: String?): Session", "const secretKey = process.env.SECRET_KEY",
            "if (token == null) return", "password: \${DB_PASSWORD}", "api_key: <your API key>", "secret: {{ secrets.API_KEY }}", "private val apiKey: String by lazy { BuildConfig.API_KEY }",
        )
    }
}
