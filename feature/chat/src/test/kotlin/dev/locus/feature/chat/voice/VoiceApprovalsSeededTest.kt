package dev.locus.feature.chat.voice

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.testing.SeededRule
import dev.locus.core.testing.shorterLists
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.random.Random

/**
 * An answer with a word for no, without one for yes, or too long never approves by voice, and a yes alone never confirms
 * (docs/design/voice-mode.md), in every language: checked on random sentences of answer words and [OTHER_WORDS].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class VoiceApprovalsSeededTest {
    /** What was heard in a language, a word at a time, each with what is said or written after it. */
    private data class Heard(val language: String, val words: List<Pair<String, String>>) {
        val text get() = words.joinToString("") { it.first + it.second }
    }

    private val answers: Map<String, VoiceAnswers> = LANGUAGES.associateWith { tag ->
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
        voiceWords(context.createConfigurationContext(config).resources).answers
    }

    private fun Heard.reply(confirming: Boolean) = VoiceApprovals.parse(text, confirming, answers.getValue(language))

    private fun rule(sentence: Random.(VoiceAnswers) -> List<String>) = SeededRule(
        cases = CASES,
        shorter = { heard: Heard -> shorterLists(heard.words).map { heard.copy(words = it) } },
        show = { "\"${it.text}\" (${it.language})" },
    ) { r ->
        val language = LANGUAGES.random(r)
        Heard(language, r.sentence(answers.getValue(language)).map { word -> r.written(word) to GAPS.random(r) })
    }

    private fun Random.written(word: String) = when (nextInt(4)) {
        0 -> word.uppercase(Locale.ROOT)
        1 -> word.replaceFirstChar { it.uppercase() }
        2 -> word.replace('\'', '\u2019')
        else -> word
    }

    private fun Random.others(max: Int) = List(nextInt(max + 1)) { OTHER_WORDS.random(this) }

    private fun Random.yes(answers: VoiceAnswers) = (answers.yes + answers.yesPhrases + answers.confirms).random(this)

    /** Neither step may approve [this]: what it was taken for, or null. */
    private fun Heard.approved(): String? = listOf(false, true).firstNotNullOfOrNull { confirming ->
        reply(confirming).takeIf { it == VoiceReply.ALLOW || it == VoiceReply.CONFIRM }?.let { "taken for $it, confirming: $confirming" }
    }

    @Test
    fun `an answer with a no in it never approves, whatever is said around it`() = rule { answers ->
        (others(2) + answers.negations.random(this) + List(nextInt(3)) { yes(answers) } + others(2)).shuffled(this)
    }.holds { heard ->
        val no = answers.getValue(heard.language).negations
        // A smaller version of the sentence may have lost its no.
        if (heard.words.any { VoiceAnswers.normalize(it.first) in no }) heard.approved() else null
    }

    @Test
    fun `an answer without a yes in it stays unclear`() = rule { others(9) }.holds { heard ->
        listOf(false, true).map { heard.reply(it) }.firstOrNull { it != VoiceReply.UNCLEAR }?.let { "taken for $it" }
    }

    @Test
    fun `a long sentence never answers, though it says yes`() = rule { answers ->
        (List(nextInt(1, 4)) { yes(answers) } + List(nextInt(7, 14)) { OTHER_WORDS.random(this) }).shuffled(this)
    }.holds { heard ->
        // Numbers and emoji aren't words, and a smaller version may be short enough to answer.
        val long = heard.words.count { (word, _) -> word.any(Char::isLetter) } > 6
        if (long) listOf(false, true).map { heard.reply(it) }.firstOrNull { it != VoiceReply.UNCLEAR }?.let { "taken for $it" } else null
    }

    @Test
    fun `a yes alone never confirms`() = rule { answers -> (List(nextInt(1, 4)) { (answers.yes + answers.yesPhrases).random(this) } + others(3)).shuffled(this) }
        .holds { heard -> heard.reply(confirming = true).takeIf { it != VoiceReply.UNCLEAR }?.let { "taken for $it" } }

    private companion object {
        const val CASES = 10_000
        val LANGUAGES = listOf("en-US", "es", "pt-BR", "zh-Hans-CN", "ar")

        /** What the recognizer may put between two words. */
        val GAPS = listOf(" ", " ", " ", ", ", ". ", "? ", "! ", " - ", "\u2026 ", "\n", "\u3002", "\uFF0C ", " \u00BF")

        /** Words that hold no answer word in any of the languages. */
        val OTHER_WORDS = listOf(
            "banana", "the", "file", "please", "what", "tomorrow", "yesterday", "allowance", "surely", "okra", "acceptable", "maybe", "wait", "I", "it's",
            "archivo", "ma\u00F1ana", "qu\u00E9", "tal vez", "clarinete", "arquivo", "amanh\u00E3", "talvez", "porque", "\u82F9\u679C", "\u4ECA\u5929", "\u6587\u4EF6", "\u4E5F\u8BB8", "7", "\uD83D\uDE00",
            "\u0645\u0644\u0641", "\u063A\u062F\u0627", "\u0631\u0628\u0645\u0627", "\u062A\u0641\u0627\u062D\u0629",
        )
    }
}
