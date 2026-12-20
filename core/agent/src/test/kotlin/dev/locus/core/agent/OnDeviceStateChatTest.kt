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
import dev.locus.core.model.ToolPolicy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Which requests name their chat for on-device state kept between sessions ([ChatRequest.chatId], llama.cpp's saved KV
 * cache): the user's own chats, not a scheduled run, whose save would push a chat the user reopens out of the cache.
 */
class OnDeviceStateChatTest {
    private val conversation = Conversation("c", "t", "p", "system", 0, 0)
    private val user = Message("u", "c", Role.USER, listOf(Part.Text("Check the weather")), 0)

    private class Recording : ChatModel {
        val requests = mutableListOf<ChatRequest>()
        override val format = ApiFormat.ON_DEVICE
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
            requests += request
            emit(ChatEvent.Completed(AssistantTurn("Sunny.", emptyList(), StopReason.END_TURN, ApiFormat.ON_DEVICE, null)))
        }
    }

    private class Store : TranscriptStore {
        override suspend fun append(message: Message) = Unit
        override suspend fun record(entry: AuditEntry) = Unit
    }

    private suspend fun chatIdSent(config: AgentConfig): String? {
        val model = Recording()
        var n = 0
        AgentLoop(model, ToolRegistry(emptyList()), { ToolPolicy.ALLOW }, { true }, Store(), config, ids = { "id${n++}" })
            .run(conversation, listOf(user)).toList()
        return model.requests.single().chatId
    }

    @Test
    fun `the user's chat names itself, a scheduled run and a helper don't`() = runTest {
        assertEquals("c", chatIdSent(AgentConfig()))
        assertEquals(null, chatIdSent(AgentConfig(readOnly = true, unattended = true)))
        assertEquals(null, chatIdSent(AgentConfig(depth = 1)))
    }
}
