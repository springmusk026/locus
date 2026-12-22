package dev.locus.core.browser

import org.junit.Test
import kotlin.test.assertEquals

/** A saved login's password split on the page by an invisible character is still hidden (#836). Fake values. */
class LoginScrubberSplitTest {
    @Test
    fun `a password split by an invisible character is hidden`() {
        val s = LoginScrubber(listOf("fake-pass-2468"))
        for (by in listOf("\u200B", "\u200D", "\u2060", "\u00AD", String(Character.toChars(0xE0041)), "\uFE0F")) {
            assertEquals("pw: ${LoginScrubber.HIDDEN} ok", s.scrub("pw: fake-pa${by}ss-2468 ok"))
        }
        assertEquals("می\u200Cخواهم ${LoginScrubber.HIDDEN}", s.scrub("می\u200Cخواهم fake\u200B-pass-2468"))
    }
}
