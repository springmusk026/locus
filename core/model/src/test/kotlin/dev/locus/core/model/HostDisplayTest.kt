package dev.locus.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Hosts as they are shown, after Chromium's IDN display policy ([HostDisplay]). */
class HostDisplayTest {
    @Test
    fun `a Cyrillic letter in a Latin-looking name is shown in its xn-- form`() {
        val shown = HostDisplay.of("\u0430pple.com")
        assertEquals("xn--pple-43d.com", shown.text)
        assertTrue(shown.lookAlike)
    }

    @Test
    fun `a label mixing Latin and Cyrillic is shown in its xn-- form, the rest as written`() {
        val shown = HostDisplay.of("login.p\u0430ypal.example")
        assertTrue(shown.text.startsWith("login.xn--"), shown.text)
        assertTrue(shown.text.endsWith(".example"), shown.text)
        assertTrue(shown.lookAlike)
        // Latin with Greek, and Cyrillic with Greek, don't mix either.
        assertTrue(HostDisplay.of("g\u03BFogle.com").lookAlike)
        assertTrue(HostDisplay.of("\u0430\u03B2.\u0440\u0444").lookAlike)
    }

    @Test
    fun `an all-Cyrillic or all-Greek name under a Latin top-level domain is shown in its xn-- form`() {
        assertTrue(HostDisplay.of("\u0430\u0440\u0440\u04CF\u0435.com").text.startsWith("xn--"))
        assertTrue(HostDisplay.of("\u0430\u0440\u0440\u04CF\u0435.com").lookAlike)
        assertTrue(HostDisplay.of("\u03BF\u03BF.com").lookAlike)
    }

    @Test
    fun `hidden characters, a leading combining mark and mixed digits are shown in the xn-- form`() {
        assertTrue(HostDisplay.of("b\u00FCcher\u3164.de").lookAlike)
        assertTrue(HostDisplay.of("b\u00FCcher\u200D.de").lookAlike)
        assertTrue(HostDisplay.of("b\u00FC\u00ADcher.de").lookAlike)
        assertTrue(HostDisplay.of("\u0301b\u00FCcher.de").lookAlike)
        assertTrue(HostDisplay.of("\u0661\u06F2.com").lookAlike)
        assertFalse(HostDisplay.of("\u0628\u0661\u0662\u0628.com").lookAlike, "one number system")
    }

    @Test
    fun `names in one script, or the allowed CJK mixes, are shown in Unicode`() {
        for (host in listOf("b\u00FCcher.de", "\u4F8B\u3048.jp", "\u044F\u043D\u0434\u0435\u043A\u0441.\u0440\u0444", "\u4F8B\u5B50.\u4E2D\u56FD", "\u30C7\u30FC\u30BFabc.com", "\uD55C\uAD6D\u4E2D.kr")) {
            assertEquals(DisplayHost(host, lookAlike = false), HostDisplay.of(host), host)
        }
        // A Cyrillic top-level domain written in its ASCII form still counts as Cyrillic.
        assertEquals(DisplayHost("\u044F\u043D\u0434\u0435\u043A\u0441.xn--p1ai", lookAlike = false), HostDisplay.of("\u044F\u043D\u0434\u0435\u043A\u0441.xn--p1ai"))
    }

    @Test
    fun `ASCII hosts are shown as written`() {
        for (host in listOf("apple.com", "xn--pple-43d.com", "192.168.1.5", "::1", "a-b.example")) {
            assertEquals(DisplayHost(host, lookAlike = false), HostDisplay.of(host), host)
        }
    }

    @Test
    fun `letters IDNA2003 would change are shown as the real name`() {
        // java.net.IDN alone gives "fass.de", another site.
        assertEquals(DisplayHost("fa\u00DF.de", lookAlike = false), HostDisplay.of("fa\u00DF.de"))
        assertEquals(DisplayHost("\u03C4\u03B5\u03C3\u03C4\u03BF\u03C2.\u03B5\u03BB", lookAlike = false), HostDisplay.of("\u03C4\u03B5\u03C3\u03C4\u03BF\u03C2.\u03B5\u03BB"))
        // One that could mislead is in an xn-- form of the label as written, not of a changed one.
        val joined = HostDisplay.of("fa\u00DF\u200D.de")
        assertTrue(joined.lookAlike)
        assertEquals("xn--" + Punycode.encode("fa\u00DF\u200D") + ".de", joined.text)
        val greek = HostDisplay.of("\u03BF\u03C2.com")
        assertTrue(greek.lookAlike)
        assertEquals("xn--" + Punycode.encode("\u03BF\u03C2") + ".com", greek.text)
        assertFalse(greek.text.startsWith("xn--" + Punycode.encode("\u03BF\u03C3")), greek.text)
    }

    @Test
    fun `Punycode follows RFC 3492`() {
        assertEquals("fa-hia", Punycode.encode("fa\u00DF"))
        assertEquals("bcher-kva", Punycode.encode("b\u00FCcher"))
        assertEquals("mnchen-3ya", Punycode.encode("m\u00FCnchen"))
        assertEquals("fiqs8s", Punycode.encode("\u4E2D\u56FD"))
        assertEquals("pple-43d", Punycode.encode("\u0430pple"))
    }
}
