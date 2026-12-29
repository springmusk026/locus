package dev.locus.core.designsystem

import dev.locus.core.model.withAsciiDigits
import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import dev.locus.core.model.ApprovalValue
import java.time.DayOfWeek
import java.util.Locale
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The approval lines' strings say in English exactly what the tools' `describe` says (the audit log's
 * words), phrase by phrase and count by count, and every phrase has its words in each language with the
 * call's values kept as they are.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ApprovalLinesResourcesTest {

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun resources(locale: Locale): Resources {
        val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
        return context.createConfigurationContext(config).resources
    }

    private val english = resources(Locale.US)
    private val translations = listOf(Locale.forLanguageTag("es"), Locale.forLanguageTag("pt-BR"), Locale.forLanguageTag("zh-Hans-CN"), Locale.forLanguageTag("ar")).map(::resources)
    private val placeholder = Regex("""%(\d+)\$([sd])""")

    /** Each phrase with values for its placeholders: words for `%s`, [count] for `%d`. */
    private fun lines(count: Int) = ApprovalPhrase.entries.map { p ->
        val template = if (p.plural && count == 1) p.englishOne!! else p.english
        val values = placeholder.findAll(template).map { it.groupValues[1].toInt() to it.groupValues[2] }.distinct().sortedBy { it.first }
            .map { (n, type) -> if (type == "d") count else "value$n" }.toList()
        ApprovalLineText(p, values, count = count.takeIf { p.plural })
    }

    @Test
    fun everyPhraseSaysTheToolsEnglish() {
        for (count in listOf(1, 2, 5)) {
            lines(count).forEach { assertEquals(it.english, it.asString(english), "${it.phrase} count=$count") }
        }
    }

    @Test
    fun everyPhraseIsTranslatedAndKeepsItsValues() {
        for (r in translations) {
            lines(3).forEach { line ->
                val said = line.asString(r)
                line.args.forEach { v -> assertTrue(v.toString() in said.withAsciiDigits(), "${line.phrase} lost $v: $said") }
            }
            assertNotEquals(ApprovalLineText(ApprovalPhrase.DELETE_TO_TRASH, "a.txt").english, ApprovalLineText(ApprovalPhrase.DELETE_TO_TRASH, "a.txt").asString(r))
        }
    }

    @Test
    fun aLineInsideALineIsWordedInTheSameLanguage() {
        val line = ApprovalLineText(ApprovalPhrase.COMMIT, ApprovalLineText(ApprovalPhrase.COMMIT_ALL_CHANGES), "Fix it")
        assertEquals("Commit all changes: “Fix it”", line.asString(english))
        val spanish = resources(Locale.forLanguageTag("es"))
        assertEquals("Hacer commit de todos los cambios: “Fix it”", line.asString(spanish))
    }

    @Test
    fun aLengthAndDaysAreWordedInTheSameLanguage() {
        val spanish = resources(Locale.forLanguageTag("es"))
        val chinese = resources(Locale.forLanguageTag("zh-Hans-CN"))
        for (seconds in listOf(1, 60, 600, 3_661, 5_400, 86_400)) {
            val line = ApprovalLineText(ApprovalPhrase.ASK_CLOCK_TIMER, ApprovalValue.Length(seconds))
            assertEquals(line.english, line.asString(english))
        }
        val timer = ApprovalLineText(ApprovalPhrase.ASK_CLOCK_TIMER, ApprovalValue.Length(600))
        assertEquals("Ask Clock for a timer: 10 minutes", timer.english)
        assertTrue("10 minutos" in timer.asString(spanish), timer.asString(spanish))
        assertTrue("分钟" in timer.asString(chinese), timer.asString(chinese))
        val alarm = ApprovalLineText(ApprovalPhrase.ASK_CLOCK_ALARM_DAYS, "07:00", ApprovalValue.Days(listOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY)))
        assertEquals("Ask Clock for an alarm at 07:00, every week on Mon, Wed", alarm.english)
        assertEquals(alarm.english, alarm.asString(english))
        assertTrue("周一、周三" in alarm.asString(chinese), alarm.asString(chinese))
    }

    @Test
    fun inArabicEachValueIsIsolatedLineByLine() {
        val arabic = resources(Locale.forLanguageTag("ar"))
        assertEquals("تشغيل: \u2066ls\u2069", ApprovalLineText(ApprovalPhrase.RUN_COMMAND, "ls").asString(arabic))
        assertEquals("تشغيل: \u2066cd app\u2069\n\u2066ls\u2069", ApprovalLineText(ApprovalPhrase.RUN_COMMAND, "cd app\nls").asString(arabic))
        assertEquals("\u2066+12\u2069", arabic.leftToRight("+12"))
        assertEquals("+12", english.leftToRight("+12"))
    }

    @Test
    fun inArabicAnAddressMadeOfSeveralValuesStaysWhole() {
        val arabic = resources(Locale.forLanguageTag("ar"))
        val publish = ApprovalLineText(ApprovalPhrase.CLOUDFLARE_PUBLISH, "site", "my-page").asString(arabic)
        assertTrue("\u2066\u2066my-page\u2069.workers.dev\u2069" in publish, publish)
        val upload = ApprovalLineText(ApprovalPhrase.SFTP_UPLOAD, "a.txt", "prod", "/var/www").asString(arabic)
        assertTrue("\u2066\u2066prod\u2069:\u2066/var/www\u2069\u2069" in upload, upload)
        val comment = ApprovalLineText(ApprovalPhrase.GITHUB_COMMENT, "me/repo", "12").asString(arabic)
        assertTrue("\u2069#\u2068" in comment && comment.count { it == '\u2066' } == 1, comment)
        // A path that starts with an Arabic name still reads from its start; a title reads by its own first letter.
        assertTrue("\u2066مشروع/src/a.kt\u2069" in ApprovalLineText(ApprovalPhrase.DELETE_TO_TRASH, "مشروع/src/a.kt").asString(arabic))
        assertTrue("\u2068قهوة\u2069" in ApprovalLineText(ApprovalPhrase.FORGET, "قهوة").asString(arabic))
    }

    @Test
    fun invisibleDirectionCharactersAreWrittenOutInEveryLanguage() {
        val line = ApprovalLineText(ApprovalPhrase.DELETE_TO_TRASH, "a\u2069\u202Eb.txt")
        for (tag in listOf("en-US", "es", "pt-BR", "zh-Hans-CN", "ar")) {
            val said = localizedApprovalSummary(resources(Locale.forLanguageTag(tag)), line.english + "\nwhy \u202Eit", line)
            assertTrue("a[U+2069][U+202E]b.txt" in said && said.endsWith("why [U+202E]it"), said)
        }
        assertEquals("plain", directionShown("plain"))
    }

    @Test
    fun theCardWordsTheLineAndKeepsWhyItAsks() {
        val line = ApprovalLineText(ApprovalPhrase.RUN_COMMAND, "rm -rf build")
        val summary = "Run: rm -rf build\nThis run read a web page, so Locus asks."
        assertEquals(summary, localizedApprovalSummary(english, summary, line))
        val spanish = resources(Locale.forLanguageTag("es"))
        assertEquals("Ejecutar: rm -rf build\nThis run read a web page, so Locus asks.", localizedApprovalSummary(spanish, summary, line))
        // Without a line, or when the summary doesn't start with the line's English, it is shown as it came.
        assertEquals(summary, localizedApprovalSummary(spanish, summary, null))
        assertEquals("Run: ls", localizedApprovalSummary(spanish, "Run: ls", line))
    }

    @Test
    fun theCardWordsWhyItAsksWhereItHasTheWords() {
        val line = ApprovalLineText(ApprovalPhrase.RUN_COMMAND, "ls")
        val taint = ApprovalLineText(ApprovalPhrase.REASON_TAINT_OUTWARD, ApprovalLineText(ApprovalPhrase.REASON_SOURCES_MORE, "email_read, fetch_url, web_read", 2))
        // The English AgentLoop wrote before the reason became data, word for word.
        assertEquals(
            "This task has read outside content (from email_read, fetch_url, web_read and 2 more), which could be steering it. " +
                "This sends or changes something outside the phone.",
            taint.english,
        )
        val summary = "Run: ls\n${taint.english}\nA reason Locus has no words for."
        assertEquals(summary, localizedApprovalSummary(english, summary, line, listOf(taint)))
        val spanish = resources(Locale.forLanguageTag("es"))
        assertEquals(
            "Ejecutar: ls\nEsta tarea ha leído contenido externo (de email_read, fetch_url, web_read y 2 más), que podría estar " +
                "dirigiéndola. Esto envía o cambia algo fuera del teléfono.\nA reason Locus has no words for.",
            localizedApprovalSummary(spanish, summary, line, listOf(taint)),
        )
        // A reason the summary doesn't say (a rule held back replaced it) changes nothing but the line.
        assertEquals("Ejecutar: ls\nSomething else.", localizedApprovalSummary(spanish, "Run: ls\nSomething else.", line, listOf(taint)))
        // Without the line's data, its reasons are still worded.
        assertEquals("ls\nEsto crea un nuevo despliegue de Netlify.", localizedApprovalSummary(spanish, "ls\nThis creates a new Netlify deploy.", null, listOf(ApprovalLineText(ApprovalPhrase.REASON_NETLIFY_DRAFT))))
    }

    @Test
    fun aCalendarRowSaysItsLabelAndLocusWordsInTheLanguage() {
        val spanish = resources(Locale.forLanguageTag("es"))
        assertEquals("Applies to", ApprovalLineText(ApprovalPhrase.ROW_APPLIES_TO).asString(english))
        assertEquals("Se aplica a", ApprovalLineText(ApprovalPhrase.ROW_APPLIES_TO).asString(spanish))
        val value = ApprovalLineText(ApprovalPhrase.ROW_VALUE_EVENT, ApprovalLineText(ApprovalPhrase.ROW_VALUE_NO_TITLE), "Tue 10 Nov 2026, 09:00")
        assertEquals("(no title) · Tue 10 Nov 2026, 09:00", value.asString(english))
        assertEquals("(sin título) · Tue 10 Nov 2026, 09:00", value.asString(spanish))
    }

    @Test
    fun theActionAndEachReasonComeApart() {
        val line = ApprovalLineText(ApprovalPhrase.RUN_COMMAND, "echo a\necho b")
        val taint = ApprovalLineText(ApprovalPhrase.REASON_TAINT_OUTWARD, "web_read")
        val spanish = resources(Locale.forLanguageTag("es"))
        val why = taint.english + "\nAsk twice."
        val words = approvalWords(spanish, "${line.english}\n$why", line, listOf(taint), why)
        assertEquals("Ejecutar: echo a\necho b", words.action)
        assertEquals(listOf(taint.asString(spanish), "Ask twice."), words.reasons)
        // Without knowing where the reason starts, the tool's line says where it ends itself; without either, nothing passes for a reason.
        assertEquals(words, approvalWords(spanish, "${line.english}\n$why", line, listOf(taint)))
        assertEquals(ApprovalWords("a\nb", emptyList()), approvalWords(english, "a\nb", null))
    }
}
