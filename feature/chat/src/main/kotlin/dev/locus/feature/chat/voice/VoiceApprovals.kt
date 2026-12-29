package dev.locus.feature.chat.voice

import dev.locus.core.agent.ApprovalFlag
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.approvalCommand
import dev.locus.core.agent.showsAsWritten
import dev.locus.feature.chat.SpeechText

/** What voice mode heard in answer to an approval. */
internal enum class VoiceReply { ALLOW, DENY, CONFIRM, UNCLEAR }

/**
 * Approvals in voice mode (docs/design/voice-mode.md). Only a plain Ask-level request may be answered
 * by voice, and then only with two steps: "allow" (or "yes"), then the confirmation word "confirm".
 * Anything flagged by taint, the safety reviewer, a tool's own confirmation (payment-like actions) or
 * a scope limit, any request whose flags are unknown, and any with more to it than is said aloud, needs a tap on the screen. Pure, so it is
 * unit tested.
 */
internal object VoiceApprovals {

    /** Why [request] can't be answered by voice, said aloud and shown; null when voice may answer it. */
    fun tapReason(request: ApprovalRequest, words: VoiceWords = VoiceWords()): String? {
        val flags = request.flags
        return when {
            // Voice reads only the one-line summary; the note that would be saved is on the card
            // (docs/design/memory-approval.md). Whatever the reason it asks.
            isMemoryChange(request) -> words.tapMemory
            request.reviewerNote != null -> words.tapReviewer
            flags == null -> words.tapUnknown
            ApprovalFlag.MUST_CONFIRM in flags -> words.tapMustConfirm
            ApprovalFlag.TAINTED in flags -> words.tapTainted
            ApprovalFlag.PRIVATE_DATA in flags -> words.tapPrivateData
            ApprovalFlag.SKILL_SCOPE in flags || ApprovalFlag.ESCALATED in flags -> words.tapScope
            !saidAloud(request, words) -> words.tapMore
            else -> null
        }
    }

    /** A memory_save or memory_forget card: what it writes is only readable on screen. */
    fun isMemoryChange(request: ApprovalRequest): Boolean = request.preview?.memory != null || request.toolName in MEMORY_TOOLS

    private val MEMORY_TOOLS = setOf("memory_save", "memory_forget")

    /** Whether voice may answer [request]. */
    fun voiceAllowed(request: ApprovalRequest, words: VoiceWords = VoiceWords()): Boolean = tapReason(request, words) == null

    /**
     * What the request would do, as speech: its summary's first line without Markdown, the tool's line
     * in the app's language when it has one ([VoiceWords.approvalLine]).
     */
    fun spokenSummary(request: ApprovalRequest, words: VoiceWords = VoiceWords()): String {
        val first = words.approvalLine(request).lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
        val action = SpeechText.prepare(first, words.speech).trimEnd('.', ' ').ifBlank { request.toolName.replace('_', ' ') }
        return request.origin?.let { words.fill(words.helperWants, it.label, action) } ?: words.fill(words.locusWants, action)
    }

    /** The first question, for a request voice may answer. */
    fun askPrompt(request: ApprovalRequest, words: VoiceWords = VoiceWords()): String = words.fill(words.askPrompt, spokenSummary(request, words))

    /** For a request only a tap can answer. */
    fun tapPrompt(request: ApprovalRequest, reason: String, words: VoiceWords = VoiceWords()): String =
        words.fill(words.tapPrompt, spokenSummary(request, words), reason)

    /** Longer answers are conversation, not a yes or no: never read approval into them. */
    private const val MAX_WORDS = 6

    /**
     * Reads an answer, in English or the app's language ([answers]). While [confirming], only a confirm
     * word ("confirm", "confirmar", "确认") allows; "yes" alone is not enough, so a stray yes can't
     * approve. Either way nothing else may be said with it ([onlyApproves]), and a question ("allow this?") approves nothing. Any negation wins over a yes: "don't allow" denies,
     * and "yes no" is unclear rather than either. Chinese has no spaces between words, so there a word counts when it is in
     * what was heard.
     */
    fun parse(heard: String, confirming: Boolean, answers: VoiceAnswers = VoiceAnswers()): VoiceReply {
        val words = words(heard)
        if (words.isEmpty() || words.size > MAX_WORDS) return VoiceReply.UNCLEAR
        val joined = words.joinToString(" ")
        val negated = words.any { has(it, answers.negations) }
        val yes = words.any { has(it, answers.yes) } || answers.yesPhrases.any { " $it " in " $joined " }
        val confirm = words.any { has(it, answers.confirms) }
        return when {
            // "don't allow", "do not confirm", "no": a negation decides, whatever else was said with it,
            // unless it comes with a plain yes word too ("yes no"), which is unclear.
            negated && (yes || confirm) && !negatesAction(words, answers) -> VoiceReply.UNCLEAR
            negated -> VoiceReply.DENY
            heard.any { it in QUESTION_MARKS } || !onlyApproves(joined, answers) -> VoiceReply.UNCLEAR
            confirming && confirm -> VoiceReply.CONFIRM
            confirming -> VoiceReply.UNCLEAR
            yes || confirm -> VoiceReply.ALLOW
            else -> VoiceReply.UNCLEAR
        }
    }

