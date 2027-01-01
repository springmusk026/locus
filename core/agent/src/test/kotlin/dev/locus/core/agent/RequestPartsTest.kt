package dev.locus.core.agent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.measureTime

/** What counts as data in a host name, and which hosts are one site, also when the public suffix list can't be read. */
class RequestPartsTest {
    private val unreadable = SuffixList { null }
    private val failing = SuffixList { error("no such file") }
    private val empty = SuffixList { "// only a comment" }

    private val carrying = listOf(
        "4821.collect.example", "4821.garden-shop.co.uk", "4821.garden-shop.netlify.app", "www.collect.example", "en.4821.collect.example",
        "4821.docs.collect.example", "2001:db8::4821", "4821\u3002collect.example", "4821.docs.example.com", "3405803783", "0xcb007107", "203.0.113.0x7", "010.0.0.1", "127.1",
    )
    private val ordinary = listOf(
        "collect.example", "docs.collect.example", "de.news-daily.example", "garden-shop.netlify.app", "garden-shop.co.uk", "docs.garden-shop.co.uk",
        "d3k9x1f2ab7cqz.cloudfront.net", "e6858.dsce9.akamaiedge.net", "www.garden-shop.example.edgekey.net", "co.uk", "github.io", "203.0.113.7",
        "192.168.1.20", "nas", "printer.local", "b\u00fccher-laden.example", "127.0.0.1", "::1", "fd12:3456::20", "calendar.garden-shop.example", "en.m.garden-shop.example", "console.cloud.garden-shop.example",
    )

    @Test
    fun `labels in front of a registered name carry data, ordinary names don't`() {
        carrying.forEach { assertTrue(HostName.carriesData(it), it) }
        ordinary.forEach { assertFalse(HostName.carriesData(it), it) }
    }

    @Test
    fun `without the suffix list nothing passes that would ask with it`() {
        for (list in listOf(unreadable, failing, empty)) {
            carrying.forEach { assertTrue(HostName.carriesData(it, list), it) }
            // Plain two-label names need no list, so ordinary browsing goes on.
            listOf("collect.example", "docs.collect.example", "203.0.113.7", "nas", "printer.local").forEach { assertFalse(HostName.carriesData(it, list), it) }
            assertFalse(list.sameSite("example.com", "login.example.com"))
            assertTrue(list.sameSite("example.com", "example.com"))
        }
    }

    @Test
    fun `one site is one registered name`() {
        listOf(
            "example.com" to "login.example.com", "cdn.example.com" to "downloads.eu.example.com", "shop.co.uk" to "accounts.shop.co.uk",
            "me.github.io" to "docs.me.github.io", "203.0.113.7" to "203.0.113.7",
        ).forEach { (a, b) -> assertTrue(PublicSuffixes.sameSite(a, b) && PublicSuffixes.sameSite(b, a), "$a $b") }
        listOf(
            "example.com" to "example.com.collect.example", "example.com" to "notexample.com", "shop.co.uk" to "other.co.uk", "me.github.io" to "you.github.io",
            "github.io" to "me.github.io", "203.0.113.7" to "198.51.113.7", "nas.home.arpa" to "router.home.arpa", "a.bucket.s3.eu-west-1.amazonaws.com" to "b.other.s3.eu-west-1.amazonaws.com",
        ).forEach { (a, b) -> assertFalse(PublicSuffixes.sameSite(a, b) || PublicSuffixes.sameSite(b, a), "$a $b") }
    }

    @Test
    fun `a redirect rule without the suffix list goes on to the same host only`() {
        val rule = RedirectRule(TaintSeed(setOf("web_read"), emptySet()), unreadable)
        assertTrue(rule.follows("http://example.com/a?x=1", "http://example.com/a?x=1", "https://www.example.com/a"))
        assertFalse(rule.follows("https://example.com/a?x=1", "https://example.com/a?x=1", "https://login.example.com/a"))
        assertFalse(rule.follows("https://example.com/a?x=1", "https://example.com/a?x=1", "https://example.com@other.example/a"))
        assertFalse(rule.follows("https://example.com/a?x=1", "https://example.com/a?x=1", "https://example.com\\@other.example/a"))
    }

    @Test
    fun `an address written as one number keeps its port check`() {
        listOf("3405803783", "0xcb007107").forEach { assertTrue(HostName.carriesDataInPort("http://$it:4821/", it), it) }
        listOf("nas", "192.168.1.20").forEach { assertFalse(HostName.carriesDataInPort("http://$it:4821/", it), it) }
    }

    @Test
    fun `several headers with a free choice carry data together`() {
        fun carry(vararg headers: Pair<String, String>) = RequestHeaders.carryData(
            kotlinx.serialization.json.buildJsonObject { put("headers", kotlinx.serialization.json.JsonObject(headers.associate { (k, v) -> k to kotlinx.serialization.json.JsonPrimitive(v) })) },
        )
        assertFalse(carry("User-Agent" to "curl/8.5.0", "Accept" to "application/json", "Accept-Language" to "en-US,en;q=0.9"))
        assertTrue(carry("User-Agent" to "curl/8.5.0", "API-Version" to "2024-08-21"))
    }

    @Test
    fun `a redirect may go back to where the call started, and a name is one in either script`() {
        val rule = RedirectRule(TaintSeed(setOf("web_read"), emptySet()))
        assertTrue(rule.follows("https://app.example/a?x=1", "https://login.other.example/b", "https://app.example/done"))
        assertTrue(rule.follows("http://m\u00fcller.example/?x=1", "http://m\u00fcller.example/?x=1", "https://www.xn--mller-kva.example/"))
        assertFalse(rule.follows("http://fa\u00df.example/?x=1", "http://fa\u00df.example/?x=1", "https://fass.example/"))
    }

    @Test
    fun `an address too long to pass on says so`() {
        assertTrue("The address is cut here: it has 9020 characters" in RedirectRule.stopped("It redirects.", "https://example.com/" + "a".repeat(9_000)))
    }

    @Test
    fun `long input is judged quickly`() {
        val long = "a-".repeat(50_000)
        val headers = listOf("Accept", "User-Agent", "Accept-Language", "API-Version").map { name ->
            kotlinx.serialization.json.buildJsonObject { put("headers", kotlinx.serialization.json.buildJsonObject { put(name, kotlinx.serialization.json.JsonPrimitive(long)) }) }
        }
        val spent = measureTime {
            headers.forEach { assertTrue(RequestHeaders.carryData(it)) }
            assertTrue(HostName.carriesData("a.".repeat(2_000) + "collect.example"))
            assertEquals(false, PublicSuffixes.sameSite("a.".repeat(2_000) + "collect.example", "example.com"))
        }
        assertTrue(spent.inWholeMilliseconds < 2_000, "$spent")
    }
}
