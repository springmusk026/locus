package dev.locus.core.backup

import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.Locale
import kotlin.test.assertEquals

/** An automatic backup's file name keeps 0-9 while the app is in Arabic: retention finds its own files by it. */
class ArabicFileNameTest {
    private val before = Locale.getDefault()

    @Before fun arabic() = Locale.setDefault(Locale.forLanguageTag("ar-EG"))

    @After fun restore() = Locale.setDefault(before)

    @Test fun `a backup's file name`() {
        assertEquals("٥", "%d".format(5), "this Java writes Arabic digits, or the test proves nothing")
        assertEquals("locus-auto-20260101-000000.locusbackup", autoBackupName(1_767_225_600_000))
    }
}
