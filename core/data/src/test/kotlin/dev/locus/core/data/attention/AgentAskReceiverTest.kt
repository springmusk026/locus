package dev.locus.core.data.attention

import dev.locus.core.data.acp.AcpElicitAnswer
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalAgentSession
import dev.locus.core.data.acp.ExternalChatStore
import dev.locus.core.data.acp.ExternalLauncher
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.acp.FakeAcpAgent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A coding agent's request answered from its notification's buttons, against a scripted agent. */
class AgentAskReceiverTest {
    @Test
    fun `only the intent's data names what is answered`() {
        assertEquals(AgentAskIntents.Answer.Permission("c1", 4, "once"), AgentAskIntents.answer("locus-notification://agent-permission/c1/4/once", null))
        assertEquals(AgentAskIntents.Answer.Choice("c1", 2, 1), AgentAskIntents.answer("locus-notification://agent-choice/c1/2/1", null))
        assertEquals(AgentAskIntents.Answer.Reply("c1", 2, "hi"), AgentAskIntents.answer("locus-notification://agent-reply/c1/2", "hi"))
        assertEquals("c1:permission:4", AgentAskIntents.Answer.Permission("c1", 4, "once").key)
        assertEquals("c1:elicitation:2", AgentAskIntents.Answer.Reply("c1", 2, "x").key)
        // Malformed, another kind, or Reply without text.
        assertNull(AgentAskIntents.answer("locus-notification://agent-choice/c1/x/1", null))
        assertNull(AgentAskIntents.answer("locus-notification://agent-choice/c1/2/-1", null))
        assertNull(AgentAskIntents.answer("locus-notification://agent-reply/c1/2", null))
        assertNull(AgentAskIntents.answer("locus-notification://approval/call/true", null))
        assertNull(AgentAskIntents.answer(null, null))
    }

    private fun TestScope.session(configure: (FakeAcpAgent) -> Unit): ExternalAgentSession = ExternalAgentSession(
        chatId = "c1",
        spec = AgentCatalog.legacy.first { it.id == "gemini" },
        where = ExternalWhere.Phone("projects/app"),
        initial = ExternalTranscript(),
        sessionId = null,
        launcher = ExternalLauncher { _, _, scope: CoroutineScope -> FakeAcpAgent(scope).also(configure) },
        store = object : ExternalChatStore {
            override suspend fun saveTranscript(chatId: String, transcript: ExternalTranscript) = Unit
            override suspend fun saveSession(chatId: String, sessionId: String?) = Unit
        },
        files = null,
        parent = backgroundScope,
        onBusy = {},
        persistDelayMs = 10,
    )

    /** The receiver's target over one live session; [gone] is a chat whose session closed. */
    private class Target(val sessions: Map<String, ExternalAgentSession>) : AgentAskTarget {
        override fun answerPermission(chatId: String, id: Long, optionId: String) = sessions[chatId]?.answer(id, optionId) ?: false
        override fun question(chatId: String, id: Long): ExternalQuestion? = sessions[chatId]?.state?.value?.questions?.firstOrNull { it.id == id && it.waiting }
        override fun answerQuestion(chatId: String, id: Long, answer: AcpElicitAnswer) = sessions[chatId]?.answerQuestion(id, answer) ?: false
    }

    @Test
    fun `Allow on the notification answers the agent with its allow-once option, and a second tap finds nothing`() = runTest {
        val reply = CompletableDeferred<JsonObject>()
        val s = session { a ->
            a.on["session/prompt"] = {
                val params = buildJsonObject {
                    put("sessionId", "s1")
                    put("toolCall", buildJsonObject { put("toolCallId", "t9"); put("title", "rm -rf build"); put("kind", "execute") })
                    put("options", buildJsonArray {
                        add(buildJsonObject { put("optionId", "once"); put("name", "Allow once"); put("kind", "allow_once") })
                        add(buildJsonObject { put("optionId", "always"); put("name", "Always allow"); put("kind", "allow_always") })
                        add(buildJsonObject { put("optionId", "no"); put("name", "Reject"); put("kind", "reject_once") })
                    })
                }
                reply.complete(call(100, "session/request_permission", params))
                buildJsonObject { put("stopReason", "end_turn") }
            }
        }
        s.send("Clean up")
        val waiting = s.state.first { it.permissions.isNotEmpty() }.permissions.single()
        val ask = Attention.AgentPermission("c1", "Gemini", waiting)
        val target = Target(mapOf("c1" to s))
        assertTrue(answerAgentAsk(AgentAskIntents.Answer.Permission("c1", waiting.id, ask.allowOnce!!), target))
        val outcome = reply.await()["result"]!!.jsonObject["outcome"]!!.jsonObject
        assertEquals("once", (outcome["optionId"] as JsonPrimitive).content)
        assertFalse(answerAgentAsk(AgentAskIntents.Answer.Permission("c1", waiting.id, "once"), target))
        // The chat's session is gone (Locus was closed meanwhile): false, and the notification goes.
        assertFalse(answerAgentAsk(AgentAskIntents.Answer.Permission("gone", waiting.id, "once"), target))
    }

    @Test
    fun `a choice and a Reply answer the agent's question through its form`() = runTest {
        val replies = listOf(CompletableDeferred<JsonObject>(), CompletableDeferred())
        val form = Json.parseToJsonElement(
            """{"sessionId":"s1","mode":"form","message":"Which database?","requestedSchema":{"type":"object","properties":{
               "question_0":{"type":"string","oneOf":[{"const":"pg","title":"PostgreSQL"},{"const":"sqlite","title":"SQLite"}]},
               "question_0_custom":{"type":"string","maxLength":10}}}}""",
        ).jsonObject
        val s = session { a ->
            a.on["session/prompt"] = {
                replies[0].complete(call(100, "elicitation/create", form))
                replies[1].complete(call(101, "elicitation/create", form))
                buildJsonObject { put("stopReason", "end_turn") }
            }
        }
        val target = Target(mapOf("c1" to s))
        s.send("Set it up")
        val first = s.state.first { it.questions.isNotEmpty() }.questions.single()
        assertTrue(answerAgentAsk(AgentAskIntents.Answer.Choice("c1", first.id, 0), target))
        assertEquals("""{"action":"accept","content":{"question_0":"pg"}}""", replies[0].await()["result"].toString())

        val second = s.state.first { q -> q.questions.any { it.id != first.id } }.questions.single()
        // Too long for the form: nothing is sent, the question still waits (its notification will open the chat).
        assertFalse(answerAgentAsk(AgentAskIntents.Answer.Reply("c1", second.id, "a very long answer"), target))
        assertTrue(s.state.value.questions.single().waiting)
        assertTrue(answerAgentAsk(AgentAskIntents.Answer.Reply("c1", second.id, "MySQL"), target))
        assertEquals("""{"action":"accept","content":{"question_0_custom":"MySQL"}}""", replies[1].await()["result"].toString())
    }
}
