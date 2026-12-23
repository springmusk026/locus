package dev.locus.core.data.tasks

import org.junit.Test
import kotlin.test.assertEquals

/** [runChatsToDelete]: which of a task's run chats (newest first) its retention deletes. */
class RunRetentionRuleTest {
    private fun run(id: String) = RunChat(id, touched = false, inFlight = false)
    private fun touched(id: String) = RunChat(id, touched = true, inFlight = false)
    private fun inFlight(id: String) = RunChat(id, touched = false, inFlight = true)

    @Test
    fun `keeps the newest untouched chats and deletes the rest`() {
        val chats = (1..6).map { run("r$it") }
        assertEquals(listOf("r4", "r5", "r6"), runChatsToDelete(chats, keep = 3))
        assertEquals(listOf("r2", "r3", "r4", "r5", "r6"), runChatsToDelete(chats, keep = 1))
    }

    @Test
    fun `touched chats are never deleted and don't count toward the number kept`() {
        val chats = listOf(touched("t1"), run("r1"), touched("t2"), run("r2"), run("r3"), touched("t3"), run("r4"))
        assertEquals(listOf("r3", "r4"), runChatsToDelete(chats, keep = 2))
        // Every chat touched: nothing goes.
        assertEquals(emptyList(), runChatsToDelete(listOf(touched("a"), touched("b"), touched("c")), keep = 1))
    }

    @Test
    fun `a chat a run writes to now is never deleted`() {
        // The run going now is the newest, and counts as one of those kept.
        assertEquals(listOf("r3"), runChatsToDelete(listOf(inFlight("now"), run("r2"), run("r3")), keep = 2))
        // One past the number kept (a run that never closed its chat) stays too.
        assertEquals(listOf("r2"), runChatsToDelete(listOf(run("r1"), run("r2"), inFlight("stuck")), keep = 1))
    }

    @Test
    fun `All keeps everything`() {
        val chats = (1..300).map { run("r$it") }
        assertEquals(emptyList(), runChatsToDelete(chats, keep = KeepRuns.ALL))
        assertEquals(emptyList(), runChatsToDelete(chats, keep = -1))
    }

    @Test
    fun `fewer chats than the number kept deletes nothing`() {
        assertEquals(emptyList(), runChatsToDelete(listOf(run("r1"), run("r2")), keep = 10))
        assertEquals(emptyList(), runChatsToDelete(listOf(run("r1"), run("r2")), keep = 2))
        assertEquals(emptyList(), runChatsToDelete(emptyList(), keep = 10))
    }

    @Test
    fun `the sheet offers the last 10, 50 and 200, and all, with 50 for a new task`() {
        assertEquals(listOf(10, 50, 200, 0), KeepRuns.CHOICES)
        // A value the sheet doesn't offer shows as the default.
        assertEquals(listOf(10, 50, 200, 0, 50, 50), listOf(10, 50, 200, 0, 30, -5).map(KeepRuns::offered))
        assertEquals(50, dev.locus.core.model.ScheduledTask("t", "T", "p", 60, true, null, null).keepRuns)
        assertEquals(50, dev.locus.core.database.ScheduledTaskEntity("t", "T", "p", 60, true, 0, null, null, null).keepRuns)
    }

