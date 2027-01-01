package dev.locus.core.browser

import dev.locus.core.agent.RedirectRule
import dev.locus.core.agent.RunScope
import dev.locus.core.agent.TaintSeed
import dev.locus.core.agent.ToolCallContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Redirects while browser_open loads a page; a WebView can't run on the JVM, so these are the addresses it would report. */
class OpenRedirectsTest {
    private fun opening(url: String, sources: Set<String> = emptySet(), privateReads: Set<String> = emptySet(), named: Set<String> = emptySet(), setUp: Set<String> = emptySet()) = runBlocking {
        val seed = TaintSeed(sources, named, privateReads)
        withContext(ToolCallContext("c", "k", 0, null, run = RunScope(taint = seed, trustedHosts = { setUp }))) { OpenRedirects(url, RedirectRule.ofCall()) }
    }

    @Test
    fun `a redirect to another site stops and names the address`() {
        listOf(
            opening("https://named.example/go?to=https://other.example", sources = setOf("web_read"), named = setOf("named.example")),
            opening("https://named.example/go/other.example/4821", privateReads = setOf("read_file"), named = setOf("named.example")),
            opening("https://approved.example/go?x=1", sources = setOf("browser_read")),
        ).forEach { redirects ->
            assertTrue(redirects.stops("https://other.example/?d=4821", byPerson = false))
            assertTrue("https://other.example/?d=4821" in redirects.stopped.orEmpty())
        }
    }

    @Test
    fun `ordinary redirects go on`() {
        val redirects = opening("http://named.example/", sources = setOf("web_read"), setUp = setOf("setup.example"))
        listOf("https://named.example/", "https://www.named.example/", "https://login.named.example/start?next=%2F", "https://named.example/home", "https://setup.example/x", "https://sent.example/by/the/server", "https://named.example/back")
            .forEach { assertFalse(redirects.stops(it, byPerson = false), it) }
        assertNull(redirects.stopped)
        assertFalse(opening("https://named.example/").stops("https://other.example/a", byPerson = false), "a task that read nothing")
    }

    @Test
    fun `what the person taps goes on, and the next step is judged from there`() {
        val redirects = opening("https://named.example/", sources = setOf("web_read"))
        assertFalse(redirects.stops("https://other.example/a?x=1", byPerson = true))
        assertFalse(redirects.stops("https://www.other.example/a", byPerson = false))
        assertTrue(redirects.stops("https://third.example/a", byPerson = false))
        assertEquals(true, redirects.stopped?.startsWith("www.other.example redirects"))
    }
}
