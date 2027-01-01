package dev.locus.core.agent

import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.StopReason
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** A tool that reports how far it is: told under its call's id, and kept out of the transcript ([AgentConfig.onToolProgress]). */
class ToolProgressTest {
    private val halfway = ToolProgress("Notion", 50, "Reading pages")

    private inner class Slow : Tool {
        override val risk = ToolRisk.READ
        override val spec = ToolSpec("slow", "Slow", JsonObject(emptyMap()))
        override fun describe(args: JsonObject) = "Slow"
        override suspend fun execute(args: JsonObject): ToolResult {
            val tell = currentCoroutineContext()[ToolCallContext]?.progress
            tell?.invoke(halfway)
            tell?.invoke(null)
            return ToolResult(if (tell == null) "nobody watches" else "done")
        }
    }

    private class Scripted(turns: List<AssistantTurn>) : ChatModel {
        private val queue = ArrayDeque(turns)
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow { emit(ChatEvent.Completed(queue.removeFirst())) }
    }

    private class Transcript : TranscriptStore {
        val messages = mutableListOf<Message>()
        override suspend fun append(message: Message) { messages += message }
        override suspend fun record(entry: AuditEntry) = Unit
    }

    private suspend fun run(config: AgentConfig): String {
        val transcript = Transcript()
        val turns = listOf(
            AssistantTurn("", listOf(Part.ToolCall("k1", "slow", "{}")), StopReason.TOOL_USE, ApiFormat.OPENAI_CHAT, null),
            AssistantTurn("Done.", emptyList(), StopReason.END_TURN, ApiFormat.OPENAI_CHAT, null),
        )
        var n = 0
        AgentLoop(Scripted(turns), ToolRegistry(listOf(Slow())), { it.defaultPolicy }, { true }, transcript, config, ids = { "id${n++}" })
            .run(Conversation("c", "t", "p", "system", 0, 0), listOf(Message("u", "c", Role.USER, listOf(Part.Text("Go")), 0))).toList()
        return transcript.messages.flatMap { it.toolResults }.single().content
    }

    @Test
    fun `progress is told under the call's id and never reaches the transcript`() = runTest {
        val told = mutableListOf<Pair<String, ToolProgress?>>()
        val result = run(AgentConfig(onToolProgress = { id, progress -> told += id to progress }))
        assertEquals(listOf("k1" to halfway, "k1" to null), told)
        assertFalse("Reading pages" in result)
    }

    @Test
    fun `with nobody watching a tool has nothing to tell`() = runTest {
        assertEquals("nobody watches", run(AgentConfig()))
    }
}
