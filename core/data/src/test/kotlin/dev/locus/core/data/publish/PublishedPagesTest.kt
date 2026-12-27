package dev.locus.core.data.publish

import dev.locus.core.testing.TestVault
import dev.locus.core.testing.TestGraph
import dev.locus.core.data.repository.KeysClosedException
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.integrations.PublishHost
import dev.locus.core.agent.integrations.PublishedSite
import dev.locus.core.agent.integrations.SitePublisher
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The list of published pages (docs/design/publish.md), kept in a small file of its own. */
class PublishedPagesTest {
    private val dir = Files.createTempDirectory("published").toFile()
    private val file = File(dir, "published-pages.json")
    private var now = 1_000L

    private fun store() = PublishedPagesFile(file) { now }

    @Test
    fun `pages survive a restart, newest first`() = runTest {
        val first = store()
        val chat = first.record(PublishedSite(PublishHost.NETLIFY, "site-1", "https://a.netlify.app"), "Fix tests", PublishedPage.Kind.CHAT, "chat:c1")
        now = 2_000L
        first.record(PublishedSite(PublishHost.CLOUDFLARE, "locus-chart-abc234", "https://locus-chart-abc234.me.workers.dev"), "Chart", PublishedPage.Kind.ARTIFACT, "artifact:c1:k")

        val reopened = store().pages.value
        assertEquals(listOf("Chart", "Fix tests"), reopened.map { it.title })
        assertEquals(chat, reopened.last())
        assertEquals(PublishHost.CLOUDFLARE, reopened.first().publishHost)
    }

    @Test
    fun `an update keeps the page and its site, with the new time and address`() = runTest {
        val pages = store()
        val page = pages.record(PublishedSite(PublishHost.VERCEL, "locus-x-abc234", null), "Report", PublishedPage.Kind.CHAT, "chat:c2")
        now = 5_000L
        val updated = pages.record(PublishedSite(PublishHost.VERCEL, "locus-x-abc234", "https://locus-x-abc234.vercel.app"), "Report v2", PublishedPage.Kind.CHAT, "chat:c2", existing = page)

        assertEquals(page.id, updated.id)
        assertEquals(1_000L, updated.publishedAt)
        assertEquals(5_000L, updated.updatedAt)
        assertEquals("https://locus-x-abc234.vercel.app", updated.url)
        assertEquals(listOf(updated), store().pages.value)
    }

    @Test
    fun `removing forgets the page, and an unreadable file counts as empty`() = runTest {
        val pages = store()
        val page = pages.record(PublishedSite(PublishHost.NETLIFY, "s", "https://s.netlify.app"), "Page", PublishedPage.Kind.CHAT, "chat:c3")
        pages.remove(page.id)
        assertTrue(store().pages.value.isEmpty())

        file.writeText("{not json")
        assertTrue(store().pages.value.isEmpty())
        // And writing over it works.
        store().record(PublishedSite(PublishHost.NETLIFY, "t", null), "Again", PublishedPage.Kind.CHAT, "chat:c4")
        assertEquals(listOf("Again"), store().pages.value.map { it.title })
    }