    @Test
    fun `a run's date is known in every locale`() {
        val times = listOf(java.util.Date(1_767_225_600_000), java.util.Date(1_795_999_140_000))
        val missed = java.text.DateFormat.getAvailableLocales().flatMap { locale ->
            times.map { "Scheduled: Inbox · " + java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT, locale).format(it) }
                .filterNot { hasRunDate(it, locale) }
        }
        assertEquals(emptyList(), missed.distinct())
    }

    /** #867: a phone set to the other clock than when the run was made. */
    @Test
    fun `a run's date is known after a switch between a 12-hour and a 24-hour clock`() {
        val runs = listOf(
            java.util.Locale.US to "1/5/26, 09:00", java.util.Locale.US to "1/5/26, 21:30",
            java.util.Locale.UK to "05/01/2026, 9:00 am", java.util.Locale.GERMANY to "05.01.26, 9:00 PM",
            java.util.Locale.KOREA to "26. 1. 5. 21:00", java.util.Locale.forLanguageTag("hi-IN") to "5/1/26, 21:00",
            java.util.Locale.FRANCE to "05/01/2026 9:00 AM",
        )
        assertEquals(emptyList(), runs.filterNot { (locale, date) -> hasRunDate("Scheduled: Inbox · $date", locale) })
        listOf("1/5/26", "09:00", "1/5/26, 09:00 (2)", "1/5/26, 09:00 done", "at 09:00").forEach {
            assertEquals(false, hasRunDate("Scheduled: Inbox · $it", java.util.Locale.US), it)
        }
    }

    @Test
    fun `a chat the user gave another ending isn't a run's any more`() {
        listOf(
            "Scheduled: Inbox · Notes to keep", "Scheduled: Inbox · keep", "Scheduled: Inbox", "Weekly notes", "Event: Inbox · ",
            "Scheduled: Inbox · 12/1/26, 9:00 AM, important", "Scheduled: Inbox · plan for 2027", "Scheduled: Inbox · 12/1/26, 9:00 AM (fork)",
            "Scheduled: Inbox · 12/1/26, 9:00 AM ⭐", "Scheduled: Inbox · 12/1/26, 9:00 AM!!", "Scheduled: Inbox · 12/1/26, 9:00 AM (2)", "Scheduled: Inbox · 12/1/26, 9:00 AM 2",
        ).filter { hasRunDate(it, java.util.Locale.US) }.let { assertEquals(listOf(), it) }
        assertEquals(true, hasRunDate("Scheduled: Inbox · Work · 12/1/26, 9:00 AM", java.util.Locale.US))
        // The narrow space newer Android versions write.
        assertEquals(true, hasRunDate("Scheduled: Inbox · 12/1/26, 9:00\u202FAM", java.util.Locale.US))
        // Made in English before the phone's language changed.
        assertEquals(true, hasRunDate("Scheduled: Inbox · 12/1/26, 9:00 AM", java.util.Locale.GERMANY))
    }

    /** #856: each of Locus's languages, with a 24-hour and a 12-hour clock. */
    private val written = listOf(
        "en-US" to "1/5/26, 9:00 AM", "en-US" to "1/5/26, 21:00", "es-ES" to "5/1/26, 9:00", "es-ES" to "5/1/26, 9:00 a.\u00A0m.",
        "pt-BR" to "05/01/2026, 09:00", "pt-BR" to "05/01/2026, 9:00 PM", "zh-CN" to "2026/1/5 09:00", "zh-CN" to "2026/1/5 上午9:00",
        // Other phone languages.
        "de-DE" to "05.01.26, 09:00", "fr-FR" to "05/01/2026 09:00", "ja-JP" to "2026/01/05 9:00", "ko-KR" to "26. 1. 5. 오전 9:00",
    )

    private fun changed(title: String, language: String, task: String? = "Inbox") = RunTitles(java.util.Locale.forLanguageTag(language)).changed(title, task)

    @Test
    fun `a run's own title isn't changed, in every language and with both clocks`() {
        assertEquals(emptyList(), written.filter { (language, date) -> changed("Scheduled: Inbox · $date", language) || changed("Event: Inbox · $date", language) })
    }

    @Test
    fun `a title changed in any place after the task's name is the user's, in every language`() {
        val edits = listOf<(String) -> String>(
            { "notes to keep" }, { "" }, { "$it!" }, { "$it (2)" }, { "$it (fork)" }, { "$it 2" }, { "$it · keep" }, { "notes · $it" }, { "keep $it" }, { "$it " },
        )
        val missed = written.flatMap { (language, date) -> edits.map { language to "Scheduled: Inbox · ${it(date)}" } }.filterNot { (language, title) -> changed(title, language) }
        assertEquals(emptyList(), missed)
        // The space after the task's name, or the date's own separator, gone.
        listOf("Scheduled: Inbox", "Scheduled: Inbox 1/5/26, 9:00 AM", "Event: Inbox- 1/5/26, 9:00 AM").forEach { assertEquals(true, changed(it, "en-US"), it) }
    }

    @Test
    fun `when unsure whose title it is, it counts as changed`() {
        // The task was renamed since, or is gone.
        assertEquals(true, changed("Scheduled: Inbox · 1/5/26, 9:00 AM", "en-US", task = "Mail"))
        assertEquals(true, changed("Scheduled: Inbox · 1/5/26, 9:00 AM", "en-US", task = null))
        // Written in a language the phone no longer uses.
        assertEquals(true, changed("Scheduled: Inbox · 2026/1/5 上午9:00", "pt-BR"))
        // A task whose own name holds the separator.
        assertEquals(false, changed("Scheduled: Inbox · Work · 1/5/26, 9:00 AM", "en-US", task = "Inbox · Work"))
        assertEquals(true, changed("Scheduled: Inbox · Work · 1/5/26, 9:00 AM", "en-US", task = "Inbox"))
        // Not a run's name at all: an automatic title, never linked by the upgrade.
        assertEquals(false, changed("Rain today", "en-US"))
    }
}
