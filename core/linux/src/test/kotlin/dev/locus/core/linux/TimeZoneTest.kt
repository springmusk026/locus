package dev.locus.core.linux

import org.junit.After
import org.junit.Test
import java.util.Locale
import kotlin.test.assertEquals

/** The `TZ` commands get: 0-9 in every language, or they would run in UTC. */
class TimeZoneTest {
    private val before = Locale.getDefault()

    @After fun restore() = Locale.setDefault(before)

    @Test fun `the offset is written in 0-9 while the app is in Arabic`() {
        Locale.setDefault(Locale.forLanguageTag("ar-EG"))
        assertEquals("<+0545>-05:45", posixTimeZone(345))
        assertEquals("<-0330>+03:30", posixTimeZone(-210))
        assertEquals("<+0000>-00:00", posixTimeZone(0))
    }
}
