package dev.locus.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalNetworkTest {
    private fun local(vararg targets: String) = targets.forEach { assertTrue(LocalNetwork.isLocalTarget(it), it) }
    private fun notLocal(vararg targets: String) = targets.forEach { assertFalse(LocalNetwork.isLocalTarget(it), it) }

    @Test
    fun `rfc1918 ranges are local`() {
        local("10.0.0.1", "10.255.255.255", "172.16.0.1", "172.31.255.254", "192.168.0.1", "192.168.1.20")
        notLocal("172.15.0.1", "172.32.0.1", "192.169.0.1", "11.0.0.1")
    }

    @Test
    fun `link-local, CGNAT, multicast and broadcast are local`() {
        local("169.254.10.10", "100.64.0.1", "100.127.255.254", "224.0.0.251", "239.255.255.250", "255.255.255.255")
        notLocal("100.63.255.255", "100.128.0.1", "169.255.0.1")
    }

    @Test
    fun `loopback and unspecified addresses are not`() {
        notLocal("127.0.0.1", "127.1.2.3", "localhost", "LOCALHOST", "app.localhost", "::1", "[::1]", "0.0.0.0", "::")
        notLocal("http://localhost:8080/callback", "http://127.0.0.1:1455/auth/callback", "http://[::1]:3000")
    }

    @Test
    fun `public addresses and names are not`() {
        notLocal("8.8.8.8", "api.anthropic.com", "https://api.openai.com/v1", "2001:4860:4860::8888", "https://[2606:4700::1111]/")
    }

    @Test
    fun `ipv6 link-local, unique-local and multicast are local`() {
        local("fe80::1", "fe80::1%wlan0", "FEBF::1", "fc00::1", "fd12:3456:789a::1", "ff02::fb")
        local("http://[fe80::1%25wlan0]:11434/v1", "[fd00::5]:22")
        notLocal("fec0::1", "fbff::1", "2001:db8::1")
    }

    @Test
    fun `ipv4-mapped ipv6 follows the ipv4 address`() {
        local("::ffff:192.168.1.5", "http://[::ffff:10.0.0.2]:8000")
        notLocal("::ffff:8.8.8.8", "::ffff:127.0.0.1")
    }

    @Test
    fun `local names are local`() {
        local("nas.local", "MacBook.local.", "http://studio.local:1234/v1", "router.home.arpa", "pc.lan", "nas", "http://ollama:11434")
        notLocal("example.com", "local.example.com", "my.localdomain.io")
    }

    @Test
    fun `urls, ports and user info are stripped`() {
        assertEquals("192.168.1.5", LocalNetwork.hostOf("http://192.168.1.5:11434/v1/models?x=1"))
        assertEquals("nas.local", LocalNetwork.hostOf("ssh://me@nas.local:22"))
        assertEquals("fe80::1", LocalNetwork.hostOf("http://[fe80::1%25wlan0]:8080/"))
        assertEquals("10.0.0.2", LocalNetwork.hostOf("10.0.0.2:8000"))
        assertEquals(null, LocalNetwork.hostOf("  "))
        notLocal("", "http://", "not a url at all")
    }

    @Test
    fun `plain http is flagged only for public hosts`() {
        listOf("http://api.example.com/v1", "http://8.8.8.8:8080/mcp", "HTTP://models.example.org", "http:api.example.com/v1", "http:/api.example.com").forEach {
            assertTrue(LocalNetwork.cleartextWarning(it) != null, it)
        }
        listOf(
            "https://api.example.com/v1", "http://localhost:11434", "http://127.0.0.1:8080", "http://[::1]:3000",
            "http://192.168.1.5:11434/v1", "http://10.0.0.2", "http://nas.local:8080", "http://mypc:1234", "not a url", "", "http:", "http://", "http:localhost:11434",
        ).forEach { assertEquals(null, LocalNetwork.cleartextWarning(it), it) }
    }

    // Issue #377: the host must be the one browsers and OkHttp connect to (WHATWG URL parsing).
    @Test
    fun `the host is the one a browser or OkHttp would connect to`() {
        mapOf(
            "https://evil.com\\@github.com/?d=secret" to "evil.com",
            "https://evil.com\\\\@github.com/x" to "evil.com",
            "https://github.com\\@evil.com/x" to "github.com",
            "https:/\\evil.com/x" to "evil.com",
            "https:evil.com/x" to "evil.com",
            "https:///evil.com/x" to "evil.com",
            "https://ev\til.com/x" to "evil.com",
            "https://[::ffff:7f00:1]/x" to "127.0.0.1",
            "https://[::ffff:192.168.1.5]:8080/" to "192.168.1.5",
            "http://[0:0:0:0:0:0:0:1]:3000/" to "::1",
            "http://[FE80:0:0:0:0:0:0:1]/" to "fe80::1",
            "https://user:pw@github.com:443/x" to "github.com",
            "HTTPS://GitHub.com./x" to "github.com",
        ).forEach { (url, host) -> assertEquals(host, LocalNetwork.hostOf(url), url) }
    }

    @Test
    fun `addresses that could mislead have no plain host`() {
        listOf(
            "https://evil.com\\@github.com/?d=secret", "https://github.com\\@evil.com/x", "https:/\\evil.com/x", "https:evil.com/x",
            "https:///evil.com/x", "https://github.com@evil.com/", "https://user:pw@github.com/", "https://git%68ub.com/",
            "https://github.com\n.evil.com/", "https://evil.com\t@github.com/",
        ).forEach { assertEquals(null, LocalNetwork.plainHostOf(it), it) }
        assertEquals("github.com", LocalNetwork.plainHostOf("https://github.com/x?y=1#z"))
        assertEquals("127.0.0.1", LocalNetwork.plainHostOf("https://[::ffff:7f00:1]/x"))
        assertEquals("192.168.1.5", LocalNetwork.plainHostOf("http://192.168.1.5:11434/v1"))
        assertEquals("github.com", LocalNetwork.plainHostOf("github.com/x"))
    }

    @Test
    fun `an address with a malformed port has no host`() {
        listOf(
            "http://localhost:evil.com/", "http://localhost:evil.com/c?d=X", "http://127.0.0.1:evil.com/c", "http://[::1]evil.com/c?d=X",
            "https://named.example:evil.com/c", "https://a.example:80:90/", "https://a.example:123456/", "http://[::1]:x/", "http://[::1/",
            "http://a.example:/x", "http://fe80::1/",
        ).forEach { url ->
            assertEquals(null, LocalNetwork.plainHostOf(url), url)
            assertEquals(null, LocalNetwork.hostOf(url), url)
        }
        // Real ports, and bare addresses that aren't URLs, still have one.
        assertEquals("localhost", LocalNetwork.plainHostOf("http://localhost:8080/x"))
        assertEquals("::1", LocalNetwork.plainHostOf("http://[::1]:8080/"))
        assertEquals("::1", LocalNetwork.plainHostOf("http://[::1]/x"))
        assertEquals("a.example", LocalNetwork.plainHostOf("https://a.example:65535?x#y"))
        assertEquals("fe80::1", LocalNetwork.hostOf("fe80::1"))
        assertEquals("localhost", LocalNetwork.hostOf("localhost:8080"))
        // Sentence punctuation after a port ends the address, as in "HA is at http://192.168.1.20:8123."
        assertEquals("192.168.1.20", LocalNetwork.plainHostOf("http://192.168.1.20:8123."))
        assertEquals("localhost", LocalNetwork.plainHostOf("http://localhost:8080,"))
        assertEquals("::1", LocalNetwork.plainHostOf("http://[::1]:8080."))
        assertEquals(null, LocalNetwork.plainHostOf("http://localhost:8080.evil.com/"))
        assertEquals(null, LocalNetwork.plainHostOf("http://[::1].evil.com/"))
    }
}