    /** A Netlify that makes site s1, waits for [deploying] before it takes a deploy, and gives up on it when [fails]; [state] is a deploy's else. */
    private fun service(
        pages: PublishedPagesFile,
        scope: CoroutineScope,
        deploying: CompletableDeferred<Unit>,
        state: () -> String = { "ready" },
        fails: () -> Boolean = { false },
        looking: suspend () -> Unit = {},
    ) = PublishService(
        SitePublisher(
            HttpClient(
                MockEngine { req ->
                    val path = req.url.encodedPath
                    if (path == "/api/v1/sites" && req.method == HttpMethod.Post) sitesMade++
                    if (path.endsWith("/deploys")) deploying.await()
                    val body = when {
                        path == "/api/v1/sites" && req.method == HttpMethod.Get -> "[]"
                        "/deploys" in path -> """{"id":"d1","state":"${if (fails()) "error" else state()}","ssl_url":"https://s1.netlify.app","required":[]}"""
                        else -> """{"id":"$site","name":"locus-x","ssl_url":"https://s1.netlify.app"}"""
                    }
                    respond(body, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                },
            ),
            SecretResolver { "ntok" },
            pause = { looking() },
        ),
        pages, File(dir, "work"), flowOf(setOf("integration-netlify")), { emptyList() }, scope,
    )

    private val site = "11111111-2222-3333-4444-555555555555"
    private var sitesMade = 0

    private suspend fun PublishService.go(existing: PublishedPage? = null): PublishedPage {
        val folder = newSiteFolder().apply { File(this, "index.html").writeText("<p>hi</p>") }
        return publish(PublishHost.NETLIFY, folder, "Fix tests", PublishedPage.Kind.CHAT, "chat:c1", existing)
    }

    @Test
    fun `a page whose screen closed while it was deployed is listed, and finishes`() = runBlocking<Unit> {
        val pages = store()
        val deploying = CompletableDeferred<Unit>()
        val app = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = service(pages, app, deploying)
        val screen = launch { service.go() }
        val started = pages.pages.first { it.isNotEmpty() }.single()
        assertTrue(started.unfinished)
        assertEquals(listOf(started), store().pages.value)
        screen.cancelAndJoin()
        deploying.complete(Unit)
        val done = pages.pages.first { list -> list.none { it.unfinished } }.single()
        assertEquals(started.id to "https://s1.netlify.app", done.id to done.url)
        app.cancel()
    }

    @Test
    fun `a page that couldn't go online stays listed as unfinished, and trying again uses its site`() = runBlocking<Unit> {
        val pages = store()
        var fails = true
        val app = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = service(pages, app, CompletableDeferred(Unit), fails = { fails })
        assertFailsWith<ToolException> { service.go() }
        val left = pages.pages.value.single()
        assertTrue(left.unfinished)
        fails = false
        val done = service.go(existing = left)
        assertEquals(left.id, done.id)
        assertFalse(done.unfinished)
        assertEquals(listOf(done), pages.pages.value)
        assertEquals(1, sitesMade)
        app.cancel()
    }

    @Test
    fun `a page its host is still processing is unfinished until it's found online`() = runBlocking<Unit> {
        val pages = store()
        var state = "processing"
        val app = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = service(pages, app, CompletableDeferred(Unit), state = { state })
        val page = service.go()
        assertTrue(page.unfinished)
        service.checkPending()
        // Also after Locus was closed: the list keeps which deploy it is.
        assertEquals(listOf(page), store().pages.value)
        state = "ready"
        service.checkPending()
        assertEquals(listOf(page.copy(unfinished = false, pending = null)), store().pages.value)

        // An update still being processed is unfinished too; one the host gives up on stays so, with nothing left to look at.
        state = "processing"
        assertTrue(service.go(existing = pages.pages.value.single()).unfinished)
        state = "error"
        service.checkPending()
        assertEquals(true to null, pages.pages.value.single().let { it.unfinished to it.pending })
        app.cancel()
    }

    @Test
    fun `Locus ended while it waits for the host finds the page online the next time`() = runBlocking<Unit> {
        val app = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val waiting = CompletableDeferred<Unit>()
        val service = service(store(), app, CompletableDeferred(Unit), state = { "processing" }, looking = { waiting.complete(Unit); awaitCancellation() })
        app.launch { service.go() }
        waiting.await()
        // The process goes, and the list is read again.
        val left = store().pages.value.single()
        assertEquals(true to "d1", left.unfinished to left.pending)
        app.coroutineContext[Job]!!.cancelAndJoin()

        val next = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val again = store()
        service(again, next, CompletableDeferred(Unit)).checkPending()
        assertEquals(listOf(left.copy(unfinished = false, pending = null)), again.pages.value)
        next.cancel()
    }

    @Test
    fun `an update the host gives up on while Locus waits leaves the page as it was`() = runBlocking<Unit> {
        val pages = store()
        var state = "ready"
        val during = mutableListOf<String?>()
        val app = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = service(pages, app, CompletableDeferred(Unit), state = { state }, looking = { during += pages.pages.value.single().pending; state = "error" })
        val page = service.go()
        state = "processing"
        assertFailsWith<ToolException> { service.go(existing = page) }
        assertEquals(listOf<String?>("d1"), during)
        assertEquals(listOf(page), pages.pages.value)
        app.cancel()
    }

    @Test
    fun `a Vercel page still building is listed with its address, and finished once it's online`() = runBlocking<Unit> {
        val pages = store()
        var state = "BUILDING"
        val app = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val vercel = HttpClient(
            MockEngine { req ->
                val body = if (req.url.encodedPath.endsWith("/domains")) """{"domains":[{"name":"locus-x.vercel.app"}]}""" else """{"id":"dpl_1","readyState":"$state"}"""
                respond(body, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
            },
        )
        val service = PublishService(SitePublisher(vercel, SecretResolver { "vtok" }, pause = {}), pages, File(dir, "work"), flowOf(setOf("integration-vercel")), { emptyList() }, app)
        val folder = service.newSiteFolder().apply { File(this, "index.html").writeText("<p>hi</p>") }
        val page = service.publish(PublishHost.VERCEL, folder, "Fix tests", PublishedPage.Kind.CHAT, "chat:c1", null)
        assertEquals(Triple(true, "dpl_1", "https://locus-x.vercel.app"), Triple(page.unfinished, page.pending, page.url))
        service.checkPending()
        assertTrue(pages.pages.value.single().unfinished)
        state = "READY"
        service.checkPending()
        assertEquals(page.copy(unfinished = false, pending = null), pages.pages.value.single())
        app.cancel()
    }

    @Test
    fun `a Vercel page is listed before the request that may make its project, and goes when Vercel refuses`() = runBlocking<Unit> {
        val pages = store()
        var status = HttpStatusCode.Forbidden
        val listed = mutableListOf<Int>()
        val app = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val vercel = HttpClient(
            MockEngine { req ->
                if (req.method == HttpMethod.Post) listed += pages.pages.value.size
                if (status == HttpStatusCode.BadGateway) throw java.io.IOException("connection lost")
                respond("""{"error":{"code":"forbidden","message":"no"}}""", status, headersOf("Content-Type", "application/json"))
            },
        )
        val service = PublishService(SitePublisher(vercel, SecretResolver { "vtok" }), pages, File(dir, "work"), flowOf(setOf("integration-vercel")), { emptyList() }, app)
        suspend fun go(existing: PublishedPage? = null) {
            val folder = service.newSiteFolder().apply { File(this, "index.html").writeText("<p>hi</p>") }
            service.publish(PublishHost.VERCEL, folder, "Fix tests", PublishedPage.Kind.CHAT, "chat:c1", existing)
        }
        assertFailsWith<ToolException> { go() }
        assertTrue(pages.pages.value.isEmpty())
        // No answer: Vercel may have made it, so it stays to finish or remove, also when finishing it is refused.
        status = HttpStatusCode.BadGateway
        assertFailsWith<Exception> { go() }
        val left = pages.pages.value.single()
        assertTrue(left.unfinished)
        status = HttpStatusCode.Forbidden
        assertFailsWith<ToolException> { go(existing = left) }
        assertEquals(listOf(left), pages.pages.value)
        assertEquals(listOf(1, 1, 1), listed)
        app.cancel()
    }

    @Test
    fun `with the saved keys unreadable nothing is published and the list stays as it was`() = runBlocking<Unit> {
        val app = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val vault = TestVault(open = false)
        val g = TestGraph(app, vault = vault)
        g.http = { respond("[]", HttpStatusCode.OK, headersOf("Content-Type", "application/json")) }
        val service = PublishService(g.context, g.httpClient, SecretResolver { "ntok" }, g.secrets, g.settingsRepository, app)
        assertFailsWith<KeysClosedException> { service.vaultValues() }
        assertFailsWith<KeysClosedException> { service.go() }
        assertEquals(emptyList(), g.requests.toList())
        assertEquals(emptyList(), service.pages.value)
        vault.setOpen(true)
        assertEquals(emptyList(), service.vaultValues().toList())
        app.cancel()
    }
}
