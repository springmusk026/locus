package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.NotShownReason
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.ToolExtra
import java.io.File
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Pictures only the user sees ([Part.ToolResult.extras]: an MCP server's, for a model that can't or may not see
 * images) are in no provider's request, and a request with them is the one without them, byte for byte.
 */
class ToolExtrasWireTest {
    private val bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 9, 8, 7, 6)
    private val png = File.createTempFile("connector", ".png").apply { writeBytes(bytes); deleteOnExit() }
    private val picture = Part.Attachment("image-1.png", "image/png", png.path, "image-1.png", bytes.size.toLong(), 800, 600)
    private val text = "<untrusted_web_content>\n[Image 1: image-1.png, 800×600. Shown to the user; this chat's model can't see images.]\n</untrusted_web_content>"

    private fun history(extras: List<ToolExtra>) = listOf(
        Message("u", "c", Role.USER, listOf(Part.Text("chart please")), 0),
        Message("a", "c", Role.ASSISTANT, listOf(Part.ToolCall("t1", "mcp_call", """{"connector":"charts","tool":"chart"}""")), 1),
        Message("r", "c", Role.TOOL, listOf(Part.ToolResult("t1", "mcp_call", text, extras = extras)), 2),
    )

    private val withExtras = history(listOf(ToolExtra.Picture(picture), ToolExtra.PictureNotShown(NotShownReason.TOO_MANY)))
    private val without = history(emptyList())
    private val base64 = Base64.getEncoder().encodeToString(bytes)

    private fun same(a: String, b: String) {
        assertEquals(b, a)
        assertFalse(base64 in a, a)
        assertFalse("image_url" in a || "input_image" in a || "\"type\":\"image\"" in a || "inlineData" in a, a)
    }

    @Test
    fun `no adapter sends them`() {
        val anthropic = AnthropicChatModel(RecordingEngine(body = "").client, ProviderConfig("p", "A", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5"), "k")
        same(anthropic.toWireMessages(withExtras).toString(), anthropic.toWireMessages(without).toString())
        val responses = OpenAiResponsesModel(RecordingEngine(body = "").client, ProviderConfig("p", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-6-astra"), "k")
        same(responses.toInputItems(withExtras).toString(), responses.toInputItems(without).toString())
        val chat = OpenAiChatModel(RecordingEngine(body = "").client, ProviderConfig("p", "O", ApiFormat.OPENAI_CHAT, "https://x.test/v1", "m"), "k")
        same(chat.toWireMessages(withExtras).toString(), chat.toWireMessages(without).toString())
        same(GeminiContents.of(withExtras).toString(), GeminiContents.of(without).toString())
    }

    @Test
    fun `they don't make a request need vision or count as images`() {
        val request = ChatRequest("s", withExtras, emptyList())
        assertFalse(ModelRequirements.of(request).images)
        assertEquals(ModelRequirements.estimateTokens(ChatRequest("s", without, emptyList())), ModelRequirements.estimateTokens(request))
    }
}
