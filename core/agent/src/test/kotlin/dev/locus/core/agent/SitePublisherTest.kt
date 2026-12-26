package dev.locus.core.agent

import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.integrations.PendingDeploy
import dev.locus.core.agent.integrations.PublishHost
import dev.locus.core.agent.integrations.PublishedSite
import dev.locus.core.agent.integrations.SitePublisher
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Publish to your own host (docs/design/publish.md) goes through the deploy tools' own code, against a fake HTTP server. */
class SitePublisherTest {
    private val base = Files.createTempDirectory("publish").toFile()
    private val seen = mutableListOf<HttpRequestData>()
    private var looks = 0
    private val page = "<!doctype html><title>Fix tests</title><p>hello</p>"
    private val siteId = "11111111-2222-3333-4444-555555555555"

    private fun folder(): File = File(base, "build/site").apply {
        mkdirs()
        File(this, "index.html").writeText(page)
    }

    private fun publisher(secrets: Map<String, String>, route: MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) =
        SitePublisher(HttpClient(MockEngine { req -> seen += req; route(req) }), SecretResolver { secrets[it] }, pause = { looks++ })

    private fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf("Content-Type", "application/json"))

    private fun HttpRequestData.text() = (body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()

    private fun sha1(s: String) = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    @Test
    fun `a new netlify page creates its own site and makes a production deploy, in that exact shape`() = runBlocking<Unit> {
        val publisher = publisher(mapOf("integration-netlify" to "ntok")) { req ->
            val path = req.url.encodedPath
            when {
                path == "/api/v1/sites" && req.method == HttpMethod.Get -> json("[]")
                path == "/api/v1/sites" && req.method == HttpMethod.Post ->
                    json("""{"id":"$siteId","name":"locus-fix-tests-abc234","ssl_url":"https://locus-fix-tests-abc234.netlify.app"}""")
                path == "/api/v1/sites/$siteId/deploys" -> json("""{"id":"d1","state":"uploading","required":["${sha1(page)}"]}""")
                path == "/api/v1/deploys/d1/files/index.html" -> json("""{"id":"f"}""")
                path == "/api/v1/deploys/d1" -> json("""{"id":"d1","state":"ready","ssl_url":"https://locus-fix-tests-abc234.netlify.app"}""")
                else -> error("unexpected ${req.method} ${req.url}")
            }
        }
        val name = SitePublisher.newSiteName("Fix tests", suffix = "abc234")
        assertEquals("locus-fix-tests-abc234", name)

        val site = publisher.publish(PublishHost.NETLIFY, folder(), name, update = false)

        assertEquals(PublishedSite(PublishHost.NETLIFY, siteId, "https://locus-fix-tests-abc234.netlify.app"), site)
        assertEquals(listOf(HttpMethod.Get, HttpMethod.Post, HttpMethod.Post, HttpMethod.Put, HttpMethod.Get), seen.map { it.method })
        // The lookup by name, then the site, the digests (production, so not a draft), the one file, the final state.
        assertEquals(name, seen[0].url.parameters["name"])
        assertEquals("""{"name":"$name"}""", seen[1].text())
        assertEquals("Published from Locus", seen[2].url.parameters["title"])
        assertEquals(
            mapOf("/index.html" to sha1(page)),
            Json.parseToJsonElement(seen[2].text()).jsonObject["files"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content },
        )
        assertEquals("false", Json.parseToJsonElement(seen[2].text()).jsonObject["draft"]!!.jsonPrimitive.content)
        assertEquals(page, (seen[3].body as OutgoingContent.ByteArrayContent).bytes().decodeToString())
        assertTrue(seen.all { it.headers["Authorization"] == "Bearer ntok" && it.url.host == "api.netlify.com" })
    }

    @Test
    fun `an update deploys to the recorded site without creating one`() = runBlocking<Unit> {
        val publisher = publisher(mapOf("integration-netlify" to "ntok")) { req ->
            when (req.url.encodedPath) {
                "/api/v1/sites/$siteId" -> json("""{"id":"$siteId","name":"locus-x","ssl_url":"https://locus-x.netlify.app"}""")
                "/api/v1/sites/$siteId/deploys" -> json("""{"id":"d2","state":"ready","required":[],"ssl_url":"https://locus-x.netlify.app"}""")
                else -> error("unexpected ${req.method} ${req.url}")
            }
        }
        val site = publisher.publish(PublishHost.NETLIFY, folder(), siteId, update = true)
        assertEquals("https://locus-x.netlify.app", site.url)
        assertTrue(seen.none { it.method == HttpMethod.Post && it.url.encodedPath == "/api/v1/sites" })
    }

    @Test
    fun `unpublish deletes what publish made and a page already gone counts as removed`() = runBlocking<Unit> {
        val publisher = publisher(mapOf("integration-netlify" to "ntok", "integration-vercel" to "vtok")) { req ->
            when {
                req.method == HttpMethod.Delete && req.url.encodedPath == "/api/v1/sites/$siteId" -> respond("", HttpStatusCode.NoContent)
                req.method == HttpMethod.Delete && req.url.encodedPath == "/v9/projects/locus-gone-abc234" ->
                    json("""{"error":{"code":"not_found","message":"Project not found"}}""", HttpStatusCode.NotFound)
                else -> error("unexpected ${req.method} ${req.url}")
            }
        }
        publisher.unpublish(PublishedSite(PublishHost.NETLIFY, siteId, null))
        publisher.unpublish(PublishedSite(PublishHost.VERCEL, "locus-gone-abc234", null))
        assertEquals(2, seen.size)
        // A name that isn't an ID is never sent anywhere.
        assertFailsWith<ToolException> { publisher.unpublish(PublishedSite(PublishHost.NETLIFY, "../accounts", null)) }
        assertEquals(2, seen.size)
    }

    @Test
    fun `cloudflare unpublish never deletes a worker locus didn't tag`() = runBlocking<Unit> {
        val publisher = publisher(mapOf("integration-cloudflare" to "ctok 0123456789abcdef0123456789abcdef")) { req ->
            when {
                req.url.encodedPath.endsWith("/workers/scripts") ->
                    json("""{"success":true,"result":[{"id":"locus-mine-abc234","tags":["locus-static"]},{"id":"their-api","tags":[]}]}""")
                req.method == HttpMethod.Delete -> json("""{"success":true,"result":null}""")
                else -> error("unexpected ${req.method} ${req.url}")
            }
        }
        publisher.unpublish(PublishedSite(PublishHost.CLOUDFLARE, "locus-mine-abc234", null))
        assertEquals("/client/v4/accounts/0123456789abcdef0123456789abcdef/workers/scripts/locus-mine-abc234", seen.last().url.encodedPath)
        assertFailsWith<ToolException> { publisher.unpublish(PublishedSite(PublishHost.CLOUDFLARE, "their-api", null)) }
        assertTrue(seen.none { it.method == HttpMethod.Delete && it.url.encodedPath.endsWith("their-api") })
    }

    @Test
    fun `vercel publishes to production with no framework and reports the production domain`() = runBlocking<Unit> {
        val publisher = publisher(mapOf("integration-vercel" to "vtok")) { req ->
            when (req.url.encodedPath) {
                "/v13/deployments" -> json("""{"id":"dpl_1","url":"locus-a-abc234-me.vercel.app","readyState":"READY"}""")
                "/v9/projects/locus-a-abc234/domains" -> json("""{"domains":[{"name":"locus-a-abc234.vercel.app","verified":true}],"pagination":{}}""")
                else -> error("unexpected ${req.method} ${req.url}")
            }
        }
        val site = publisher.publish(PublishHost.VERCEL, folder(), "locus-a-abc234", update = false)
        val body = Json.parseToJsonElement(seen[0].text()).jsonObject
        assertEquals("production", body["target"]!!.jsonPrimitive.content)
        assertTrue("\"framework\":null" in seen[0].text())
        assertEquals("true", seen[1].url.parameters["production"])
        // The production domain, which Standard Protection leaves public, not the generated deployment URL.
        assertEquals("https://locus-a-abc234.vercel.app", site.url)
    }

    @Test
    fun `only hosts with a key are offered, and new names suit every host`() = runBlocking<Unit> {
        val publisher = publisher(mapOf("integration-cloudflare" to "c", "integration-vercel" to " ")) { error("no calls") }
        assertEquals(listOf(PublishHost.CLOUDFLARE), publisher.configured())
        val name = SitePublisher.newSiteName("Ünïcode & <script> — a very long title that goes on and on")
        assertTrue(Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$").matches(name), name)
        assertTrue(name.startsWith("locus-n-code-script-a-very-long"), name)
        assertTrue(Regex("^locus-[a-z0-9]{6}$").matches(SitePublisher.newSiteName("日本語")))
    }

    @Test
    fun `a new netlify site is told before its deploy, and a deploy netlify gives up on fails with its reason`() = runBlocking<Unit> {
        val publisher = publisher(mapOf("integration-netlify" to "ntok")) { req ->
            when {
                req.url.encodedPath == "/api/v1/sites" && req.method == HttpMethod.Get -> json("[]")
                req.url.encodedPath == "/api/v1/sites" -> json("""{"id":"$siteId","name":"locus-x","ssl_url":"https://locus-x.netlify.app"}""")
                req.url.encodedPath == "/api/v1/sites/$siteId/deploys" -> json("""{"id":"d1","state":"error","error_message":"Out of credits","required":[]}""")
                else -> error("unexpected ${req.method} ${req.url}")
            }
        }
        val made = mutableListOf<Pair<PublishedSite, Int>>()
        val e = assertFailsWith<ToolException> { publisher.publish(PublishHost.NETLIFY, folder(), "locus-x-abc234", update = false) { site, _ -> made += site to seen.size } }
        assertEquals("Netlify couldn't put the page online: Out of credits", e.message)
        // After the lookup and the site, before the deploy.
        assertEquals(listOf(PublishedSite(PublishHost.NETLIFY, siteId, "https://locus-x.netlify.app") to 2), made)
    }

    @Test
    fun `a vercel project is told before the request that may make it, and again when it was refused`() = runBlocking<Unit> {
        var taken = false
        val made = mutableListOf<Triple<String, Boolean, Int>>()
        val told: suspend (PublishedSite, Boolean) -> Unit = { site, there -> made += Triple(site.site, there, seen.size) }
        val publisher = publisher(mapOf("integration-vercel" to "vtok")) { req ->
            when {
                req.url.encodedPath != "/v13/deployments" -> json("""{"domains":[{"name":"locus-a-abc234.vercel.app","verified":true}],"pagination":{}}""")
                taken -> json("""{"id":"dpl_1","url":"locus-a-abc234-me.vercel.app","readyState":"READY"}""")
                else -> json("""{"error":{"code":"forbidden","message":"Not allowed"}}""", HttpStatusCode.Forbidden)
            }
        }
        assertFailsWith<ToolException> { publisher.publish(PublishHost.VERCEL, folder(), "locus-a-abc234", update = false, onSite = told) }
        assertEquals(listOf(Triple("locus-a-abc234", true, 0), Triple("locus-a-abc234", false, 1)), made)
        taken = true
        made.clear()
        seen.clear()
        publisher.publish(PublishHost.VERCEL, folder(), "locus-a-abc234", update = false, onSite = told)
        assertEquals(listOf(Triple("locus-a-abc234", true, 0)), made)
    }

    /** A Netlify that has site [siteId] and gives [states] in turn, the last one from then on: the deploy's answer, then each look. */
    private fun processing(vararg states: String): SitePublisher {
        val left = ArrayDeque(states.toList())
        return publisher(mapOf("integration-netlify" to "ntok")) { req ->
            val state = if ("/deploys" in req.url.encodedPath) left.removeFirst().also { if (left.isEmpty()) left += it } else ""
            when {
                state == "gone" -> json("""{"code":404,"message":"Not Found"}""", HttpStatusCode.NotFound)
                state == "offline" -> json("{}", HttpStatusCode.BadGateway)
                state.isNotEmpty() -> json("""{"id":"d1","state":"$state","error_message":${if (state == "error") "\"Too big\"" else "null"},"ssl_url":"https://locus-x.netlify.app"}""")
                else -> json("""{"id":"$siteId","name":"locus-x","ssl_url":"https://locus-x.netlify.app"}""")
            }
        }
    }

    @Test
    fun `a netlify page is done once it's online, and pending when netlify takes long`() = runBlocking<Unit> {
        // A look that fails says nothing about the page.
        val soon = processing("uploaded", "processing", "offline", "ready").publish(PublishHost.NETLIFY, folder(), siteId, update = true)
        assertEquals(null to 3, soon.pending to looks)

        looks = 0
        val long = processing("processing").publish(PublishHost.NETLIFY, folder(), siteId, update = true)
        assertEquals("d1" to SitePublisher.LOOKS, long.pending to looks)
        assertEquals("https://locus-x.netlify.app", long.url)

        val e = assertFailsWith<ToolException> { processing("processing", "error").publish(PublishHost.NETLIFY, folder(), siteId, update = true) }
        assertEquals("Netlify couldn't put the page online: Too big", e.message)
    }

    @Test
    fun `a netlify deploy still processing is told before the first look`() = runBlocking<Unit> {
        val told = mutableListOf<Pair<String?, Int>>()
        processing("processing", "ready").publish(PublishHost.NETLIFY, folder(), siteId, update = true) { site, _ -> told += site.pending to looks }
        assertEquals(listOf(null to 0, "d1" to 0), told)
        // One that's online at once has nothing to come back to.
        told.clear()
        processing("ready").publish(PublishHost.NETLIFY, folder(), siteId, update = true) { site, _ -> told += site.pending to looks }
        assertEquals(listOf<String?>(null), told.map { it.first })
    }

    @Test
    fun `a look netlify doesn't answer ends after ten seconds`() = runTest {
        val hanging = SitePublisher(HttpClient(MockEngine { awaitCancellation() }), SecretResolver { "ntok" })
        assertEquals(PendingDeploy.PROCESSING, withTimeoutOrNull(60_000) { hanging.pendingDeploy(PublishedSite(PublishHost.NETLIFY, siteId, null, pending = "d1")) })
        assertEquals(10_000, testScheduler.currentTime)
    }

    @Test
    fun `a vercel page whose file can't be uploaded made nothing`() = runBlocking<Unit> {
        val made = mutableListOf<Boolean>()
        val publisher = publisher(mapOf("integration-vercel" to "vtok")) { req ->
            if (req.url.encodedPath == "/v2/files") throw java.io.IOException("connection lost")
            json("""{"error":{"code":"missing_files","message":"Missing files","missing":[]}}""", HttpStatusCode.BadRequest)
        }
        assertFailsWith<Exception> { publisher.publish(PublishHost.VERCEL, folder(), "locus-a-abc234", update = false) { _, there -> made += there } }
        assertEquals(listOf(true, false), made)
        assertEquals("/v2/files", seen.last().url.encodedPath)
    }

    /** A Vercel that gives [states] in turn, the last one from then on: the deployment's answer, then each look. "READY/STAGED" has a substate. */
    private fun building(vararg states: String, domain: String? = "locus-a-abc234.vercel.app"): SitePublisher {
        val left = ArrayDeque(states.toList())
        return publisher(mapOf("integration-vercel" to "vtok")) { req ->
            if (req.url.encodedPath.endsWith("/domains")) {
                return@publisher json("""{"domains":[${domain?.let { """{"name":"$it","verified":true}""" }.orEmpty()}],"pagination":{}}""")
            }
            assertEquals(if (req.method == HttpMethod.Post) "/v13/deployments" else "/v13/deployments/dpl_1", req.url.encodedPath)
            val state = left.removeFirst().also { if (left.isEmpty()) left += it }
            when (state) {
                "gone" -> json("""{"error":{"code":"not_found","message":"The deployment was not found"}}""", HttpStatusCode.NotFound)
                "offline" -> json("{}", HttpStatusCode.BadGateway)
                else -> {
                    val (ready, sub) = state.split("/").let { it[0] to it.getOrNull(1) }
                    val failed = if (ready == "ERROR") ""","errorMessage":"${"Too big. ".repeat(60)}"""" else ""
                    json("""{"id":"dpl_1","url":"x.vercel.app","readyState":"$ready"${sub?.let { ""","readySubstate":"$it"""" }.orEmpty()}$failed}""")
                }
            }
        }
    }

    private suspend fun SitePublisher.toVercel(onSite: suspend (PublishedSite, Boolean) -> Unit = { _, _ -> }) =
        publish(PublishHost.VERCEL, folder(), "locus-a-abc234", update = false, onSite = onSite)

    private val vercelUrl = "https://locus-a-abc234.vercel.app"

    @Test
    fun `a vercel page is done once it's online, and pending with its address when vercel takes long`() = runBlocking<Unit> {
        assertEquals(PublishedSite(PublishHost.VERCEL, "locus-a-abc234", vercelUrl), building("READY/PROMOTED").toVercel())
        assertEquals(0, looks)
        // A look that fails says nothing about the page, and a built one isn't served yet while it's staged.
        val soon = building("QUEUED", "INITIALIZING", "offline", "BUILDING", "READY/STAGED", "READY/PROMOTED").toVercel()
        assertEquals(PublishedSite(PublishHost.VERCEL, "locus-a-abc234", vercelUrl) to 5, soon to looks)

        looks = 0
        val long = building("BUILDING").toVercel()
        assertEquals(PublishedSite(PublishHost.VERCEL, "locus-a-abc234", vercelUrl, pending = "dpl_1") to SitePublisher.LOOKS, long to looks)
        // No address yet: none is made up.
        assertEquals(null, building("BUILDING", domain = null).toVercel().url)
    }

    @Test
    fun `a vercel page that doesn't come online fails with vercel's reason`() = runBlocking<Unit> {
        val e = assertFailsWith<ToolException> { building("BUILDING", "ERROR").toVercel() }
        assertEquals("Vercel couldn't put the page online: " + "Too big. ".repeat(60).take(300), e.message)
        for (state in listOf("CANCELED", "BLOCKED", "gone")) {
            assertEquals("Vercel couldn't put the page online.", assertFailsWith<ToolException>(state) { building("BUILDING", state).toVercel() }.message)
        }
    }

    @Test
    fun `a vercel deployment still building is told before the first look`() = runBlocking<Unit> {
        val told = mutableListOf<Pair<String?, Int>>()
        building("QUEUED", "READY").toVercel { site, there -> told += site.pending to looks; assertTrue(there) }
        assertEquals(listOf(null to 0, "dpl_1" to 0), told)
    }

    @Test
    fun `a pending vercel deployment is asked about later`() = runBlocking<Unit> {
        val pending = PublishedSite(PublishHost.VERCEL, "locus-a-abc234", null, pending = "dpl_1")
        val found = listOf("BUILDING", "offline", "READY/STAGED", "READY/PROMOTED", "READY", "ERROR", "gone").associateWith { building(it).pendingDeploy(pending) }
        assertEquals(
            mapOf(
                "BUILDING" to PendingDeploy.PROCESSING, "offline" to PendingDeploy.PROCESSING, "READY/STAGED" to PendingDeploy.PROCESSING,
                "READY/PROMOTED" to PendingDeploy.ONLINE, "READY" to PendingDeploy.ONLINE, "ERROR" to PendingDeploy.FAILED, "gone" to PendingDeploy.FAILED,
            ),
            found,
        )
        // An id that isn't one of Vercel's is never sent anywhere.
        seen.clear()
        for (id in listOf("../projects", "d1", "dpl_1/events")) assertEquals(PendingDeploy.PROCESSING, building("READY").pendingDeploy(pending.copy(pending = id)))
        assertTrue(seen.isEmpty())
    }

    @Test
    fun `a pending netlify deploy is asked about later`() = runBlocking<Unit> {
        val pending = PublishedSite(PublishHost.NETLIFY, siteId, null, pending = "d1")
        assertEquals(PendingDeploy.PROCESSING, processing("processing").pendingDeploy(pending))
        assertEquals(PendingDeploy.PROCESSING, processing("offline").pendingDeploy(pending))
        assertEquals(PendingDeploy.ONLINE, processing("ready").pendingDeploy(pending))
        assertEquals(PendingDeploy.FAILED, processing("error").pendingDeploy(pending))
        // Its site or itself was deleted: it never comes online.
        assertEquals(PendingDeploy.FAILED, processing("gone").pendingDeploy(pending))
        // An id that isn't one is never sent anywhere.
        seen.clear()
        assertEquals(PendingDeploy.PROCESSING, processing("ready").pendingDeploy(pending.copy(pending = "../sites")))
        assertTrue(seen.isEmpty())
    }
}
