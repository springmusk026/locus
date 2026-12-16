package dev.locus.core.data.report

import com.sun.net.httpserver.HttpServer
import dev.locus.core.data.store.StoreBuild
import dev.locus.core.model.AuditEntry
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A report is posted once, to the address built in: a redirect is a failure, never followed (docs/design/report-reply.md). */
class ReportTransportTest {
    private val hits = CopyOnWriteArrayList<String>()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { ex ->
            hits += ex.requestMethod + " " + ex.requestURI.path
            ex.requestBody.readBytes()
            when (ex.requestURI.path) {
                "/moved" -> { ex.responseHeaders.add("Location", "http://${address.hostString}:${address.port}/elsewhere"); ex.sendResponseHeaders(302, -1) }
                "/permanent" -> { ex.responseHeaders.add("Location", "/elsewhere"); ex.sendResponseHeaders(308, -1) }
                else -> ex.sendResponseHeaders(200, -1)
            }
            ex.close()
        }
        start()
    }
    private val base = "http://${server.address.hostString}:${server.address.port}"

    @After fun stop() = server.stop(0)

    @Test fun `posts the JSON and returns the status`() = runBlocking {
        assertEquals(200, OkHttpReportTransport(OkHttpClient()).post("$base/report", "{}"))
        assertEquals(listOf("POST /report"), hits.toList())
    }

    @Test fun `a redirect is returned as is and not followed`() = runBlocking {
        val transport = OkHttpReportTransport(OkHttpClient())
        assertEquals(302, transport.post("$base/moved", "{}"))
        assertEquals(308, transport.post("$base/permanent", "{}"))
        assertEquals(listOf("POST /moved", "POST /permanent"), hits.toList())
    }

    @Test fun `a redirect counts as failed and records nothing`() = runTest {
        val g = TestGraph(backgroundScope)
        val recorded = mutableListOf<AuditEntry>()
        val target = ReportTarget("chat-1", "reply-1", "bad reply", null, "m")
        val reporter = ReplyReporter(StoreBuild(reportUrl = "$base/moved"), "0.3.0", g.settingsRepository, OkHttpReportTransport(OkHttpClient()), { true }, { recorded += it })
        assertEquals(ReportOutcome.Failed(302), reporter.send(target, reporter.build(target, ReportReason.OTHER, "", false)))
        assertEquals(listOf("POST /moved"), hits.toList())
        assertTrue(recorded.isEmpty())
    }
}
