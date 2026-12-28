package dev.locus.core.browser

import dev.locus.core.model.SiteOrigin
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicLong

/** Why the field for a sign-in code went away before a code was filled in ([CodeStep.Ended]). */
enum class CodeEnd {
    /** The user opened the page itself, or handed back: nothing to say about the field. */
    OPENED,

    /** Another page, tab or field than the one the offer was for. */
    CHANGED,

    /** The offer's time was up ([HandOvers.LIMIT_MS]). */
    TIMED_OUT,

    /** The page didn't confirm the fill. */
    FAILED,
}

/** What the "Your turn" card says about a sign-in code (docs/design/browser.md, "A sign-in code, typed in the chat"). */
sealed interface CodeStep {
    /** The card has a field; what's typed goes to [offer]. */
    data class Offered(val offer: CodeOffer) : CodeStep

    /** A code was given and Locus is putting it into the page at [origin]. */
    data class Filling(val origin: String) : CodeStep

    /** The field is gone, for [reason]. */
    data class Ended(val reason: CodeEnd) : CodeStep
}

/**
 * The one page, document and field a code may go into, for one hand-over. It takes one code, once, and none after it
 * ended ([end]). It never holds the code where something could print or store it: not a data class, no toString.
 */
class CodeOffer(
    /** The exact origin the code goes to, by the browser's own record: `https://accounts.example.com`. */
    val origin: String,
    internal val ref: String,
    internal val doc: String,
    private val maxLength: Int,
) {
    internal sealed interface Answer {
        class Code(val code: String) : Answer
        data object None : Answer
    }

    /** Tells this offer's typed text from another's. Says nothing about the page. */
    val id: Long = ids.incrementAndGet()

    internal val answer = CompletableDeferred<Answer>()

    /** Why the offer is over; null while a code may still be filled. */
    @Volatile internal var over: CodeEnd? = null
        private set

    /** Hands over what the user [typed]. False when it isn't a code, and nothing happened. A code for an offer that ended is dropped. */
    fun give(typed: String): Boolean {
        val code = CodeRules.clean(typed)?.takeIf { maxLength < 0 || it.length <= maxLength } ?: return false
        answer.complete(Answer.Code(code))
        return true
    }

    internal fun sameAs(other: CodeOffer): Boolean = origin == other.origin && doc == other.doc && ref == other.ref

    internal fun end(reason: CodeEnd) {
        if (over == null) over = reason
        answer.complete(Answer.None)
    }

    private companion object {
        val ids = AtomicLong()
    }
}

/** When a code field is offered, and what counts as a code. Pure; each rule has its own test (`CodeRulesTest`). */
object CodeRules {
    private const val MIN = 4
    private const val MAX = 10

    /** Longer input than this is no code with some blanks in it, whatever is in it. */
    private const val MAX_TYPED = 40

    /**
     * [typed] as a code: 4 to 10 letters or digits (ASCII; another script's digits become ASCII ones), blanks and dashes
     * removed. Null for anything else.
     */
    fun clean(typed: String): String? {
        val code = typed.filterNot { it.isWhitespace() || it == '-' || it in DASHES }
            .map { if (it.isDigit()) Character.digit(it, 10).digitToChar() else it }.joinToString("")
        return code.takeIf { typed.length <= MAX_TYPED && it.length in MIN..MAX && it.all(::plain) }
    }

    private fun plain(c: Char): Boolean = c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z'

    /**
     * Whether a message someone sends while a code is waited for has one in it: a word of code
     * length with a digit, a run of digits, or nothing but capitals that are no word: with a dash, or without a vowel.
     */
    fun looksLikeCode(text: String): Boolean =
        DIGITS.containsMatchIn(text) || LETTERS.matches(text.trim()) || text.split(WORDS).any { word -> clean(word)?.any(Char::isDigit) == true }

