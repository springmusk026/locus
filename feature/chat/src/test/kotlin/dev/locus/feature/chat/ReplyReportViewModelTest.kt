package dev.locus.feature.chat

import dev.locus.core.data.report.ReplyReporter
import dev.locus.core.data.report.ReplyReports
import dev.locus.core.data.report.ReportReason
import dev.locus.core.data.report.ReportTarget
import dev.locus.core.data.report.ReportTransport
import dev.locus.core.data.store.StoreBuild
import dev.locus.core.model.AuditEntry
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The report sheet's states over a fake HTTP layer: the preview, sending, sent, failed, offline, and Hide. */
class ReplyReportViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()
    private val target = ReportTarget("chat-1", "reply-1", "a bad reply", "what I asked", "gpt-5.2")

    private class Http : ReportTransport {
        var answer: CompletableDeferred<Int> = CompletableDeferred(200)
        val bodies = mutableListOf<String>()
        override suspend fun post(url: String, json: String): Int {
            bodies += json
            return answer.await()
        }
    }

    private fun TestGraph.vm(http: ReportTransport, online: () -> Boolean = { true }, url: String = "https://r.example.org/report.php", recorded: MutableList<AuditEntry> = mutableListOf()) =
        host.add(ReplyReportViewModel(ReplyReporter(StoreBuild(reportUrl = url), "0.3.0", settingsRepository, http, online, { recorded += it })))

    private suspend fun settle(done: () -> Boolean) = withContext(Dispatchers.Default) { withTimeout(10_000) { while (!done()) delay(5) } }

    @Test
    fun `the preview is the exact body, and the prompt joins only when turned on`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            val vm = g.vm(Http())
            vm.open(target)
            assertNull(vm.sheet.value!!.preview)
            assertFalse(vm.sheet.value!!.canSend)

            vm.actions.pick(ReportReason.HARASSMENT)
            val preview = vm.sheet.value!!.preview!!
            assertEquals(ReplyReports.json(vm.sheet.value!!.report!!), preview)
            assertFalse("what I asked" in preview)
            assertFalse("chat-1" in preview)

            vm.actions.includePrompt(true)
            assertTrue("what I asked" in vm.sheet.value!!.preview!!)
            vm.actions.note("rude")
            assertTrue("\"note\": \"rude\"" in vm.sheet.value!!.preview!!)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `sending shows Sending, then Sent, and posts the previewed body`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            val http = Http().apply { answer = CompletableDeferred() }
            val recorded = mutableListOf<AuditEntry>()
            val vm = g.vm(http, recorded = recorded)
            vm.open(target)
            vm.actions.pick(ReportReason.OFFENSIVE)
            val preview = vm.sheet.value!!.preview!!
            vm.actions.send()
            assertEquals(ReportSend.Sending, vm.sheet.value!!.send)
            // While sending, the choices are locked.
            vm.actions.pick(ReportReason.OTHER)
            assertEquals(ReportReason.OFFENSIVE, vm.sheet.value!!.reason)

            http.answer.complete(200)
            settle { vm.sheet.value!!.send == ReportSend.Sent }
            assertEquals(listOf(preview), http.bodies)
            assertEquals(1, recorded.size)
            assertFalse(vm.sheet.value!!.canSend)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a refused report fails with its status, and Try again can send it`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            val http = Http().apply { answer = CompletableDeferred(503) }
            val vm = g.vm(http)
            vm.open(target)
            vm.actions.pick(ReportReason.VIOLENT)
            vm.actions.send()
            settle { vm.sheet.value!!.send == ReportSend.Failed }
            assertEquals(503, vm.sheet.value!!.failedStatus)
            assertTrue(vm.sheet.value!!.canSend)

            http.answer = CompletableDeferred(200)
            vm.actions.send()
            settle { vm.sheet.value!!.send == ReportSend.Sent }
        } finally {
            host.clear()
        }
    }

    @Test
    fun `offline sends nothing and says so`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            val http = Http()
            var online = false
            val vm = g.vm(http, online = { online })
            vm.open(target)
            vm.actions.pick(ReportReason.SEXUAL)
            vm.actions.send()
            settle { vm.sheet.value!!.send == ReportSend.Offline }
            assertTrue(http.bodies.isEmpty())
            online = true
            vm.actions.send()
            settle { vm.sheet.value!!.send == ReportSend.Sent }
        } finally {
            host.clear()
        }
    }

    @Test
    fun `hide is kept, shown in the sheet, and undone from the chat`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            val vm = g.vm(Http(), url = "")
            backgroundScope.launch { vm.hidden.collect {} }
            vm.open(target)
            assertFalse(vm.sheet.value!!.sendsReports)
            vm.actions.hide(true)
            assertTrue(vm.sheet.value!!.hidden)
            settle { "chat-1/reply-1" in vm.hidden.value }
            assertEquals(listOf("chat-1/reply-1"), g.settingsRepository.current().hiddenReplies)

            // A new screen sees it hidden.
            val again = g.vm(Http(), url = "")
            backgroundScope.launch { again.hidden.collect {} }
            settle { "chat-1/reply-1" in again.hidden.value }
            again.open(target)
            assertTrue(again.sheet.value!!.hidden)

            again.show("chat-1", "reply-1")
            settle { again.hidden.value.isEmpty() }
            vm.actions.close()
            assertNull(vm.sheet.value)
            assertNotNull(again.sheet.value)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `the prompt a report can include is the user's message before the reply`() {
        val items = listOf(
            ChatItem.User("u1", "first"),
            ChatItem.Assistant("a1", "one"),
            ChatItem.User("u2", "second"),
            ChatItem.Assistant("a2", "two"),
        )
        assertEquals("first", promptBefore(items, "a1"))
        assertEquals("second", promptBefore(items, "a2"))
        assertNull(promptBefore(items, "missing"))
        val ran = ChatItem.User("u3", "Run anyway: git push", ranAnyway = "git push")
        assertNull(promptBefore(items + ran + ChatItem.Assistant("a3", "three"), "a3"), "the agent's words")
        assertNull(promptBefore(listOf(ChatItem.Assistant("a0", "hi")), "a0"))
    }

    @Test
    fun `a reply without a saved model is reported as unknown, never as the chat's current model`() {
        assertEquals("gpt-5.2", reportedModel("gpt-5.2"))
        assertEquals("unknown", reportedModel(null))
        assertEquals("unknown", reportedModel("  "))
    }
}
