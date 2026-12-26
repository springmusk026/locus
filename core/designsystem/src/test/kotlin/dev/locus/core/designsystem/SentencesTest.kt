package dev.locus.core.designsystem

import android.content.res.Configuration
import android.content.res.Resources
import android.text.format.DateUtils
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** Translated words put together: a time inside a sentence, and sentences one after the other. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SentencesTest {

    private fun resources(locale: Locale): Resources {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
        return context.createConfigurationContext(config).resources
    }

    private val english = resources(Locale.US)
    private val now = 1_794_312_000_000L // 2026-11-10 12:00 UTC

    @Test
    fun `a relative time inside a sentence lowercases only its first letter`() {
        assertEquals("5 minutes ago", relativeTimeInSentence(english, now - 5 * DateUtils.MINUTE_IN_MILLIS, now))
        assertEquals("just now", relativeTimeInSentence(english, now - 1_000, now))
        val yesterday = relativeTime(english, now - DateUtils.DAY_IN_MILLIS, now)
        assertEquals(yesterday.replaceFirstChar { it.lowercase(Locale.US) }, relativeTimeInSentence(english, now - DateUtils.DAY_IN_MILLIS, now))
    }

    @Test
    fun `a date a week or more away keeps its capitals`() {
        val old = now - 8 * DateUtils.DAY_IN_MILLIS
        val date = relativeTime(english, old, now)
        // "Nov 2": the month keeps its capital in "checked Nov 2"; lowercasing it all read "checked nov 2".
        assertEquals(date, relativeTimeInSentence(english, old, now))
        assertNotEquals(date.lowercase(), relativeTimeInSentence(english, old, now))
    }

    @Test
    fun `the first letter is lowercased the language's way and the rest keeps its capitals`() {
        assertEquals("hace 5 min, GPU", "Hace 5 min, GPU".lowercaseFirst(Locale.forLanguageTag("es")))
        assertEquals("ıstanbul", "Istanbul".lowercaseFirst(Locale.forLanguageTag("tr")))
        assertEquals("", "".lowercaseFirst(Locale.US))
    }

    @Test
    fun `sentences join with a space, and in Chinese with none`() {
        assertEquals("Locus stopped. Nothing was sent.", english.joinSentences(listOf("Locus stopped.", "Nothing was sent.")))
        assertEquals("A. B. C.", english.joinSentences(listOf("A.", "B.", "C.")))
        assertEquals("Only.", english.joinSentences(listOf("Only.")))
        assertEquals("", english.joinSentences(emptyList()))
        assertEquals("Paró. Nada.", resources(Locale.forLanguageTag("es")).joinSentences(listOf("Paró.", "Nada.")))
        assertEquals("تم. لا شيء.", resources(Locale.forLanguageTag("ar")).joinSentences(listOf("تم.", "لا شيء.")))
        assertEquals("已切换。未确认。", resources(Locale.forLanguageTag("zh-Hans")).joinSentences(listOf("已切换。", "未确认。")))
    }

    @Test
    fun `a list of words has the comma of the language`() {
        assertEquals("Mon, Fri", resources(Locale.ENGLISH).wordList(listOf("Mon", "Fri")))
        assertEquals("الاثنين، الجمعة", resources(Locale.forLanguageTag("ar")).wordList(listOf("الاثنين", "الجمعة")))
        assertEquals("周一、周五", resources(Locale.forLanguageTag("zh-Hans")).wordList(listOf("周一", "周五")))
    }
}
