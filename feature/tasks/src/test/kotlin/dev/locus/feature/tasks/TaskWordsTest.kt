package dev.locus.feature.tasks

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.tasks.triggers.TriggerMismatch
import dev.locus.core.data.tasks.triggers.TriggerRules
import dev.locus.core.model.QuietHours
import dev.locus.core.model.TaskConditions
import dev.locus.core.model.TaskTrigger
import dev.locus.core.model.TriggerDecision
import dev.locus.core.model.TriggerEventRecord
import dev.locus.core.model.TriggerSource
import dev.locus.core.model.TriggerTitle
import java.util.Locale
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * A task's conditions, its trigger's summary and rate limit, why a test didn't match and its history titles
 * read in English exactly as core writes them, and in the app's language otherwise (#577).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TaskWordsTest {

    private fun resources(locale: Locale): Resources {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
        return context.createConfigurationContext(config).resources
    }

    private val english = resources(Locale.US)
    private val spanish = resources(Locale.forLanguageTag("es"))
    private val chinese = resources(Locale.forLanguageTag("zh-Hans"))

    private val conditions = listOf(
        TaskConditions(), TaskConditions.LEGACY, TaskConditions(requiresCharging = true, unmeteredOnly = true),
        TaskConditions(unmeteredOnly = true), TaskConditions(unmeteredOnly = true, batteryNotLow = false),
    )

    private val triggers = listOf(
        TaskTrigger(TriggerSource.CALENDAR, minutesBefore = 0),
        TaskTrigger(TriggerSource.CALENDAR, minutesBefore = 1, contains = "standup", calendar = "Work"),
        TaskTrigger(TriggerSource.CALENDAR, minutesBefore = 30, calendar = "Work"),
        TaskTrigger(TriggerSource.NTFY),
        TaskTrigger(TriggerSource.NTFY, topicUrl = "https://ntfy.sh/alerts", contains = "failed"),
        TaskTrigger(TriggerSource.MAIL),
        TaskTrigger(TriggerSource.MAIL, from = "github", contains = "merged"),
        TaskTrigger(TriggerSource.APP),
        TaskTrigger(TriggerSource.APP, eventName = "left-home"),
    )

    private val mismatches = listOf(
        TriggerMismatch.MissingWord("foo"), TriggerMismatch.OtherCalendar, TriggerMismatch.LowPriority(2, 4),
        TriggerMismatch.OtherSender, TriggerMismatch.OtherEvent("arrived"), TriggerMismatch.AppNotAllowed,
    )

    private fun record(source: TriggerSource, title: String) =
        TriggerEventRecord("e", "t", source, 0, title, TriggerDecision.NO_MATCH, null, null, null)

    @Test
    fun `in English each says what core says`() {
        conditions.forEach { assertEquals(it.summary, conditionsText(english, it)) }
        triggers.forEach { assertEquals(it.summary, triggerSummaryText(english, it.summaryData)) }
        listOf(1, 5, 15, 60, 90, 120, 360, 1_440).forEach { assertEquals(TriggerRules.gapLabel(it), gapText(english, it)) }
        mismatches.forEach { assertEquals(it.english, it.uiText().asString(english)) }
    }

    @Test
    fun `history titles Locus wrote are worded with a plural, old ones too, and an event's own stays`() {
        assertEquals("3 calendar entries", historyTitle(english, record(TriggerSource.CALENDAR, "3 calendar entrys")))
        assertEquals("4 events from other apps", historyTitle(english, record(TriggerSource.APP, "4 event from another apps")))
        assertEquals("2 emails", historyTitle(english, record(TriggerSource.MAIL, "2 mails")))
        TriggerSource.entries.forEach { s ->
            val stored = TriggerTitle.Grouped(s, 7).english
            assertEquals(stored, historyTitle(english, record(s, stored)))
        }
        assertEquals("Backup failed (+2 more)", historyTitle(english, record(TriggerSource.NTFY, "Backup failed (+2 more)")))
        assertEquals("Backup failed", historyTitle(english, record(TriggerSource.NTFY, "Backup failed")))
        assertEquals("3 entradas del calendario", historyTitle(spanish, record(TriggerSource.CALENDAR, "3 calendar entrys")))
        assertEquals("1 entrada del calendario", historyTitle(spanish, record(TriggerSource.CALENDAR, "1 calendar entry")))
        assertEquals("Copia fallida (y 2 más)", historyTitle(spanish, record(TriggerSource.NTFY, "Copia fallida (+2 more)")))
    }

    @Test
    fun `in Spanish the opened task reads Spanish`() {
        assertEquals("Solo al cargar, con Wi-Fi", conditionsText(spanish, TaskConditions(requiresCharging = true, unmeteredOnly = true)))
        assertEquals("En cualquier momento", conditionsText(spanish, TaskConditions.LEGACY))
        assertEquals("Cuando llega un mensaje de ntfy en ntfy.sh/alerts con “failed”", triggerSummaryText(spanish, triggers[4].summaryData))
        assertEquals("15 minutos", gapText(spanish, 15))
        assertEquals("hora", gapText(spanish, 60))
        assertEquals("6 horas", gapText(spanish, 360))
        assertEquals("no menciona “foo”", TriggerMismatch.MissingWord("foo").uiText().asString(spanish))
        val test = testSentMessage(TaskEvent.TestSent("X", null, "it doesn't mention “foo”", TriggerMismatch.MissingWord("foo"))).first
        assertEquals("La prueba no coincidió con “X”: no menciona “foo”.", test.asString(spanish))
    }

    @Test
    fun `nothing is left in English in Spanish or Chinese`() {
        listOf(spanish, chinese).forEach { res ->
            triggers.forEach { assertFalse(triggerSummaryText(res, it.summaryData).startsWith("When"), triggerSummaryText(res, it.summaryData)) }
            conditions.forEach { assertFalse(conditionsText(res, it) == it.summary, conditionsText(res, it)) }
            mismatches.forEach { assertFalse(it.uiText().asString(res) == it.english, it.english) }
            listOf(15, 60, 360).forEach { assertFalse(gapText(res, it) == TriggerRules.gapLabel(it), "$it") }
        }
    }

    @Test
    fun `the opened row's details word the summary and the gap`() {
        val t = TaskTrigger(TriggerSource.NTFY, topicUrl = "https://ntfy.sh/alerts", minGapMinutes = 15, quietHours = QuietHours())
        assertEquals(
            spanish.getString(R.string.tasks_trigger_details_quiet, triggerSummaryText(spanish, t.summaryData), "15 minutos", t.quietHours!!.label),
            spanish.getString(R.string.tasks_trigger_details_quiet, "Cuando llega un mensaje de ntfy en ntfy.sh/alerts", "15 minutos", "22:00–07:00"),
        )
    }
}
