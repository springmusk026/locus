package dev.locus.core.data.tasks

import dev.locus.core.model.TaskNotify
import dev.locus.core.model.TaskRunOutcome
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The quiet-runs decision: which answers say "no news" ([NoNews]) and which runs notify ([shouldNotify]). */
class QuietRunsTest {
    private fun noNews(answer: String, text: String) = assertEquals(NoNews.Reply(true, text), NoNews.parse(answer), answer)

    private fun news(answer: String) = assertEquals(NoNews.Reply(false, answer), NoNews.parse(answer), answer)

    @Test
    fun `the marker on the last line is no news and is taken out of the text`() {
        noNews("Checked the feed, nothing new.\nNO_NEWS", "Checked the feed, nothing new.")
        noNews("Checked the feed.\n\nNO_NEWS\n\n  \n", "Checked the feed.")
    }

    @Test
    fun `Markdown emphasis, code, a final period and any case around the marker still count`() {
        noNews("Nothing changed.\n**NO_NEWS**", "Nothing changed.")
        noNews("Nothing changed.\n`no_news`", "Nothing changed.")
        noNews("Nothing changed.\nNO_NEWS.", "Nothing changed.")
        noNews("Nothing changed.\n  _No_News_  ", "Nothing changed.")
        noNews("Nothing changed.\n**NO_NEWS.**", "Nothing changed.")
    }

    @Test
    fun `the marker alone leaves a short note`() {
        noNews("NO_NEWS", "No news.")
        noNews("\n**NO_NEWS**\n", "No news.")
    }

    @Test
    fun `a marker anywhere but the last line, or with other words, is news`() {
        news("NO_NEWS\nBut the build failed.")
        news("Nothing new, NO_NEWS")
        news("It said NO_NEWS in the page title.")
        news("NO_NEWS_YET")
        news("NO NEWS")
    }

    @Test
    fun `a missing marker or a blank answer is news`() {
        news("Two new mails from Ana.")
        news("")
        news("  \n \n")
    }

    @Test
    fun `a run that didn't finish always notifies, whatever the mode`() {
        for (mode in TaskNotify.entries) {
            for (outcome in listOf(TaskRunOutcome.FAILED, TaskRunOutcome.STOPPED)) {
                assertTrue(shouldNotify(mode, outcome, noNews = true, proposed = false), "$mode $outcome")
            }
        }
    }

    @Test
    fun `a run that proposed something always notifies`() {
        for (mode in TaskNotify.entries) {
            assertTrue(shouldNotify(mode, TaskRunOutcome.DONE, noNews = true, proposed = true), mode.name)
        }
    }

    @Test
    fun `a finished run follows the mode`() {
        assertTrue(shouldNotify(TaskNotify.ALWAYS, TaskRunOutcome.DONE, noNews = false, proposed = false))
        assertTrue(shouldNotify(TaskNotify.ALWAYS, TaskRunOutcome.DONE, noNews = true, proposed = false))
        assertTrue(shouldNotify(TaskNotify.NEWS, TaskRunOutcome.DONE, noNews = false, proposed = false))
        assertFalse(shouldNotify(TaskNotify.NEWS, TaskRunOutcome.DONE, noNews = true, proposed = false))
        assertFalse(shouldNotify(TaskNotify.PROBLEMS, TaskRunOutcome.DONE, noNews = false, proposed = false))
        assertFalse(shouldNotify(TaskNotify.PROBLEMS, TaskRunOutcome.DONE, noNews = true, proposed = false))
    }

    @Test
    fun `an unknown stored mode notifies`() {
        assertEquals(TaskNotify.ALWAYS, TaskNotify.parse(null))
        assertEquals(TaskNotify.ALWAYS, TaskNotify.parse("WEEKLY"))
        assertEquals(TaskNotify.PROBLEMS, TaskNotify.parse("PROBLEMS"))
    }
}
