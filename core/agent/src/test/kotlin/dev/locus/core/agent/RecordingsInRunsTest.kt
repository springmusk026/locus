package dev.locus.core.agent

import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.LlmFailure
import dev.locus.core.llm.LlmJson
import dev.locus.core.llm.ModelCapabilities
import dev.locus.core.llm.StopReason
import dev.locus.core.llm.Support
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AudioHold
import dev.locus.core.model.AudioInfo
import dev.locus.core.model.AudioType
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.sound
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An attached recording in a run: which model gets its sound, and what its words count as (docs/design/audio-files.md). */
class RecordingsInRunsTest {
    private val conversation = Conversation("c", "t", "primary", "system", 0, 0)
    private val recording = Part.Attachment("note.mp3", "audio/mpeg", "/x/note.mp3", "inbox/note.mp3", 9_000, audio = AudioInfo(AudioType.MP3, 60_000))
    private val user = Message("u", "c", Role.USER, listOf(recording, Part.Text("sum it up")), 0)

    private class Model(private val failure: LlmException? = null) : ChatModel {
        val requests = mutableListOf<ChatRequest>()
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest) = flow {
            requests += request
            failure?.let { throw it }
            emit(ChatEvent.Completed(AssistantTurn("Done.", emptyList(), StopReason.END_TURN, format, null)))
        }
    }

    private object NoStore : TranscriptStore {
        override suspend fun append(message: Message) = Unit
        override suspend fun record(entry: AuditEntry) = Unit
    }

    private suspend fun run(model: Model, audio: Support, history: List<Message>, vararg backups: FallbackModel) {
        var n = 0
        AgentLoop(
            model, ToolRegistry(emptyList()), { ToolPolicy.ALLOW }, ApprovalGate { true }, NoStore,
            AgentConfig(audio = audio, fallbacks = backups.toList()), ids = { "id-${n++}" },
        ).run(conversation, history).toList()
    }

    private fun held(r: ChatRequest) = r.messages.flatMap { it.attachments }.single().audio?.heldBack

    @Test
    fun `a model known not to listen gets no sound, any other does`() = runTest {
        for ((audio, hold) in listOf(Support.YES to null, Support.UNKNOWN to null, Support.NO to AudioHold.MODEL)) {
            val model = Model()
            run(model, audio, listOf(user))
            assertEquals(hold, held(model.requests.single()), "$audio")
        }
    }

    @Test
    fun `a backup that can't listen is passed over for a new recording, and gets a note for an old one`() = runTest {
        val quota = LlmException("out of credit", 402, kind = LlmFailure.QUOTA)
        val deaf = Model()
        val backup = FallbackModel("p2", "plain", "Plain", ModelCapabilities(audio = Support.NO)) { deaf }
        run(Model(quota), Support.YES, listOf(user), backup)
        assertTrue(deaf.requests.isEmpty())
        val later = listOf(user, Message("a", "c", Role.ASSISTANT, listOf(Part.Text("ok")), 1), Message("u2", "c", Role.USER, listOf(Part.Text("thanks")), 2))
        run(Model(quota), Support.YES, later, backup)
        assertEquals(AudioHold.MODEL, held(deaf.requests.single()))
    }

    @Test
    fun `a backup isn't passed over for sound it wouldn't get`() = runTest {
        val quota = LlmException("out of credit", 402, kind = LlmFailure.QUOTA)
        // Three hours of sound: 345,600 tokens, for a model that gets it.
        val long = user.copy(parts = listOf(recording.copy(audio = AudioInfo(AudioType.MP3, 3 * 3_600_000)), Part.Text("sum it up")))
        val later = listOf(long, Message("a", "c", Role.ASSISTANT, listOf(Part.Text("ok")), 1), Message("u2", "c", Role.USER, listOf(Part.Text("thanks")), 2))
        for ((audio, asked) in listOf(Support.NO to 1, Support.YES to 0)) {
            val small = Model()
            run(Model(quota), Support.YES, later, FallbackModel("p2", "small", "Small", ModelCapabilities(audio = audio, contextWindow = 100_000)) { small })
            assertEquals(asked, small.requests.size, "$audio")
        }
    }

    @Test
    fun `what is said in a recording is outside content, a plain file isn't`() {
        assertEquals(setOf(Taint.AUDIO_SOURCE), Taint.sourcesIn(listOf(user)))
        assertEquals(setOf(Taint.AUDIO_SOURCE), Taint.sourcesIn(listOf(user), skipLocal = true))
        assertTrue(Taint.sourcesIn(listOf(user.copy(parts = listOf(recording.copy(audio = null))))).isEmpty())
        assertEquals("recordings", TaskReceipts.sourceLabel(Taint.AUDIO_SOURCE))
    }

    @Test
    fun `the context check counts the sound only where it is sent`() {
        val withSound = Compaction.estimateTokens(listOf(user))
        val without = Compaction.estimateTokens(dev.locus.core.llm.sendable(listOf(user), Support.YES, Support.NO))
        assertEquals(60 * 32, withSound - without)
        assertEquals(null, dev.locus.core.llm.sendable(listOf(user), Support.YES, Support.NO)[0].attachments[0].sound)
    }

    @Test
    fun `What was sent names a recording's size, never its bytes`() {
        val scrubber = SecretScrubber(emptyList())
        val bytes = "QUJD".repeat(20)
        for (part in listOf(
            """{"type":"input_audio","input_audio":{"data":"$bytes","format":"mp3"}}""",
            """{"type":"input_audio","audio_url":"data:audio/mpeg;base64,$bytes"}""",
            """{"inlineData":{"mimeType":"audio/mpeg","data":"$bytes"}}""",
        )) {
            val shown = scrubber.scrub(LlmJson.parseToJsonElement(part)).toString()
            assertFalse(bytes in shown, shown)
            assertTrue("[recording, 60 B]" in shown, shown)
            assertEquals(shown, scrubber.scrub(LlmJson.parseToJsonElement(part.replace(bytes, "recording:60"))).toString())
        }
    }
}
