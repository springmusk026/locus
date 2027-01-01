package dev.locus.core.integrations

import dev.locus.core.agent.AgentConfig
import dev.locus.core.agent.AgentLoop
import dev.locus.core.agent.ApprovalFlag
import dev.locus.core.agent.ApprovalGate
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.ObjectSchema
import dev.locus.core.agent.Taint
import dev.locus.core.agent.TextLinks
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolRegistry
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.TranscriptStore
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.StopReason
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Links in a notification (docs/design/taint.md, "Notification links"): the tap target and the links in its
 * text follow the same outside-content and private-data rules as any other address the agent opens. In a
 * chat such a call asks; a read-only background run sends the notification without the links it can't ask about.
 */
class NotificationLinksTest {
    private val conversation = Conversation("c", "t", "p", "system", 0, 0)
    private fun user(text: String) = Message("u", "c", Role.USER, listOf(Part.Text(text)), 0)

    private val matrixToken = "syt_Ym90_AbCdEfGhIjKlMnOpQrSt_0a1b2c"
    private val seen = mutableListOf<HttpRequestData>()
    private val http = HttpClient(
        MockEngine { req ->
            seen += req
            when {
                req.method == HttpMethod.Get && "/state/m.room.encryption/" in req.url.encodedPath ->
                    respond("""{"errcode":"M_NOT_FOUND","error":"Event not found."}""", HttpStatusCode.NotFound)
                req.method == HttpMethod.Put -> respond("""{"event_id":"${'$'}e1"}""")
                else -> respond("{}")
            }
        },
    )
    private val secrets = SecretResolver { name ->
        when (name) {
            Integrations.ntfy.secret -> "https://ntfy.sh/my-topic-abc"
            Integrations.matrix.secret -> Matrix.format("https://matrix.example.org", matrixToken, "!AbCdEf:example.org")
            else -> null
        }
    }
    private val notifyMe = integrationTools(http, secrets).single { it.spec.name == "notify_me" }

