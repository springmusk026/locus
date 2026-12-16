package dev.locus.core.data.acp

import dev.locus.core.data.acp.FakeAcpAgent.Companion.params
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** ACP elicitation (protocol/v1/elicitation): parsing the agent's question, checking answers, and the round trip. */
class ElicitationTest {
    private fun json(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject

    /** The form Claude's adapter sends for AskUserQuestion: a titled single choice and an optional custom answer. */
    private val claudeForm = json(
        """
        {"sessionId":"s1","mode":"form","message":"Which database?",
         "requestedSchema":{"type":"object","properties":{
           "question_0":{"type":"string","title":"Database","oneOf":[
             {"const":"pg","title":"PostgreSQL","description":"Relational"},
             {"const":"sqlite","title":"SQLite"}]},
           "question_0_custom":{"type":"string","title":"Other","maxLength":200}}}}
        """,
    )

    @Test
    fun `a form's fields are read by kind, with their limits and defaults`() {
        val request = AcpElicitation.parse(
            json(
                """
                {"sessionId":"s1","toolCallId":"t1","mode":"form","message":"Set up the project",
                 "requestedSchema":{"type":"object","title":"Setup","required":["name","port","agree","tags"],"properties":{
                   "name":{"type":"string","minLength":2,"maxLength":10,"default":"app"},
                   "email":{"type":"string","format":"email"},
                   "plan":{"type":"string","enum":["free","pro"],"default":"pro"},
                   "port":{"type":"integer","minimum":1,"maximum":65535},
                   "ratio":{"type":"number","default":0.5},
                   "agree":{"type":"boolean"},
                   "tags":{"type":"array","items":{"type":"string","enum":["a","b","c"]},"minItems":1,"maxItems":2,"default":["a"]},
                   "color":{"type":"object"}}}}
                """,
            ),
            form = true, url = true,
        )!!
        assertEquals(AcpElicitation.Mode.FORM, request.mode)
        assertEquals("t1", request.toolCallId)
        assertEquals("Setup", request.title)
        assertEquals(listOf("name", "email", "plan", "port", "ratio", "agree", "tags"), request.fields.map { it.name })
        val name = assertIs<AcpElicitField.Text>(request.fields[0])
        assertEquals(2, name.minLength)
        assertEquals(10, name.maxLength)
        assertTrue(name.required)
        assertEquals("email", assertIs<AcpElicitField.Text>(request.fields[1]).format)
        assertEquals(listOf("free", "pro"), assertIs<AcpElicitField.Choice>(request.fields[2]).options.map { it.value })
        val port = assertIs<AcpElicitField.Number>(request.fields[3])
        assertTrue(port.integer)
        assertEquals(65535.0, port.maximum)
        assertIs<AcpElicitField.Bool>(request.fields[5])
        val tags = assertIs<AcpElicitField.Multi>(request.fields[6])
        assertEquals(2, tags.maxItems)
        // An unknown type that isn't required is left out; the form can still be answered.
        assertTrue(request.answerable)
        assertEquals(
            mapOf("name" to AcpElicitValue.Text("app"), "plan" to AcpElicitValue.Text("pro"), "ratio" to AcpElicitValue.Number(0.5), "tags" to AcpElicitValue.Many(listOf("a"))),
            request.defaults(),
        )
    }

    @Test
    fun `Claude's AskUserQuestion form is a titled choice and an optional answer`() {
        val request = AcpElicitation.parse(claudeForm, form = true, url = true)!!
        val choice = assertIs<AcpElicitField.Choice>(request.fields[0])
        assertEquals(listOf("PostgreSQL", "SQLite"), choice.options.map { it.title })
        assertEquals("Relational", choice.options[0].description)
        assertFalse(choice.required)
        assertEquals("Other", assertIs<AcpElicitField.Text>(request.fields[1]).label)
    }

    @Test
    fun `a required field of an unknown type can't be shown, so the form can only be declined`() {
        val request = AcpElicitation.parse(
            json("""{"sessionId":"s1","mode":"form","message":"?","requestedSchema":{"type":"object","required":["x"],"properties":{"x":{"type":"object"}}}}"""),
            form = true, url = true,
        )!!
        assertFalse(request.answerable)
        assertEquals(listOf("x"), request.unsupported)
    }

    @Test
    fun `a malformed request or a mode Locus didn't advertise is refused`() {
        // No session or request id.
        assertNull(AcpElicitation.parse(json("""{"mode":"form","message":"?","requestedSchema":{"type":"object","properties":{}}}"""), form = true, url = true))
        // Form without a schema, URL without its URL or id, an unknown mode.
        assertNull(AcpElicitation.parse(json("""{"sessionId":"s1","mode":"form","message":"?"}"""), form = true, url = true))
        assertNull(AcpElicitation.parse(json("""{"sessionId":"s1","mode":"url","message":"?","elicitationId":"e1"}"""), form = true, url = true))
        assertNull(AcpElicitation.parse(json("""{"sessionId":"s1","mode":"url","message":"?","url":"https://a.example"}"""), form = true, url = true))
        assertNull(AcpElicitation.parse(json("""{"sessionId":"s1","mode":"voice","message":"?"}"""), form = true, url = true))
        // Not advertised.
        assertNull(AcpElicitation.parse(claudeForm, form = false, url = true))
        assertNull(AcpElicitation.parse(json("""{"sessionId":"s1","mode":"url","message":"?","url":"https://a.example","elicitationId":"e1"}"""), form = true, url = false))
        // A request-scoped question (before a session exists) is fine.
        assertEquals("7", AcpElicitation.parse(json("""{"requestId":7,"mode":"url","message":"Sign in","url":"https://a.example/x","elicitationId":"e1"}"""), form = true, url = true)?.requestId)
    }

    @Test
    fun `answers are checked against the schema before they can go`() {
        val text = AcpElicitField.Text("t", required = true, minLength = 2, maxLength = 4, pattern = "^[a-z]+$")
        assertEquals(AcpElicitProblem.REQUIRED, text.problem(null))
        assertEquals(AcpElicitProblem.TOO_SHORT, text.problem(AcpElicitValue.Text("a")))
        assertEquals(AcpElicitProblem.TOO_LONG, text.problem(AcpElicitValue.Text("abcde")))
        assertEquals(AcpElicitProblem.PATTERN, text.problem(AcpElicitValue.Text("AB")))
        assertNull(text.problem(AcpElicitValue.Text("abc")))
        assertEquals(AcpElicitProblem.EMAIL, AcpElicitField.Text("e", format = "email").problem(AcpElicitValue.Text("nope")))
        assertNull(AcpElicitField.Text("e", format = "email").problem(AcpElicitValue.Text("a@b.example")))
        assertEquals(AcpElicitProblem.DATE, AcpElicitField.Text("d", format = "date").problem(AcpElicitValue.Text("12/01/2026")))
        assertNull(AcpElicitField.Text("d", format = "date-time").problem(AcpElicitValue.Text("2026-12-16T10:00:00Z")))
        // Optional and empty: fine.
        assertNull(AcpElicitField.Text("o").problem(AcpElicitValue.Text("")))

        val port = AcpElicitField.Number("p", integer = true, minimum = 1.0, maximum = 10.0)
        assertEquals(AcpElicitProblem.NOT_AN_INTEGER, port.problem(AcpElicitValue.Number(1.5)))
        assertEquals(AcpElicitProblem.NOT_A_NUMBER, port.problem(AcpElicitValue.Text("ten")))
        assertEquals(AcpElicitProblem.TOO_LARGE, port.problem(AcpElicitValue.Integer(11)))
        assertEquals(AcpElicitProblem.TOO_SMALL, port.problem(AcpElicitValue.Integer(0)))
        assertNull(port.problem(AcpElicitValue.Integer(5)))

        val choice = AcpElicitField.Choice("c", options = listOf(AcpElicitOption("a", "A")))
        assertEquals(AcpElicitProblem.NOT_AN_OPTION, choice.problem(AcpElicitValue.Text("b")))
        val multi = AcpElicitField.Multi("m", options = listOf(AcpElicitOption("a", "A"), AcpElicitOption("b", "B")), minItems = 1, maxItems = 1)
        assertEquals(AcpElicitProblem.TOO_MANY, multi.problem(AcpElicitValue.Many(listOf("a", "b"))))
        assertEquals(AcpElicitProblem.NOT_AN_OPTION, multi.problem(AcpElicitValue.Many(listOf("z"))))
        assertEquals(AcpElicitProblem.REQUIRED, AcpElicitField.Bool("b", required = true).problem(null))
    }

    @Test
    fun `answers go out as accept with content, decline or cancel`() {
        val accept = AcpElicitAnswer.Accept(mapOf("n" to AcpElicitValue.Integer(3), "ok" to AcpElicitValue.Bool(true), "tags" to AcpElicitValue.Many(listOf("a"))))
        assertEquals("""{"action":"accept","content":{"n":3,"ok":true,"tags":["a"]}}""", accept.toJson().toString())
        assertEquals("""{"action":"accept"}""", AcpElicitAnswer.Accept().toJson().toString())
        assertEquals("""{"action":"decline"}""", AcpElicitAnswer.Decline.toJson().toString())
        assertEquals("""{"action":"cancel"}""", AcpElicitAnswer.Cancel.toJson().toString())
    }

    @Test
    fun `a link's host is shown, and a look-alike or plain http one is flagged`() {
        fun link(url: String) = AcpElicitation(AcpElicitation.Mode.URL, "Sign in", sessionId = "s1", url = url, elicitationId = "e1")
        assertEquals("github.com", link("https://github.com/login/device").host)
        assertFalse(link("https://github.com/login/device").suspicious)
        assertTrue(link("https://xn--gthub-cta.com/login").suspicious)
        assertTrue(link("http://github.com/login").suspicious)
        assertTrue(link("https://192.168.1.4/login").suspicious)
    }

    // The round trip through a chat's session.

    private fun TestScope.session(agents: MutableList<FakeAcpAgent>, configure: (FakeAcpAgent) -> Unit): ExternalAgentSession = ExternalAgentSession(
        chatId = "c1",
        spec = AgentCatalog.legacy.first { it.id == "gemini" },
        where = ExternalWhere.Phone("projects/app"),
        initial = ExternalTranscript(),
        sessionId = null,
        launcher = ExternalLauncher { _, _, scope: CoroutineScope -> FakeAcpAgent(scope).also { configure(it); agents += it } },
        store = object : ExternalChatStore {
            override suspend fun saveTranscript(chatId: String, transcript: ExternalTranscript) = Unit
            override suspend fun saveSession(chatId: String, sessionId: String?) = Unit
        },
        files = null,
        parent = backgroundScope,
        onBusy = {},
        persistDelayMs = 10,
    )

    @Test
    fun `Locus says it can ask both kinds of question, and the agent's form is answered in the chat`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val reply = CompletableDeferred<JsonObject>()
        val s = session(agents) { a ->
            a.on["session/prompt"] = {
                reply.complete(call(100, "elicitation/create", claudeForm))
                buildJsonObject { put("stopReason", "end_turn") }
            }
        }
        s.send("Set it up")
        val question = s.state.first { it.questions.isNotEmpty() }.questions.single()
        assertTrue(question.waiting)
        assertEquals("Which database?", question.request.message)
        val capabilities = agents.single().sent("initialize").single().params()["clientCapabilities"]!!.jsonObject
        assertEquals("""{"form":{},"url":{}}""", capabilities["elicitation"].toString())

        assertTrue(s.answerQuestion(question.id, AcpElicitAnswer.Accept(mapOf("question_0" to AcpElicitValue.Text("pg")))))
        val result = reply.await()["result"]!!.jsonObject
        assertEquals("accept", (result["action"] as JsonPrimitive).content)
        assertEquals("pg", (result["content"]!!.jsonObject["question_0"] as JsonPrimitive).content)
        s.state.first { it.questions.isEmpty() }
        // Answered once: a second answer (a notification's, say) finds nothing.
        assertFalse(s.answerQuestion(question.id, AcpElicitAnswer.Decline))
    }

