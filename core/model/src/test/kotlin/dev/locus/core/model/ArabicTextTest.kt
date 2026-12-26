package dev.locus.core.model

import org.junit.After
import org.junit.Test
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Digits and direction for right-to-left languages (docs/design/localization.md, "Right to left and digits"). */
class ArabicTextTest {
    private val before = Locale.getDefault()

    @After fun restore() = Locale.setDefault(before)

    @Test fun `typed digits of any script become 0-9`() {
        assertEquals("8080", "٨٠٨٠".withAsciiDigits())
        assertEquals("8080", "۸۰۸۰".withAsciiDigits())
        assertEquals("v2 منفذ 22", "v2 منفذ ٢٢".withAsciiDigits())
        assertEquals("22", " ٢a٢ ".asciiDigits())
        assertEquals("123", "١٢٣٤".asciiDigits(max = 3))
    }

    @Test fun `an Arabic decimal and thousands mark read as a number`() {
        assertEquals(1234.5, "١٬٢٣٤٫٥".withAsciiNumber().toDouble())
        assertEquals("0,7", "0,7".withAsciiNumber())
    }

    @Test fun `a time is stored in 0-9 and read in either`() {
        Locale.setDefault(Locale.forLanguageTag("ar-EG"))
        assertEquals("٠٧", "%02d".format(7), "this Java writes Arabic digits, or the test proves nothing")
        assertEquals("07:30", QuietHours.clock(450))
        assertEquals(450, QuietHours.parse("٧:٣٠"))
        assertEquals(450, QuietHours.parse("07:30"))
    }

    @Test fun `the first letter decides the direction, past digits and marks`() {
        assertEquals(true, "2. مرحبا Locus".startsRightToLeft())
        assertEquals(false, "Locus يعمل".startsRightToLeft())
        assertEquals(null, "12:30 (3)".startsRightToLeft())
        assertTrue("Locus يعمل".hasRightToLeft())
        assertTrue("שלום".hasRightToLeft())
        assertFalse("Café 日本 😀 ٣".hasRightToLeft())
    }
}
