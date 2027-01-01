package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ReplyPictures
import dev.locus.core.model.Role
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pictures in a model's own reply (docs/design/reply-pictures.md), one shape per format as each provider's page
 * documents it: reported as they come, left out of what is kept for replay, and never sent back.
 */
class ReplyPicturesTest {
    private val user = Message("u", "c", Role.USER, listOf(Part.Text("Draw a cat")), 0)

    private fun gemini(body: String, model: String = "gemini-3.1-flash-image", change: (ProviderConfig) -> ProviderConfig = { it }): GeminiChatModel =
        GeminiChatModel(RecordingEngine(body = body).client, change(ProviderConfig("g", "Google Gemini", ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", model)), "fake-key")

    private fun chat(body: String) =
        OpenAiChatModel(RecordingEngine(body = body).client, ProviderConfig("o", "Router", ApiFormat.OPENAI_CHAT, "https://router.test/v1", "draw", requiresKey = false), null)

    private fun responses(body: String) =
        OpenAiResponsesModel(RecordingEngine(body = body).client, ProviderConfig("r", "Responses", ApiFormat.OPENAI_RESPONSES, "https://responses.test/v1", "draw", requiresKey = false), null)

    private suspend fun ChatModel.events() = stream(ChatRequest("", listOf(user), emptyList())).toList()
    private fun List<ChatEvent>.pictures() = filterIsInstance<ChatEvent.Picture>().map { it.base64 }
    private fun List<ChatEvent>.turn() = (last() as ChatEvent.Completed).turn
    private fun List<ChatEvent>.said() = filterIsInstance<ChatEvent.TextDelta>().joinToString("") { it.text }

    /** The next request's messages after [turn] was stored with a picture. */
    private fun next(turn: AssistantTurn): List<Message> {
        val shown = Part.ReplyPictures(listOf(dev.locus.core.model.ToolExtra.PictureNotShown(dev.locus.core.model.NotShownReason.BROKEN)))
        val reply = Message("a", "c", Role.ASSISTANT, listOfNotNull(turn.text.takeIf { it.isNotEmpty() }?.let { Part.Text(it) }, shown), 1, turn.format, turn.rawPayload)
        return listOf(user, reply, Message("u2", "c", Role.USER, listOf(Part.Text("Thanks")), 2)).map { it.forModel() }
    }

    private fun geminiChunk(parts: String, finish: String? = null) =
        """{"candidates":[{"content":{"role":"model","parts":[$parts]}${finish?.let { ",\"finishReason\":\"$it\"" }.orEmpty()}}]}"""

    private fun inline(data: String, type: String = "image/png", extra: String = "") = """{"inlineData":{"mimeType":"$type","data":"$data"}$extra}"""

    @Test
    fun `Gemini's pictures come as they arrive, and the kept turn has a note where each was`() = runTest {
        val model = gemini(
            sse(
                null to geminiChunk("""{"text":"A cat.","thoughtSignature":"c2ln"}"""),
                null to geminiChunk(inline("Q0FU", extra = ""","thoughtSignature":"cGlj"""")),
                null to geminiChunk("""{"text":"And a dog."}"""),
                null to geminiChunk(inline("RE9H", "image/jpeg"), "STOP"),
            ),
        )
        val events = model.events()
        assertEquals(listOf<String?>("Q0FU", "RE9H"), events.pictures())
        val turn = events.turn()
        // The pictures are shown under the text, so what followed one starts a paragraph of its own.
        assertEquals("A cat.\n\nAnd a dog.", turn.text)
        assertEquals(turn.text, events.said())
        val note = """{"text":"${ReplyPictures.NOTE}"}"""
        val parts = """[{"text":"A cat.","thoughtSignature":"c2ln"},$note,{"text":"And a dog."},$note]"""
        assertEquals("""{"parts":$parts,"callIds":[]}""", turn.rawPayload)
        assertEquals(parts, model.buildBody(ChatRequest("", next(turn), emptyList()))["contents"]!!.jsonArray[1].jsonObject["parts"].toString())
    }

    @Test
    fun `Gemini's drafts while thinking aren't shown or kept`() = runTest {
        val events = gemini(
            sse(
                null to geminiChunk("""{"text":"Trying a pose","thought":true},""" + inline("RFJBRlQ=", extra = ""","thought":true""")),
                null to geminiChunk(inline("RklOQUw="), "STOP"),
            ),
        ).events()
        assertEquals(listOf<String?>("RklOQUw="), events.pictures())
        assertFalse("RFJBRlQ" in events.turn().rawPayload.orEmpty())
        assertEquals("", events.turn().text)
    }

    @Test
    fun `a sound from Gemini is no picture and stays in the kept turn as before`() = runTest {
        val events = gemini(sse(null to geminiChunk("""{"text":"Hi"},""" + inline("U09VTkQ=", "audio/wav"), "STOP"))).events()
        assertTrue(events.pictures().isEmpty())
        assertTrue("U09VTkQ=" in events.turn().rawPayload.orEmpty())
    }

    @Test
    fun `a Gemini turn stored with its picture's data is sent without it`() {
        val raw = """{"parts":[{"text":"Here."},${inline("T0xE")}],"callIds":[]}"""
        val stored = Message("a", "c", Role.ASSISTANT, listOf(Part.Text("Here.")), 1, ApiFormat.GEMINI, raw)
        val sent = GeminiContents.of(listOf(user, stored, user.copy(id = "u2")))[1].jsonObject["parts"].toString()
        assertEquals("""[{"text":"Here."},{"text":"${ReplyPictures.NOTE}"}]""", sent)
    }

    @Test
    fun `Locus's own output limit isn't sent to a Gemini image model, the user's is`() {
        fun limit(model: GeminiChatModel) =
            (model.buildBody(ChatRequest("", listOf(user), emptyList()))["generationConfig"]?.jsonObject)?.get("maxOutputTokens")?.jsonPrimitive?.content
        assertEquals(null, limit(gemini("")))
        assertEquals(null, limit(gemini("", "gemini-nano-banana-3")))
        assertEquals("5000", limit(gemini("") { it.copy(longestReply = 5_000) }))
        assertTrue(limit(gemini("", "gemini-3.6-flash")) != null)
    }

    @Test
    fun `Chat Completions pictures come from data addresses only`() = runTest {
        fun image(url: String) = """{"type":"image_url","image_url":{"url":"$url"}}"""
        val events = chat(
            sse(
                null to """{"choices":[{"delta":{"content":"Two:"}}]}""",
                null to """{"choices":[{"delta":{"images":[${image("data:image/png;base64,Q0FU")},${image("https://cdn.test/dog.png")}]}}]}""",
                // Not the documented shape: nothing is guessed.
                null to """{"choices":[{"delta":{"images":["Q0FU",{"b64_json":"Q0FU"}]},"finish_reason":"stop"}]}""",
                null to "[DONE]",
            ),
        ).events()
        assertEquals(listOf("Q0FU", null), events.pictures())
        val turn = events.turn()
        assertEquals("Two:", turn.text)
        assertEquals(null, turn.rawPayload)
        assertFalse("Q0FU" in events.toString())
        assertEquals("Two:\n\n${ReplyPictures.NOTE}", next(turn)[1].text)
    }

    private fun call(id: String, result: String?, status: String = "completed") =
        """{"id":"$id","type":"image_generation_call","status":"$status","result":${result?.let { "\"$it\"" }}}"""

    private val reasoning = """{"id":"rs_1","type":"reasoning","summary":[],"encrypted_content":"abc"}"""

    @Test
    fun `a Responses picture counts once, and the kept output has a note in its place`() = runTest {
        val message = """{"id":"msg_1","type":"message","role":"assistant","content":[{"type":"output_text","text":"Here."}]}"""
        val model = responses(
            sse(
                null to """{"type":"response.image_generation_call.partial_image","partial_image_index":0,"partial_image_b64":"SEFMRg=="}""",
                null to """{"type":"response.output_item.done","item":${call("ig_1", "Q0FU")}}""",
                null to """{"type":"response.completed","response":{"status":"completed","output":[$reasoning,${call("ig_1", "Q0FU")},${call("ig_2", "RE9H")},$message]}}""",
            ),
        )
        val events = model.events()
        assertEquals(listOf<String?>("Q0FU", "RE9H"), events.pictures())
        val turn = events.turn()
        assertEquals("Here.", turn.text)
        val note = """{"type":"message","role":"assistant","content":"${ReplyPictures.NOTE}"}"""
        assertEquals("[$reasoning,$note,$note,$message]", turn.rawPayload)
        assertEquals("[$reasoning,$note,$note,$message]", model.toInputItems(next(turn)).drop(1).dropLast(1).toString().replace(", {", ",{"))
        assertTrue(ResponsesInput.problems(model.toInputItems(next(turn))).isEmpty())
    }

    @Test
    fun `a Responses reply rebuilt from its streamed items, and one stopped early, keep the picture`() = runTest {
        val done = null to """{"type":"response.output_item.done","item":${call("ig_1", "Q0FU")}}"""
        val empty = responses(sse(done, null to """{"type":"response.completed","response":{"status":"completed","output":[]}}""")).events()
        assertEquals(listOf<String?>("Q0FU"), empty.pictures())
        // The note stands in for the picture in the next request; it's no text of the reply.
        assertEquals("", empty.turn().text)
        assertFalse("Q0FU" in empty.turn().rawPayload.orEmpty())

        val early = null to """{"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"output":[]}}"""
        assertEquals(listOf<String?>("Q0FU"), responses(sse(done, early)).events().pictures())
        assertFailsWith<LlmException> { responses(sse(early)).events() }
        // A call without a finished picture is nothing to show.
        val failed = responses(sse(null to """{"type":"response.completed","response":{"status":"completed","output":[${call("ig_1", null, "failed")}]}}""")).events()
        assertTrue(failed.pictures().isEmpty())
    }

    @Test
    fun `a finished Responses event too long to read loses nothing that came before it`() = runTest {
        val message = """{"id":"msg_1","type":"message","role":"assistant","content":[{"type":"output_text","text":"Here."}]}"""
        fun added(id: String) = null to """{"type":"response.output_item.added","item":{"id":"$id","type":"message"}}"""
        fun done(item: String) = null to """{"type":"response.output_item.done","item":$item}"""
        val tooLong = "data: " + "x".repeat(StreamLimits.Default.lineBytes + 1) + "\n\n"

        val whole = responses(sse(added("ig_1"), done(call("ig_1", "Q0FU")), added("msg_1"), done(message)) + tooLong).events()
        assertEquals(listOf<String?>("Q0FU"), whole.pictures())
        assertEquals("Here." to StopReason.END_TURN, whole.turn().let { it.text to it.stopReason })
        assertFalse("Q0FU" in whole.turn().rawPayload.orEmpty())

        // An item still being written, or no picture: what came isn't the reply.
        for (cut in listOf(sse(done(call("ig_1", "Q0FU")), added("msg_1")), sse(added("msg_1"), done(message)))) {
            val e = assertFailsWith<LlmException> { responses(cut + tooLong).events() }
            assertFalse(e.retryable)
        }
    }

    @Test
    fun `a picture of the size Locus shows fits in one line of the stream, and a longer line isn't paid for again`() = runTest {
        val largest = "A".repeat((10 * StreamLimits.MB + 2) / 3 * 4)
        val events = chat(sse(null to """{"choices":[{"delta":{"images":[{"image_url":{"url":"data:image/png;base64,$largest"}}]},"finish_reason":"stop"}]}""")).events()
        assertEquals(largest.length, events.pictures().single()!!.length)
        val e = assertFailsWith<LlmException> { chat("data: " + "x".repeat(StreamLimits.Default.lineBytes + 1) + "\n\n").events() }
        assertFalse(e.retryable)
    }

    @Test
    fun `Gemini says how much of the output was pictures, and without the split the count is left open`() = runTest {
        fun usage(details: String) = """{"candidates":[{"content":{"parts":[${inline("Q0FU")}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":1200$details}}"""
        val split = ""","candidatesTokensDetails":[{"modality":"TEXT","tokenCount":80},{"modality":"IMAGE","tokenCount":1120}]"""
        suspend fun counted(chunk: String) = gemini(sse(null to chunk)).events().turn().usage!!.let { it.output to it.imageOutput }
        assertEquals(1_200 to 1_120, counted(usage(split)))
        assertEquals(1_200 to 0, counted(usage("")))
        assertEquals(1_200 to null, counted(usage("").replace(inline("Q0FU"), """{"text":"Hi"}""")))
    }

    @Test
    fun `Chat Completions and Responses count pictures too, or say that one came without a count`() = runTest {
        fun chunk(delta: String, details: String) = sse(
            null to """{"choices":[{"delta":$delta,"finish_reason":"stop"}]}""",
            null to """{"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":1200$details}}""",
            null to "[DONE]",
        )
        val image = """{"images":[{"image_url":{"url":"data:image/png;base64,Q0FU"}}]}"""
        suspend fun counted(delta: String, details: String = "") = chat(chunk(delta, details)).events().turn().usage!!.imageOutput
        assertEquals(1_120, counted(image, ""","completion_tokens_details":{"image_tokens":1120}"""))
        assertEquals(0, counted(image))
        assertEquals(null, counted("""{"content":"Hi"}""", ""","completion_tokens_details":{"image_tokens":0}"""))
        // The tool's pictures are billed beside the model's own tokens, which is all that `usage` counts.
        val done = """{"type":"response.completed","response":{"status":"completed","output":[${call("ig_1", "Q0FU")}],"usage":{"input_tokens":10,"output_tokens":50}}}"""
        assertEquals(0, responses(sse("response.completed" to done)).events().turn().usage!!.imageOutput)
    }
}
