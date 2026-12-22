package dev.locus.core.model

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What only the user sees with a tool result is stored without changing a byte of chats saved before it. */
class ToolResultExtrasTest {
    // The same settings as the database's (core/data ConversationRepository.json).
    private val json = Json { ignoreUnknownKeys = true; classDiscriminator = "kind" }
    private val parts = ListSerializer(Part.serializer())

    private val old =
        """[{"kind":"tool_result","callId":"t1","toolName":"mcp_call","content":"<untrusted_web_content>\n[ImageContent]\n</untrusted_web_content>","decision":"AUTO_ALLOWED"},""" +
            """{"kind":"tool_result","callId":"t2","toolName":"view_image","content":"Showing a.png","images":[{"name":"a.png","mimeType":"image/png","path":"/f/tool-images/ab.png","workspacePath":"a.png","sizeBytes":3,"width":1,"height":1}]}]"""

    @Test
    fun `old rows load with no extras and encode to the same bytes`() {
        val decoded = json.decodeFromString(parts, old)
        assertTrue(decoded.all { (it as Part.ToolResult).extras.isEmpty() })
        assertEquals(old, json.encodeToString(parts, decoded))
    }

    @Test
    fun `pictures and reasons round-trip`() {
        val image = Part.Attachment("image-1.png", "image/png", "/files/connector-images/c/ab.png", "image-1.png", 1234, 800, 600)
        val result = Part.ToolResult(
            "t1", "mcp_call", "[Image 1: image-1.png, 800×600]",
            extras = listOf(ToolExtra.Picture(image)) + NotShownReason.entries.map { ToolExtra.PictureNotShown(it) },
        )
        val text = json.encodeToString(parts, listOf(result))
        assertEquals(listOf(result), json.decodeFromString(parts, text))
        assertTrue(""""extras":[{"kind":"picture","image":{"name":"image-1.png"""" in text, text)
        assertTrue("""{"kind":"picture_not_shown","reason":"STORAGE_FULL"}""" in text, text)
    }
}
