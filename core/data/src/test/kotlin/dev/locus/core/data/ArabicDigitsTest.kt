package dev.locus.core.data

import dev.locus.core.data.backup.autoBackupName
import dev.locus.core.data.ssh.SftpLimits
import dev.locus.core.data.tasks.RunTitles
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What leaves the screen keeps 0-9 while the app is in Arabic: file names and what the model is told. */
class ArabicDigitsTest {
    private val before = Locale.getDefault()
    private val arabic = Locale.forLanguageTag("ar-EG")

    @Before fun arabic() = Locale.setDefault(arabic)

    @After fun restore() = Locale.setDefault(before)

    @Test fun `a backup's file name and a copied file's size`() {
        assertEquals("٥", "%d".format(5), "this Java writes Arabic digits, or the test proves nothing")
        assertEquals("locus-auto-20260101-000000.locusbackup", autoBackupName(1_767_225_600_000))
        assertEquals("1.5 MB", SftpLimits.size(1_572_864))
        assertEquals("2.0 KB", SftpLimits.size(2_048))
    }

    /** A run's chat title has the date as the app's language writes it, and is still known as the run's own. */
    @Test fun `a run's Arabic title is read back`() {
        val titles = RunTitles(arabic)
        for (hour in 0 until 24) {
            val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(1_767_225_600_000 + hour * 3_600_000L))
            assertTrue(!titles.changed("Scheduled: صباح الخير · $date", "صباح الخير"), date)
            assertTrue(titles.changed("Scheduled: صباح الخير · $date مهم", "صباح الخير"), date)
        }
    }
}
