package dev.locus.core.data.report

import dev.locus.core.data.store.StoreBuild
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.REPLY_REPORT_ENTRY
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Sending a report through a fake HTTP layer: each outcome, what's posted, what Activity records, and hiding. */
class ReplyReporterTest {
    private val target = ReportTarget("chat-1", "reply-1", "bad reply", "my message", "gpt-5.2")
    private val url = "https://reports.example.org/report.php"

    private class FakeTransport(var status: Int = 200, var error: Exception? = null) : ReportTransport {
        val posts = mutableListOf<Pair<String, String>>()
        override suspend fun post(url: String, json: String): Int {
            posts += url to json
            error?.let { throw it }
            return status
        }
    }

    private fun TestGraph.reporter(transport: ReportTransport, online: Boolean = true, reportUrl: String = url, recorded: MutableList<AuditEntry> = mutableListOf()) =
        ReplyReporter(StoreBuild(reportUrl = reportUrl), "0.3.0", settingsRepository, transport, { online }, { recorded += it }, clock = { 1_000L })

    @Test
    fun `a sent report posts exactly the previewed body and is recorded in Activity`() = runTest {
        val g = TestGraph(backgroundScope)
        val http = FakeTransport()
        val recorded = mutableListOf<AuditEntry>()
        val reporter = g.reporter(http, recorded = recorded)
        val report = reporter.build(target, ReportReason.OFFENSIVE, "", includePrompt = false)

        assertEquals(ReportOutcome.Sent, reporter.send(target, report))
        assertEquals(listOf(url to ReplyReports.json(report)), http.posts)
        val entry = recorded.single()
        assertEquals(REPLY_REPORT_ENTRY, entry.toolName)
        assertEquals("chat-1", entry.conversationId)
        assertEquals(ReplyReports.json(report), entry.argumentsJson)
        assertTrue("reports.example.org" in entry.resultPreview)
    }

    @Test
    fun `offline sends nothing`() = runTest {
        val g = TestGraph(backgroundScope)
        val http = FakeTransport()
        val recorded = mutableListOf<AuditEntry>()
        val reporter = g.reporter(http, online = false, recorded = recorded)
        assertEquals(ReportOutcome.Offline, reporter.send(target, reporter.build(target, ReportReason.OTHER, "", false)))
        assertTrue(http.posts.isEmpty())
        assertTrue(recorded.isEmpty())
    }

    @Test
    fun `a refused or unreachable endpoint fails, records nothing, and a retry can succeed`() = runTest {
        val g = TestGraph(backgroundScope)
        val http = FakeTransport(status = 429)
        val recorded = mutableListOf<AuditEntry>()
        val reporter = g.reporter(http, recorded = recorded)
        val report = reporter.build(target, ReportReason.SEXUAL, "", false)

        assertEquals(ReportOutcome.Failed(429), reporter.send(target, report))
        http.error = IOException("timeout")
        assertEquals(ReportOutcome.Failed(null), reporter.send(target, report))
        assertTrue(recorded.isEmpty())

        http.error = null
        http.status = 204
        assertEquals(ReportOutcome.Sent, reporter.send(target, report))
        assertEquals(1, recorded.size)
    }

    @Test
    fun `a build without a report address never posts`() = runTest {
        val g = TestGraph(backgroundScope)
        val http = FakeTransport()
        val reporter = g.reporter(http, reportUrl = "")
        assertEquals(false, reporter.sendsReports)
        assertEquals(ReportOutcome.NotConfigured, reporter.send(target, reporter.build(target, ReportReason.OTHER, "", false)))
        assertTrue(http.posts.isEmpty())
    }

    @Test
    fun `hiding a reply is kept in settings and can be undone`() = runTest {
        val g = TestGraph(backgroundScope)
        val reporter = g.reporter(FakeTransport())
        reporter.setHidden("chat-1", "reply-1", hidden = true)
        reporter.setHidden("chat-2", "reply-9", hidden = true)
        assertEquals(setOf("chat-1/reply-1", "chat-2/reply-9"), reporter.hidden.first())
        // Kept where settings are kept: a new reporter on the same store sees it.
        assertEquals(listOf("chat-1/reply-1", "chat-2/reply-9"), g.settingsRepository.current().hiddenReplies)

        reporter.setHidden("chat-1", "reply-1", hidden = false)
        assertEquals(setOf("chat-2/reply-9"), reporter.hidden.first())
    }
}
