package dev.locus.core.agent

import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.LlmFailure
import dev.locus.core.llm.ModelCapabilities
import dev.locus.core.llm.StopReason
import dev.locus.core.llm.Support
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolExtra
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * An MCP server's pictures reach a request only when the model actually asked for it is known to see images: after a
 * fallback, on the next run's model, or when the chat's own model comes back. The stored transcript never changes.
 */
class ConnectorPicturesRequestTest {
    private val conversation = Conversation("c", "t", "primary", "system", 0, 0)
    private val user = Message("u", "c", Role.USER, listOf(Part.Text("chart it")), 0)
    private val picture = Part.Attachment("image-1.png", "image/png", "/data/files/connector-images/c/${"a".repeat(64)}.png", "image-1.png", 1234, 800, 600)

    /** Answers [turns] in order, then "Done."; records every request. Fails first with [failure] when given. */
    private class Model(vararg turns: AssistantTurn, var failure: LlmException? = null) : ChatModel {
        val queue = ArrayDeque(turns.toList())
        val requests = mutableListOf<ChatRequest>()
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest) = flow {
            requests += request
            failure?.let { failure = null; throw it }
            emit(ChatEvent.Completed(queue.removeFirstOrNull() ?: AssistantTurn("Done.", emptyList(), StopReason.END_TURN, format, null)))
        }
    }

    private class Store : TranscriptStore {
        val messages = mutableListOf<Message>()
        override suspend fun append(message: Message) { messages += message }
        override suspend fun record(entry: AuditEntry) = Unit
    }

    /** Stands in for mcp_call: the picture goes to the model only for a model that sees images, as McpPictures decides. */
    private inner class Chart : Tool {
        override val risk = ToolRisk.READ
        override val spec = ToolSpec("mcp_call", "test", ObjectSchema().build())
        override fun describe(args: JsonObject) = "chart"
        override suspend fun execute(args: JsonObject): ToolResult {
            val sees = currentCoroutineContext()[ToolCallContext]?.vision == Support.YES
            return if (sees) ToolResult("[Image 1: image-1.png, 800×600]", images = listOf(picture))
            else ToolResult("[Image 1: image-1.png, 800×600. Shown to the user, not to you.]", extras = listOf(ToolExtra.Picture(picture)))
        }
    }

    private fun callTurn() = AssistantTurn("", listOf(Part.ToolCall("t1", "mcp_call", "{}")), StopReason.TOOL_USE, ApiFormat.OPENAI_CHAT, null)
    private val quota = LlmException("out of credit", 402, kind = LlmFailure.QUOTA)

    private fun images(r: ChatRequest) = r.messages.flatMap { it.toolResults }.flatMap { it.images }
    private fun results(r: ChatRequest) = r.messages.flatMap { it.toolResults }

    private suspend fun runOn(model: ChatModel, vision: Support, history: List<Message>, store: Store, fallbacks: List<FallbackModel> = emptyList()) {
        var n = 0
        val loop = AgentLoop(
            model, ToolRegistry(listOf(Chart())), { ToolPolicy.ALLOW }, ApprovalGate { true }, store,
            AgentConfig(vision = vision, fallbacks = fallbacks), ids = { "id-${store.messages.size}-${n++}" },
        )
        loop.run(conversation, history).toList()
    }

    @Test
    fun `a picture a vision backup got never reaches a model that isn't known to see images`() = runTest {
        val store = Store()
        // The chat's own model can't see images and is out of credit; the backup can, and calls the server.
        val primary = Model(failure = quota)
        val backup = Model(callTurn())
        val fallback = FallbackModel("p2", "seer", "Seer", ModelCapabilities(vision = Support.YES)) { backup }
        runOn(primary, Support.NO, listOf(user), store, listOf(fallback))
        val stored = store.messages.single { it.role == Role.TOOL }.toolResults.single()
        assertEquals(listOf(picture), stored.images)
        // The backup's next request had it.
        assertEquals(listOf(picture), images(backup.requests.last()))

        val history = listOf(user) + store.messages
        for (vision in listOf(Support.NO, Support.UNKNOWN)) {
            val next = Model()
            runOn(next, vision, history + Message("u2", "c", Role.USER, listOf(Part.Text("and now?")), 9), Store())
            val request = next.requests.single()
            assertTrue(images(request).isEmpty(), "$vision")
            val sent = results(request).single()
            assertEquals(
                "[Image 1: image-1.png, 800×600]\n[Not sent to you: image-1.png, 800×600. The model answering now isn't known to see images, so Locus didn't send the server's pictures.]",
                sent.content.substringBefore("\n\n"),
                "$vision",
            )
            // It doesn't make the request need vision.
            assertFalse(dev.locus.core.llm.ModelRequirements.of(request).images)
        }
        // The stored result is unchanged.
        assertEquals(listOf(picture), store.messages.single { it.role == Role.TOOL }.toolResults.single().images)

        // Back on a model that sees images, it's sent again.
        val seer = Model()
        runOn(seer, Support.YES, history + Message("u3", "c", Role.USER, listOf(Part.Text("again")), 9), Store())
        assertEquals(listOf(picture), images(seer.requests.single()))
    }

    @Test
    fun `a server's picture doesn't make a text-only backup be passed over, and it gets the note`() = runTest {
        val history = listOf(
            user,
            Message("a", "c", Role.ASSISTANT, listOf(Part.ToolCall("t0", "mcp_call", "{}")), 1),
            Message("r", "c", Role.TOOL, listOf(Part.ToolResult("t0", "mcp_call", "[Image 1: image-1.png, 800×600]", images = listOf(picture))), 2),
            Message("u2", "c", Role.USER, listOf(Part.Text("go on")), 3),
        )
        val primary = Model(failure = quota)
        val backup = Model()
        val fallback = FallbackModel("p2", "plain", "Plain", ModelCapabilities(vision = Support.NO)) { backup }
        runOn(primary, Support.YES, history, Store(), listOf(fallback))
        assertEquals(listOf(picture), images(primary.requests.single()))
        assertEquals(1, backup.requests.size)
        assertTrue(images(backup.requests.single()).isEmpty())
    }

    @Test
    fun `a request without a server's pictures is the same as before`() {
        val plain = listOf(user, Message("r", "c", Role.TOOL, listOf(Part.ToolResult("t0", "view_image", "Showing a.png", images = listOf(picture.copy(path = "/files/tool-images/a.png")))), 2))
        kotlin.test.assertSame(plain, dev.locus.core.llm.withoutConnectorPictures(plain))
    }

    @Test
    fun `an approved call passed on as text says its pictures didn't come with it`() = runTest {
        var n = 0
        val loop = AgentLoop(
            Model(), ToolRegistry(listOf(Chart())), { ToolPolicy.ALLOW }, ApprovalGate { true }, Store(), AgentConfig(vision = Support.YES), ids = { "id${n++}" },
        )
        val ran = loop.runApproved("c", Part.ToolCall("t9", "mcp_call", "{}"), listOf(user))
        assertEquals(listOf(picture), ran.images)
        val text = ran.passedOn(20_000)
        assertTrue(text.startsWith("[Image 1: image-1.png, 800×600]"), text)
        assertTrue(text.endsWith("\n(Passed on as text only: the picture this result names wasn't kept with it, so neither you nor the user can see it here.)"), text)
        assertEquals(ran.content, passedOnText(ran.content, emptyList(), emptyList()))
    }
}