    @Test
    fun `a question is declined, and Stop answers a waiting one with cancel`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val replies = Channelled()
        val s = session(agents) { a ->
            a.on["session/prompt"] = {
                replies.first.complete(call(100, "elicitation/create", claudeForm))
                replies.second.complete(call(101, "elicitation/create", claudeForm))
                buildJsonObject { put("stopReason", "end_turn") }
            }
        }
        s.send("Go")
        val first = s.state.first { it.questions.isNotEmpty() }.questions.single()
        s.answerQuestion(first.id, AcpElicitAnswer.Decline)
        assertEquals("decline", (replies.first.await()["result"]!!.jsonObject["action"] as JsonPrimitive).content)
        val second = s.state.first { q -> q.questions.any { it.id != first.id } }.questions.single()
        assertTrue(second.waiting)
        s.stop()
        assertEquals("cancel", (replies.second.await()["result"]!!.jsonObject["action"] as JsonPrimitive).content)
        s.state.first { it.questions.isEmpty() }
    }

    @Test
    fun `an opened link stays until the agent says it's done`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val reply = CompletableDeferred<JsonObject>()
        val done = CompletableDeferred<Unit>()
        val s = session(agents) { a ->
            a.on["session/prompt"] = {
                reply.complete(call(100, "elicitation/create", json("""{"sessionId":"s1","mode":"url","message":"Sign in to GitHub","url":"https://github.com/login/device","elicitationId":"e1"}""")))
                done.await()
                send(buildJsonObject { put("jsonrpc", "2.0"); put("method", "elicitation/complete"); put("params", buildJsonObject { put("elicitationId", "e1") }) })
                buildJsonObject { put("stopReason", "end_turn") }
            }
        }
        s.send("Push it")
        val q = s.state.first { it.questions.isNotEmpty() }.questions.single()
        assertEquals(AcpElicitation.Mode.URL, q.request.mode)
        s.answerQuestion(q.id, AcpElicitAnswer.Accept())
        assertEquals("""{"action":"accept"}""", reply.await()["result"].toString())
        // Opened: no longer waiting for the user, but still shown, saying to finish in the browser.
        assertTrue(s.state.first { it.questions.singleOrNull()?.opened == true }.questions.single().opened)
        done.complete(Unit)
        s.state.first { it.questions.isEmpty() }
    }

    @Test
    fun `a form the agent sends with a mode Locus doesn't know is refused as invalid params`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val reply = CompletableDeferred<JsonObject>()
        val s = session(agents) { a ->
            a.on["session/prompt"] = {
                reply.complete(call(100, "elicitation/create", json("""{"sessionId":"s1","mode":"voice","message":"?"}""")))
                buildJsonObject { put("stopReason", "end_turn") }
            }
        }
        s.send("Go")
        assertEquals(-32602, (reply.await()["error"]!!.jsonObject["code"] as JsonPrimitive).content.toInt())
        assertTrue(s.state.value.questions.isEmpty())
    }

    private class Channelled {
        val first = CompletableDeferred<JsonObject>()
        val second = CompletableDeferred<JsonObject>()
    }
}
