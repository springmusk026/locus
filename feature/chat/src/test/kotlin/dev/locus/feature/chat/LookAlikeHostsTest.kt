package dev.locus.feature.chat

import dev.locus.core.agent.LinkGuard
import dev.locus.core.designsystem.UiText
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A host that could pass for another, in the link sheet and the Sources row: shown in its xn-- form. */
class LookAlikeHostsTest {
    private val lookAlike = UiText.Res(R.string.chat_link_why_look_alike)

    @Test
    fun `the link sheet says why when the host could pass for another`() {
        val confirm = LinkGuard.check("https://\u0430pple.com/account", outsideContent = true, namedHosts = emptySet())!!
        // It matters most, so it comes first, before the outside-content line; the closing line still ends it.
        assertEquals(lookAlike, linkWhy(confirm).first(), "${linkWhy(confirm)}")
        assertEquals(UiText.Res(R.string.chat_link_why_check), linkWhy(confirm).last())
        // The real host is still what the guard decides on.
        assertEquals("\u0430pple.com", confirm.host)
    }

    @Test
    fun `an ordinary host, ASCII or not, gets no look-alike line`() {
        for (url in listOf("https://apple.com/account", "https://b\u00FCcher.de/x", "https://\u044F\u043D\u0434\u0435\u043A\u0441.\u0440\u0444/")) {
            val confirm = LinkGuard.check(url, outsideContent = true, namedHosts = emptySet())!!
            assertFalse(lookAlike in linkWhy(confirm), url)
        }
    }

    @Test
    fun `an untitled source's label uses the host as the row shows it`() {
        assertEquals("xn--pple-43d.com/login", shortAddress("https://www.\u0430pple.com/login/?next=1", "xn--pple-43d.com"))
        assertEquals("example.com:8443/docs", shortAddress("https://example.com:8443/docs#intro", "example.com"))
        // An IPv6 host keeps its brackets and port; user info is left out.
        assertEquals("[2001:db8::1]/x", shortAddress("https://[2001:db8::1]/x", "2001:db8::1"))
        assertEquals("[2001:db8::1]:8080/x", shortAddress("https://[2001:db8::1]:8080/x?q=1", "2001:db8::1"))
        assertEquals("host.example/x", shortAddress("https://me:pw@host.example/x", "host.example"))
        assertEquals("host.example:8443/x", shortAddress("https://me:pw@host.example:8443/x", "host.example"))
    }
}