    /**
     * Every word of [heard] is one for yes or confirm, or one that adds nothing to it ([ADDS_NOTHING]). A word this doesn't know
     * may turn the answer around, so Locus asks again instead of guessing.
     */
    private fun onlyApproves(heard: String, answers: VoiceAnswers): Boolean {
        val known = answers.yes + answers.confirms + ADDS_NOTHING
        val rest = (answers.yesPhrases + PLEASE).fold(" $heard ") { text, phrase -> text.replace(" $phrase ", " ") }
        val said = rest.split(' ').filter { it.isNotEmpty() }
        // The longest first: a short one may be a part of it.
        val parts = known.filter(::unspaced).sortedByDescending { it.length }
        return said.filterIndexed { i, word -> word !in known && !agreesTo(said, i, answers.yes) }
            .all { word -> unspaced(word) && parts.fold(word) { left, part -> left.replace(part, "") }.isEmpty() }
    }

    /** "Please" in Arabic, only as the whole phrase: its first word on its own is "who". */
    private const val PLEASE = "من فضلك"

    private const val QUESTION_MARKS = "?؟？"

    /** What people say around a yes in Locus's languages, as [VoiceAnswers.normalize] writes it. None of these changes an answer. */
    private val ADDS_NOTHING = setOf(
        "i", "it", "that", "this", "please", "and", "just", "now",
        "yo", "lo", "esto", "eso", "por", "favor", "eu", "o", "isso", "isto", "agora", "ahora",
        "我", "请", "吧", "了", "这个", "现在",
        "انا", "هذا", "هذه", "ذلك", "بذلك", "به", "رجاء", "الان",
    )

    /** [word] is one of [set], or, in a language written without spaces, holds one. */
    private fun has(word: String, set: Set<String>): Boolean = word in set || (unspaced(word) && set.any { unspaced(it) && it in word })

    /** "don't allow", "do not approve", "not confirmed", "never allow", "不允许": a negation right before the action word. */
    private fun negatesAction(words: List<String>, answers: VoiceAnswers): Boolean {
        val action = answers.yes + answers.confirms
        return words.zipWithNext().any { (a, b) -> a in answers.negators && (b in action) } ||
            words.windowed(3).any { (a, b, c) -> a == "do" && b == "not" && (c in action) } ||
            words.any { w -> unspaced(w) && answers.negators.any { n -> unspaced(n) && action.any { unspaced(it) && "$n$it" in w } } }
    }

    private fun words(text: String): List<String> =
        VoiceAnswers.normalize(text).split(NOT_LETTERS).map { it.trim('\'') }.filter { it.isNotEmpty() }

    private val NOT_LETTERS = Regex("[^\\p{L}']+")
}

/**
 * The word at [i] is part of "to that" after a yes ("موافق على ذلك", "موافق عليه"). Elsewhere the same letters are the
 * name Ali, so they count only there.
 */
private fun agreesTo(said: List<String>, i: Int, yes: Set<String>): Boolean =
    said.getOrNull(i - 1) in yes && (said[i] == "عليه" || said[i] == "علي" && said.getOrNull(i + 1) in THAT)

private val THAT = setOf("ذلك", "هذا", "هذه")

/** Han, kana and Hangul: written without spaces between words. */
private fun unspaced(word: String): Boolean = word.any { Character.UnicodeScript.of(it.code) in UNSPACED }

private val UNSPACED = setOf(Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL)

/**
 * Whether [VoiceApprovals.spokenSummary] says all of [request]: its summary is the whole call ([ApprovalRequest.lineSaysAll]), on
 * one line, no word of it is lost in speech (an address is said as "link"), and nothing in it is a sign or a character a voice
 * leaves out.
 */
private fun saidAloud(request: ApprovalRequest, words: VoiceWords): Boolean {
    val line = words.approvalLine(request).lines().filter { it.isNotBlank() }.singleOrNull()
    val command = approvalCommand(request.argumentsJson).orEmpty()
    val plain = showsAsWritten(request.summary + command) && command.all { it.isLetterOrDigit() || it == ' ' }
    return line != null && plain && request.lineSaysAll && letters(line) == letters(SpeechText.prepare(line, words.speech)) && onlyPunctuation(line)
}

private fun letters(text: String): String = text.filter { it.isLetterOrDigit() }

/**
 * Whether every sign in [line] is one a sentence has, where a sentence has it: `notes.md` and `well-known` read as words, while
 * the `>` of `a > b`, the dash of `-5` and a `;` between two words are signs the ear doesn't get.
 */
private fun onlyPunctuation(line: String): Boolean = line.indices.all { i ->
    val c = line[i]
    val before = line.getOrNull(i - 1)
    val after = line.getOrNull(i + 1)?.isLetterOrDigit() == true
    when {
        c.isLetterOrDigit() || c == ' ' || c in QUOTES -> true
        c in JOINERS && after -> before?.isLetterOrDigit() == true
        else -> c in ENDS && !after && before != null && before != ' '
    }
}

private const val QUOTES = "“”‘’\"'`«»「」\u2066\u2068\u2069"
private const val JOINERS = ".-_"
private const val ENDS = ".,:;?!…。，：；？！、،؛؟"