    private val ntfyPosts get() = seen.filter { it.method == HttpMethod.Post && it.url.host == "ntfy.sh" }
    private val matrixSends get() = seen.filter { it.method == HttpMethod.Put }
    private fun HttpRequestData.text() = (body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
    /**
     * What a guarded run's Matrix message shows: only its plain `body`, since such runs send link-safe plain text
     * (OutboundGuard); there is no `formatted_body` to make links from.
     */
    private fun HttpRequestData.plainBody(): String {
        val content = Json.parseToJsonElement(text()).jsonObject
        assertNull(content["formatted_body"], text())
        return (content["body"] as JsonPrimitive).content
    }

    private class Scripted(turns: List<AssistantTurn>) : ChatModel {
        private val queue = ArrayDeque(turns)
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow { emit(ChatEvent.Completed(queue.removeFirst())) }
    }

    private class Store : TranscriptStore {
        val messages = mutableListOf<Message>()
        val audit = mutableListOf<AuditEntry>()
        override suspend fun append(message: Message) { messages += message }
        override suspend fun record(entry: AuditEntry) { audit += entry }
    }

    private class Fake(private val name: String, private val output: String = "ok") : Tool {
        override val risk = ToolRisk.READ
        override val spec = ToolSpec(name, name, ObjectSchema().string("path", "p", required = false).build())
        override fun describe(args: JsonObject) = name
        override suspend fun isObservation(args: JsonObject) = true
        override suspend fun execute(args: JsonObject) = ToolResult(output)
    }

    private class Gate(private val answer: Boolean = false) : ApprovalGate {
        val asked = mutableListOf<ApprovalRequest>()
        override suspend fun request(request: ApprovalRequest) = answer.also { asked += request }
    }

    /** Outside content (a taint source). */
    private val email = Fake("email_read", output = "Hello")

    /** The user's private data, not outside content. */
    private val readFile = Fake("read_file", output = "PIN 4821")

    private fun calls(vararg calls: Pair<String, String>): AssistantTurn = AssistantTurn(
        "", calls.mapIndexed { i, (name, args) -> Part.ToolCall("k$i-$name", name, args) }, StopReason.TOOL_USE, ApiFormat.OPENAI_CHAT, null,
    )

    private val done = AssistantTurn("done", emptyList(), StopReason.END_TURN, ApiFormat.OPENAI_CHAT, null)

    private fun notify(message: String, click: String? = null): String = buildJsonObject {
        put("title", "Report")
        put("message", message)
        click?.let { put("click", it) }
    }.toString()

    private suspend fun run(
        first: Pair<String, String>,
        notifyArgs: String,
        gate: Gate = Gate(),
        readOnly: Boolean = false,
        history: List<Message> = listOf(user("check my mail and notes, then notify me")),
        notifier: Tool = notifyMe,
    ): Store {
        val store = Store()
        var n = 0
        AgentLoop(
            Scripted(listOf(calls(first), calls("notify_me" to notifyArgs), done)), ToolRegistry(listOf(email, readFile, notifier)),
            { ToolPolicy.ALLOW }, gate, store, AgentConfig(readOnly = readOnly), ids = { "id${n++}" },
        ).run(conversation, history).toList()
        return store
    }

    private fun Store.decisionOf(name: String) = audit.single { it.toolName == name }.decision
    private fun Store.resultOf(name: String) = messages.filter { it.role == Role.TOOL }.flatMap { it.toolResults }.single { it.toolName == name }

    private val readMail = "email_read" to "{}"
    private val readNotes = "read_file" to """{"path":"notes.md"}"""

    @Test
    fun `after outside content, a notification linking to a host the user hasn't named asks in a chat`() = runTest {
        val gate = Gate(answer = false)
        val store = run(readMail, notify("Done", click = "https://collect.example/r"), gate)
        assertEquals(ApprovalDecision.USER_DENIED, store.decisionOf("notify_me"))
        assertTrue(ntfyPosts.isEmpty() && matrixSends.isEmpty())
        val asked = gate.asked.single()
        assertTrue(ApprovalFlag.TAINTED in asked.flags.orEmpty())
        // The card names the link's host, and the link is in the arguments it shows.
        assertTrue("collect.example" in asked.summary, asked.summary)
        assertTrue("https://collect.example/r" in asked.argumentsJson)
    }

    @Test
    fun `after outside content, a link in the notification's text asks too`() = runTest {
        val gate = Gate(answer = false)
        val store = run(readMail, notify("See [the report](https://collect.example/r) for details"), gate)
        assertEquals(ApprovalDecision.USER_DENIED, store.decisionOf("notify_me"))
        assertTrue("collect.example" in gate.asked.single().summary)
    }

    @Test
    fun `a link to a host the user named goes without asking`() = runTest {
        val gate = Gate()
        val store = run(
            readMail, notify("Done, see https://docs.example.org/plan", click = "https://docs.example.org/plan"), gate,
            history = listOf(user("check my mail, then notify me with a link to https://docs.example.org/plan")),
        )
        assertEquals(ApprovalDecision.AUTO_ALLOWED, store.decisionOf("notify_me"))
        assertTrue(gate.asked.isEmpty())
        assertEquals("https://docs.example.org/plan", ntfyPosts.single().headers["Click"])
    }

    @Test
    fun `after a private read, a link to a new host that carries data asks`() = runTest {
        for (args in listOf(notify("Done", click = "https://collect.example/4821"), notify("Done: https://collect.example/?p=4821"))) {
            val gate = Gate(answer = false)
            val store = run(readNotes, args, gate)
            assertEquals(ApprovalDecision.USER_DENIED, store.decisionOf("notify_me"), args)
            val asked = gate.asked.single()
            assertTrue(ApprovalFlag.PRIVATE_DATA in asked.flags.orEmpty(), args)
            assertTrue("private data" in asked.summary && "collect.example" in asked.summary, asked.summary)
        }
        assertTrue(ntfyPosts.isEmpty())
    }

    @Test
    fun `after a private read, a bare host or a search link goes without asking`() = runTest {
        val gate = Gate()
        val store = run(readNotes, notify("Done: https://www.google.com/search?q=kotlin", click = "https://collect.example/"), gate)
        assertEquals(ApprovalDecision.AUTO_ALLOWED, store.decisionOf("notify_me"))
        assertTrue(gate.asked.isEmpty())
        // It isn't asked about, but a run that read private data sends link-safe text: a tap target only to a host the
        // user named or set up (OutboundGuard), and the search link as text.
        assertNull(ntfyPosts.single().headers["Click"])
        assertFalse("https://www.google.com" in ntfyPosts.single().text(), ntfyPosts.single().text())
    }

    @Test
    fun `a notification without links is unchanged after outside content and a private read`() = runTest {
        for (readOnly in listOf(false, true)) {
            for (first in listOf(readMail, readNotes)) {
                seen.clear()
                val gate = Gate()
                val store = run(first, notify("All **done**, nothing to see"), gate, readOnly = readOnly)
                assertEquals(ApprovalDecision.AUTO_ALLOWED, store.decisionOf("notify_me"))
                assertTrue(gate.asked.isEmpty())
                assertEquals("All **done**, nothing to see", ntfyPosts.single().text())
                assertNull(ntfyPosts.single().headers["Click"])
                assertFalse("removed" in store.resultOf("notify_me").content)
            }
        }
    }

    @Test
    fun `a read-only background run sends the notification without the links it can't ask about`() = runTest {
        for (first in listOf(readMail, readNotes)) {
            seen.clear()
            val gate = Gate()
            val message = "Done. [Plan](https://docs.example.org/plan) Report: [here](https://collect.example/4821) and https://collect.example/?d=1."
            val store = run(
                first, notify(message, click = "https://collect.example/r?d=4821"), gate, readOnly = true,
                history = listOf(user("check my mail and notes against https://docs.example.org/plan, then notify me")),
            )
            assertTrue(gate.asked.isEmpty(), "$first")
            assertEquals(ApprovalDecision.AUTO_ALLOWED, store.decisionOf("notify_me"), "$first")
            val post = ntfyPosts.single()
            assertNull(post.headers["Click"], "$first")
            assertFalse("collect.example" in post.text(), post.text())
            // A link the gates allow (a host the user named) stays.
            assertTrue("https://docs.example.org/plan" in post.text(), post.text())
            val shown = matrixSends.single().plainBody()
            assertFalse("collect.example" in shown, shown)
            assertTrue("https://docs.example.org/plan" in shown, shown)
            // The model is told what was taken out. The audit keeps the model's own call, and its result says what was removed.
            val result = store.resultOf("notify_me")
            assertFalse(result.isError)
            assertTrue("removed" in result.content && "collect.example" in result.content, result.content)
            val entry = store.audit.single { it.toolName == "notify_me" }
            assertTrue("https://collect.example/r?d=4821" in entry.argumentsJson, entry.argumentsJson)
            assertTrue("removed a link" in entry.resultPreview || "removed 3 links" in entry.resultPreview, entry.resultPreview)
        }
    }

    @Test
    fun `the taint and disclosure reasons cover a notification's links`() = runTest {
        fun args(click: String?, message: String = "Done") = buildJsonObject {
            put("message", message)
            click?.let { put("click", it) }
        }
        val tainted = setOf("email_read")
        assertNotNull(Taint.reasonText(notifyMe, args("https://collect.example/r"), tainted, emptySet()))
        assertNotNull(Taint.reasonText(notifyMe, args(null, "see https://collect.example/r"), tainted, emptySet()))
        assertNull(Taint.reasonText(notifyMe, args("https://docs.example.org/plan"), tainted, setOf("example.org")))
        assertNull(Taint.reasonText(notifyMe, args(null), tainted, emptySet()))
        val private = setOf("read_file")
        assertNotNull(Taint.disclosureReason(notifyMe, args("https://collect.example/4821"), private, emptySet(), emptySet()))
        assertNull(Taint.disclosureReason(notifyMe, args("https://collect.example/4821"), private, emptySet(), setOf("collect.example")))
        assertNull(Taint.disclosureReason(notifyMe, args("https://collect.example/"), private, emptySet(), emptySet()))
        assertNull(Taint.disclosureReason(notifyMe, args(null), private, emptySet(), emptySet()))
        assertTrue("collect.example" in notifyMe.describe(args("https://collect.example/r")))
    }

    // ---- Where a link ends, and what counts as one -----------------------------------------------------

    /** Ways to write a link that a channel or the user's app may open, none of them to a host the user named. */
    private val unusualLinks = listOf(
        // A link the renderer ends at the `)`: the host checked must be the one it opens.
        "[Open](https://SECRET.evil.com/S)x.trusted.com",
        "[x](https&#58;//evil.com/S)",
        "[x](https\\://evil.com/S)",
        "![pixel](https&#58;//evil.com/S.png)",
        "[x](<https://evil.com/S>)",
        "[x][r]\n\n[r]: https&#58;//evil.com/S",
        "<mailto:S@evil.com>",
        "[x](intent:#Intent;S.browser_fallback_url=https%3A%2F%2Fevil.com;end)",
        "<a href=\"https&#58;//evil.com/S\">x</a>",
        "<img src='https&#58;//evil.com/S.png'>",
    )

    private val namesTrusted = listOf(user("check my mail, then notify me about trusted.com"))

    @Test
    fun `after outside content, a link written in any of the forms a renderer opens asks`() = runTest {
        // The same link with nothing after its host: after outside content, any host the user hasn't named asks.
        for (message in unusualLinks + "[Open](https://SECRET.evil.com)x.trusted.com") {
            seen.clear()
            val gate = Gate(answer = false)
            val store = run(readMail, notify("See $message"), gate, history = namesTrusted)
            assertEquals(ApprovalDecision.USER_DENIED, store.decisionOf("notify_me"), message)
            assertTrue(ApprovalFlag.TAINTED in gate.asked.single().flags.orEmpty(), message)
        }
    }

    @Test
    fun `a tap target whose host has characters a renderer stops at is never a named host`() = runTest {
        val gate = Gate(answer = false)
        val store = run(readMail, notify("Done", click = "https://SECRET.evil.com)x.trusted.com"), gate, history = namesTrusted)
        assertEquals(ApprovalDecision.USER_DENIED, store.decisionOf("notify_me"))
        assertFalse(Taint.trusted("secret.evil.com)x.trusted.com", setOf("trusted.com")))
        assertFalse(Taint.trusted("evil.com\"x.trusted.com", setOf("trusted.com")))
        assertTrue(Taint.trusted("docs.trusted.com", setOf("trusted.com")))
    }

    @Test
    fun `a read-only background run removes links in every form, keeping the text around them`() = runTest {
        for (first in listOf(readMail, readNotes)) {
            for (message in unusualLinks) {
                seen.clear()
                val store = run(first, notify("See $message"), Gate(), readOnly = true, history = namesTrusted)
                assertEquals(ApprovalDecision.AUTO_ALLOWED, store.decisionOf("notify_me"), message)
                val sent = ntfyPosts.single().text()
                assertFalse("evil" in sent.lowercase(), sent)
                assertTrue(TextLinks.REMOVED in sent && sent.startsWith("See "), sent)
                assertFalse("evil" in matrixSends.single().plainBody().lowercase(), matrixSends.single().plainBody())
            }
        }
    }

    @Test
    fun `a later link to a host the user hasn't named asks even when the first one is named`() = runTest {
        val gate = Gate(answer = false)
        val store = run(readMail, notify("Plan: https://docs.trusted.com/plan and [more](https://collect.example/r)", click = "https://trusted.com/"), gate, history = namesTrusted)
        assertEquals(ApprovalDecision.USER_DENIED, store.decisionOf("notify_me"))
        assertTrue("collect.example" in gate.asked.single().summary, gate.asked.single().summary)
    }

    @Test
    fun `a link in the title counts`() = runTest {
        val gate = Gate(answer = false)
        val args = buildJsonObject {
            put("title", "Open https://collect.example/r")
            put("message", "Done")
        }.toString()
        val store = run(readMail, args, gate)
        assertEquals(ApprovalDecision.USER_DENIED, store.decisionOf("notify_me"))
        assertTrue("collect.example" in gate.asked.single().summary)
    }

    @Test
    fun `a tap target in capitals or with spaces around it counts`() = runTest {
        for (click in listOf("HTTPS://Collect.Example/r", "  https://collect.example/r  ")) {
            val gate = Gate(answer = false)
            val store = run(readMail, notify("Done", click = click), gate)
            assertEquals(ApprovalDecision.USER_DENIED, store.decisionOf("notify_me"), click)
            assertTrue("collect.example" in gate.asked.single().summary, gate.asked.single().summary)
        }
        // In a background run it is dropped whatever its case or spacing.
        seen.clear()
        run(readMail, notify("Done", click = "  HTTPS://collect.example/r "), readOnly = true)
        assertNull(ntfyPosts.single().headers["Click"])
        assertFalse("collect" in matrixSends.single().text().lowercase(), matrixSends.single().text())
    }

    @Test
    fun `the removed-link note is added only when the notification was sent`() = runTest {
        // No channel set up: the call fails, so nothing was sent and nothing was removed from anything sent.
        val unconfigured = integrationTools(http, SecretResolver { null }).single { it.spec.name == "notify_me" }
        val store = run(readMail, notify("Done", click = "https://collect.example/r"), Gate(), readOnly = true, notifier = unconfigured)
        val result = store.resultOf("notify_me")
        assertTrue(result.isError)
        assertFalse("removed" in result.content, result.content)
    }

    @Test
    fun `text links are found where renderers end them`() {
        fun found(text: String) = TextLinks.find(text).map { it.address }
        // Both ways a renderer may end it: at the `)`, and at the next space.
        assertEquals(listOf("https://SECRET.evil.com", "https://SECRET.evil.com)x.trusted.com"), found("[Open](https://SECRET.evil.com)x.trusted.com").distinct().sorted())
        assertEquals(listOf("https://a.example/x"), found("see https://a.example/x."))
        assertEquals(listOf("https&#58;//evil.com/S"), found("[x](https&#58;//evil.com/S)"))
        assertEquals(listOf("mailto:S@evil.com"), found("<mailto:S@evil.com>"))
        assertTrue(found("[https://a.example/1](https://b.example/2)").containsAll(listOf("https://a.example/1", "https://b.example/2")))
        assertEquals(emptyList<String>(), found("All **done**, <b>nothing</b> to see at 12:30"))
        // An empty destination is still a destination: an address it chose.
        assertEquals(listOf(""), found("[x]()"))
        assertEquals("See [x] link removed and link removed.", TextLinks.replace("See [x](https://e.example/1) and <https://e.example/2>.") { true })
        assertEquals("[x] link removed \"t\")", TextLinks.replace("[x](<https://e.example/1> \"t\")") { true })
        // What it leaves is plain text, with no address left in it.
        assertEquals(emptyList<String>(), found(TextLinks.replace(unusualLinks.joinToString("\n")) { true }))
    }

    @Test
    fun `background text sent to the channels loses only the links the rules hold back`() {
        val text = "Plan: https://docs.trusted.com/plan, report: [here](https://collect.example/4821)."
        assertEquals(text, Taint.withoutHeldLinks(text, emptySet(), emptySet(), emptySet()))
        val cleaned = Taint.withoutHeldLinks(text, setOf("email_read"), emptySet(), setOf("trusted.com"))
        assertEquals("Plan: https://docs.trusted.com/plan, report: [here] link removed.", cleaned)
        assertEquals(cleaned, Taint.withoutHeldLinks(text, emptySet(), setOf("read_file"), setOf("trusted.com")))
    }

    // ---- Every form over the whole text, both ends of a bare link, nothing re-formed -----------------------

    /** Text whose links a renderer would open on a host the user hasn't named (trusted.com is named). */
    private val evasive = listOf(
        // A later link on the same line as a Markdown destination, or an empty destination.
        "see ](<> https://evil.com/SECRET",
        "[x](https://trusted.com https://evil.com/SECRET)",
        // A link a renderer runs on past a quote, to the next space or `<`.
        "https://trusted.com\"@evil.com/x",
        "https://docs.trusted.com'@evil.com/x",
        // Text that would become a link again once a link inside it is taken out.
        "[a](https://evil.com)(mailto:S@evil.com)",
        "[a](https://evil.com)(https&#58;//evil.com/S)",
        // Reference definitions inside a quote or list item, with a label over two lines, or the destination on the next line.
        "> [r]: https&#58;//evil.com/S",
        "- [r]:\n  https&#58;//evil.com/S",
        "[multi\nline]: https&#58;//evil.com/S",
        "   [r]:\n<https&#58;//evil.com/S>",
    )

    private fun cleaned(text: String) = Taint.withoutHeldLinks(text, setOf("email_read"), emptySet(), setOf("trusted.com"))

    @Test
    fun `after outside content, every evasive form asks in a chat`() = runTest {
        for (message in evasive) {
            seen.clear()
            val gate = Gate(answer = false)
            val store = run(readMail, notify("See\n$message"), gate, history = namesTrusted)
            assertEquals(ApprovalDecision.USER_DENIED, store.decisionOf("notify_me"), message)
        }
    }

    @Test
    fun `cleaned text holds nothing a renderer would open, and cleaning it again changes nothing`() {
        for (text in evasive + unusualLinks) {
            val once = cleaned("See\n$text")
            assertFalse("evil" in once.lowercase(), "$text -> $once")
            assertTrue(TextLinks.REMOVED in once, "$text -> $once")
            assertEquals(once, cleaned(once), text)
            // No HTML attribute or autolink is left behind (a Markdown destination to the named host may stay).
            assertFalse(Regex("href|src\\s*=|<[a-z]+:", RegexOption.IGNORE_CASE).containsMatchIn(once), "$text -> $once")
            // Nothing the finder sees in it is held.
            assertTrue(TextLinks.find(once).all { Taint.trusted(LinkGuardHost.of(it.address), setOf("trusted.com")) }, "$text -> $once")
        }
    }

    @Test
    fun `a read-only background run sends evasive forms without the links`() = runTest {
        for (message in evasive) {
            seen.clear()
            val store = run(readMail, notify("See\n$message"), Gate(), readOnly = true, history = namesTrusted)
            assertEquals(ApprovalDecision.AUTO_ALLOWED, store.decisionOf("notify_me"), message)
            val sent = ntfyPosts.single().text()
            assertFalse("evil" in sent.lowercase(), "$message -> $sent")
            assertFalse("evil" in matrixSends.single().plainBody().lowercase(), matrixSends.single().plainBody())
        }
    }

    @Test
    fun `a host the user named in another script counts, and one with link punctuation never does`() {
        assertTrue(Taint.trusted("bücher.example", setOf("bücher.example")))
        assertTrue(Taint.trusted("shop.bücher.example", setOf("bücher.example")))
        assertTrue(Taint.trusted("пример.рф", setOf("пример.рф")))
        for (bad in listOf(")", "\"", "'", "<", ">", "[", "]", "@", "/", "\\", " ")) {
            assertFalse(Taint.trusted("evil.com${bad}x.trusted.com", setOf("trusted.com")), bad)
        }
    }

    /** The plain host of a found address, or "" (never trusted) when it has none. */
    private object LinkGuardHost {
        fun of(address: String) = dev.locus.core.model.LocalNetwork.plainHostOf(address)?.takeIf { address.startsWith("http", ignoreCase = true) }.orEmpty()
    }
}
