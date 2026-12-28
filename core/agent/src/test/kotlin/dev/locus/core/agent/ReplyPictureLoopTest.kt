package dev.locus.core.agent

import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.StopReason
import dev.locus.core.llm.StreamTooLargeException
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.NotShownReason
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolExtra
import dev.locus.core.model.ToolPolicy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A reply with a picture that doesn't end as it should: what came is paid for, so it is kept, and not asked for again (docs/design/reply-pictures.md). */
class ReplyPictureLoopTest {
    private val conversation = Conversation("c", "t", "p", "system", 0, 0)
    private val user = Message("u", "c", Role.USER, listOf(Part.Text("Draw a cat")), 0)

    /** One attempt: what it says and shows, then how it ends. */
    private class Attempt(val text: String, val picture: String?, val end: Any)

    private class Model(private val attempts: List<Attempt>) : ChatModel {
        var asked = 0
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
            val attempt = attempts[minOf(asked++, attempts.lastIndex)]
            if (attempt.text.isNotEmpty()) emit(ChatEvent.TextDelta(attempt.text))
            attempt.picture?.let { emit(ChatEvent.Picture(it)) }
            when (val end = attempt.end) {
                is Throwable -> throw end
                else -> emit(ChatEvent.Completed(AssistantTurn(attempt.text, emptyList(), end as StopReason, format, null)))
            }
        }
    }

    private class Store : TranscriptStore {
        val messages = mutableListOf<Message>()
        override suspend fun append(message: Message) { messages += message }
        override suspend fun record(entry: AuditEntry) = Unit
        override suspend fun keepPicture(conversationId: String, base64: String, n: Int): ToolExtra =
            if (base64 == "bad") ToolExtra.PictureNotShown(NotShownReason.BROKEN) else ToolExtra.Picture(Part.Attachment("image-$n.png", "image/png", "/kept/$base64.png", "image-$n.png", 3))
    }

    private class Ran(val model: Model, val store: Store, val events: List<AgentEvent>) {
        val outcome = (events.last() as AgentEvent.Finished).outcome
        val replies = store.messages.filter { it.role == Role.ASSISTANT }
        fun shown(i: Int = 0) = replies[i].replyPictures.map { ((it as ToolExtra.Picture).image.path) }
    }

    private suspend fun run(vararg attempts: Attempt, retries: Int = 3): Ran {
        val model = Model(attempts.toList())
        val store = Store()
        var n = 0
        val events = AgentLoop(model, ToolRegistry(emptyList()), { ToolPolicy.ALLOW }, { true }, store, AgentConfig(maxRetries = retries), ids = { "id${n++}" })
            .run(conversation, listOf(user)).toList()
        return Ran(model, store, events)
    }

    private val transient = LlmException("The reply was cut off.", retryable = true)
    private val tooLarge = LlmException("Over 64 MB in all.", retryable = true, cause = StreamTooLargeException("in all"))

    @Test
    fun `a reply that fails for good after a picture keeps it with the words so far, and still fails`() = runTest {
        for (end in listOf(LlmException("Refused."), transient, IOException("reset"))) {
            val ran = run(Attempt("Here is", "cat", end), retries = 1)
            assertIs<Outcome.Failed>(ran.outcome, "$end")
            assertEquals("Here is", ran.replies.single().text)
            assertEquals(listOf("/kept/cat.png"), ran.shown())
            // The chat hears of it, as of any other message.
            assertEquals(ran.replies.single().id, ran.events.filterIsInstance<AgentEvent.MessageAppended>().single().message.id)
        }
    }

    @Test
    fun `an attempt that is tried again leaves nothing in the chat`() = runTest {
        val ran = run(Attempt("Here is", "cat", transient), Attempt("Here is a dog.", "dog", StopReason.END_TURN))
        assertEquals(Outcome.Completed, ran.outcome)
        assertEquals("Here is a dog.", ran.replies.single().text)
        assertEquals(listOf("/kept/dog.png"), ran.shown())
        // The last attempt counts, also when only an earlier one had a picture.
        assertTrue(run(Attempt("", "cat", transient), Attempt("", null, LlmException("Refused."))).replies.isEmpty())
    }

    @Test
    fun `without a picture shown, a failed reply isn't a message`() = runTest {
        assertTrue(run(Attempt("Here is", null, LlmException("Refused."))).replies.isEmpty())
        assertTrue(run(Attempt("Here is", "bad", LlmException("Refused."))).replies.isEmpty())
    }

    @Test
    fun `a reply too large to read isn't asked for again once a picture came`() = runTest {
        val paid = run(Attempt("", "cat", tooLarge))
        assertEquals(1, paid.model.asked)
        assertIs<Outcome.Failed>(paid.outcome)
        assertEquals(listOf("/kept/cat.png"), paid.shown())
        assertEquals(4, run(Attempt("Words", null, tooLarge)).model.asked)
    }

    @Test
    fun `a picture alone cut off by the output limit ends the run, words are continued`() = runTest {
        val alone = run(Attempt("", "cat", StopReason.MAX_TOKENS))
        assertEquals(1, alone.model.asked)
        assertEquals(Outcome.CutOff(paused = false), alone.outcome)
        assertEquals(1, alone.store.messages.size)

        val words = run(Attempt("It has", "cat", StopReason.MAX_TOKENS), Attempt(" four legs.", null, StopReason.END_TURN))
        assertEquals(2, words.model.asked)
        assertEquals(Outcome.Completed, words.outcome)
    }
}