    /**
     * The field on [form] a code may go into, or null: verified, in the top frame, on [origin]; no password or
     * new-password field anywhere; exactly one visible code field in the top document, which takes a whole code
     * (not one box of several) and whose form submits to the same site.
     */
    fun field(form: LoginForm?, origin: String): LoginForm.Field? {
        val fields = form?.takeIf { answers(it, origin) }?.fields.orEmpty()
        val password = fields.any { it.kind == "password" || it.kind == "new-password" }
        return fields.filter { it.kind == "code" && it.visible && it.topDocument }.singleOrNull()
            ?.takeIf { !password && takesWholeCode(it) && it.actions.all { a -> LoginRules.sameSite(a, origin) } }
    }

    /** The helper's own answer, for the top frame's document at [origin]. */
    private fun answers(form: LoginForm, origin: String): Boolean {
        val trusted = form.verified && form.doc != null
        return trusted && form.top && SiteOrigin.of(form.origin) == origin
    }

    private fun takesWholeCode(field: LoginForm.Field): Boolean = field.takesCode == true && field.maxLength != null

    /**
     * The origin of the page at [url] when a code may go there at all: HTTPS (or the phone's loopback), and not a site
     * the run may have been steered to ([LoginRules.reachRefusal], with an unknown history counted as outside content).
     */
    fun origin(url: String?, sources: Set<String>?, namedHosts: Set<String>, vouched: (String) -> Boolean): String? {
        val origin = SiteOrigin.of(url)?.takeIf(SiteOrigin::secureEnough) ?: return null
        return origin.takeIf { LoginRules.reachRefusal(it, sources ?: setOf("unknown"), namedHosts, vouched(it)) == null }
    }

    /**
     * Finds [code] as a page may print it: in capitals or small letters, in another script's digits, in one piece anywhere,
     * or with a few blanks, dashes, line breaks or other signs between its characters, as boxes for single digits read.
     * Spread out it isn't looked for inside a longer number.
     */
    fun spread(code: String): Regex {
        val each = code.map { c -> if (c in '0'..'9') ZEROS.map { it + (c - '0') }.joinToString("", "[", "]") else Regex.escape("$c") }
        return Regex("${each.joinToString("")}|(?<!\\p{Nd})${each.joinToString(GAP)}(?!\\p{Nd})", RegexOption.IGNORE_CASE)
    }

    /** Between two characters of a code: signs and blanks, also written as JSON escapes. */
    private const val GAP = "(?:\\\\[nrt]|\\\\u[0-9a-fA-F]{4}|[^\\p{L}\\p{N}]){0,8}"

    /** The zeros of the digits pages print codes in: ASCII, Arabic, Persian, Devanagari and full width. */
    private const val ZEROS = "0\u0660\u06F0\u0966\uFF10"

    private val DIGITS = Regex("(?<!\\p{Nd})\\p{Nd}(?:[\\s\\u00A0-]?\\p{Nd}){3,9}(?!\\p{Nd})")
    private val LETTERS = Regex("[A-Z]{2,5}-[A-Z]{2,5}|[B-DF-HJ-NP-TV-XZ]{4,10}")
    private val WORDS = Regex("[^\\p{L}\\p{Nd}-]+")
    private const val DASHES = "\u2010\u2011\u2012\u2013\u2014\u2015\u2212"
}

/**
 * The codes users gave lately, by chat, so what the browser returns is scrubbed of them for [KEEP_MS]. In memory only,
 * and never printed.
 */
internal class GivenCodes(private val clock: () -> Long) {
    private class Given(val key: String, val values: List<String>, val until: Long)

    private val given = mutableListOf<Given>()

    @Synchronized fun add(key: String, values: List<String>) {
        drop()
        given += Given(key, values, clock() + KEEP_MS)
    }

    @Synchronized fun of(key: String): List<String> {
        drop()
        return given.filter { it.key == key }.flatMap { it.values }
    }

    @Synchronized fun forget(key: String) {
        given.removeAll { it.key == key }
    }

    private fun drop() {
        if (given.isEmpty()) return
        val now = clock()
        given.removeAll { it.until <= now }
    }

    companion object {
        const val KEEP_MS = 10 * 60_000L
    }
}
