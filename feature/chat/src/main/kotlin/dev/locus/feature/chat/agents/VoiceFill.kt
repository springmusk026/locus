package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitOption
import dev.locus.core.data.acp.AcpElicitValue
import dev.locus.core.data.acp.AcpElicitation
import dev.locus.core.data.acp.SecretLevel
import dev.locus.core.data.attention.QuestionReplies
import dev.locus.feature.chat.voice.VoiceAnswers

/*
 * A spoken answer filled into a coding agent's question card (docs/design/voice-mode.md, "Questions: spoken answer,
 * tapped Send"). Only a form that is one choice or one short text: the same shape a notification answers in place
 * (QuestionReplies), which for Claude's AskUserQuestion is a choice and an optional "Other" text. Never a question that
 * asks for a password, token or key, in a field or in its own words, nor a text answer to one that may ([voiceSecret]).
 * Nothing here sends: the card's Send stays a tap.
 */

/**
 * What voice put into a question's card: the field it filled ([values]), the other field a spoken answer could go in,
 * emptied ([cleared], so a choice and an "Other" text are never both set), and what it says it filled in ("PostgreSQL").
 * Fields voice doesn't fill are left as the user set them.
 */
internal data class VoiceFill(val values: Map<String, AcpElicitValue>, val said: String, val cleared: Set<String> = emptySet())

/**
 * A [VoiceFill] on its way to the card: [seq] counts the fills, so saying the same answer again after changing it on the
 * card still puts it back.
 */
internal data class VoiceSuggestion(val seq: Int, val fill: VoiceFill) {
    /** [values] with the fill applied: its field set, the other voice field emptied, the rest as they were. */
    fun applyTo(values: Map<String, AcpElicitValue>): Map<String, AcpElicitValue> = values - fill.cleared + fill.values
}

/** The choice and the text field a spoken answer can go into, or null when voice can't fill [request] in. */
internal fun voiceFillFields(request: AcpElicitation): Pair<AcpElicitField.Choice?, AcpElicitField.Text?>? {
    val level = request.secretLevel
    val replies = QuestionReplies.of(request).takeIf { request.mode == AcpElicitation.Mode.FORM && level != SecretLevel.CERTAIN }
    // A question that may ask for a secret keeps its choice, never the spoken text ([voiceSecret]).
    val text = replies?.reply?.takeIf { level == SecretLevel.NONE }
    return replies?.takeIf { it.choice != null || text != null }?.let { it.choice to text }
}

/**
 * Why voice takes no spoken answer to [request] for its secret ([AcpElicitation.secretLevel]): [SecretLevel.CERTAIN] when
 * its words or a text field surely ask for a password, token or key; [SecretLevel.MAYBE] when they may and the only
 * answer voice could take is spoken text. A maybe question with a choice keeps the choice: it is read and its choice
 * can be said, and words that name no option are missed, not typed in. Null: voice may take it.
 */
internal fun voiceSecret(request: AcpElicitation): SecretLevel? = when (request.secretLevel) {
    SecretLevel.CERTAIN -> SecretLevel.CERTAIN
    SecretLevel.MAYBE -> SecretLevel.MAYBE.takeIf { voiceFillFields(request) == null && QuestionReplies.of(request).reply != null }
    SecretLevel.NONE -> null
}

internal fun voiceFillable(request: AcpElicitation): Boolean = voiceFillFields(request) != null

/**
 * [heard] as [request]'s answer: the choice it names first, else the text field (Claude's "Other"); null when it fits
 * neither, or the field would refuse it (too long, not an option).
 */
internal fun voiceFill(request: AcpElicitation, heard: String, words: ChoiceWords = ChoiceWords()): VoiceFill? {
    val (choice, text) = voiceFillFields(request) ?: return null
    val option = choice?.let { matchChoice(it.options, heard, words) }
    val said = heard.trim()
    val picked: Pair<AcpElicitField, Pair<AcpElicitValue, String>>? = when {
        choice != null && option != null -> choice to (AcpElicitValue.Text(option.value) to option.title)
        text != null && said.isNotEmpty() -> text to (AcpElicitValue.Text(said) to said)
        else -> null
    }
    return picked?.takeIf { (field, value) -> field.problem(value.first) == null }?.let { (field, value) ->
        // A new answer replaces the one voice filled in before: the other field is emptied, not left beside it.
        val other = listOfNotNull(choice, text).filter { it != field }.map { it.name }.toSet()
        VoiceFill(mapOf(field.name to value.first), value.second, other)
    }
}

/**
 * The option [heard] names: the same words (case, accents and punctuation aside), else the one option it contains or
 * that contains it (never in a no: "not now" isn't "Now"), else its number ("two", "2", "the second"). Two that fit
 * equally: none.
 */
internal fun matchChoice(options: List<AcpElicitOption>, heard: String, words: ChoiceWords = ChoiceWords()): AcpElicitOption? {
    val said = choicePhrase(heard)
    if (said.isEmpty()) return null
    val named = options.map { choicePhrase(it.title) to choicePhrase(it.value) }
    val same = options.filterIndexed { i, _ -> said == named[i].first || said == named[i].second }
    val negated = negates(heard, words.negators)
    val within = if (negated) emptyList() else options.filterIndexed { i, _ -> overlaps(said, named[i].first) }
    return when {
        same.isNotEmpty() -> same.singleOrNull()
        within.isNotEmpty() -> within.singleOrNull()
        negated -> null
        else -> ordinal(said, words)?.let { options.getOrNull(it - 1) }
    }
}

/** [heard] has a negation in it ("not now", "don't", "不要"): words keep their apostrophe, as VoiceApprovals reads them. */
private fun negates(heard: String, negators: Set<String>): Boolean =
    VoiceAnswers.normalize(heard).split(NOT_WORD_OR_APOSTROPHE).map { it.trim('\'') }.filter { it.isNotEmpty() }
        .any { w -> w in negators || (unspacedWord(w) && negators.any { unspacedWord(it) && it in w }) }

/** [said] holds the option's [title] as whole words, or is a part of it at least [MIN_PART] long ("postgres"). */
private fun overlaps(said: String, title: String): Boolean {
    if (title.isEmpty()) return false
    return contains(said, title) || (said.length >= MIN_PART && said in title)
}

/** Whether [part] is in [whole] as whole words ("I'll take SQLite"; not "yes" in "yesterday"). */
private fun contains(whole: String, part: String): Boolean = " $whole ".contains(" $part ")

/** Han, kana and Hangul: written without spaces between words. */
internal fun unspacedWord(word: String): Boolean = word.any { Character.UnicodeScript.of(it.code) in UNSPACED }

/** Lower case, no accents, punctuation as spaces, single spaces. */
internal fun choicePhrase(text: String): String = VoiceAnswers.normalize(text).split(NOT_WORD).filter { it.isNotEmpty() }.joinToString(" ")

private val NOT_WORD = Regex("[^\\p{L}\\p{N}]+")
private val NOT_WORD_OR_APOSTROPHE = Regex("[^\\p{L}\\p{N}']+")
private val UNSPACED = setOf(Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL)
private const val MIN_PART = 3
