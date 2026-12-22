package dev.locus.core.model

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A connector's files and links are stored with the result, so they are there again after Locus restarts. */
class ConnectorFileExtrasTest {
    // The same settings as the database's (core/data ConversationRepository.json).
    private val json = Json { ignoreUnknownKeys = true; classDiscriminator = "kind" }
    private val parts = ListSerializer(Part.serializer())

    @Test
    fun `files, refusals and links round-trip through the stored JSON`() {
        val result = Part.ToolResult(
            "t1", "mcp_call", "[File 1: q3.pdf (PDF, 1.0 KB), saved to inbox/connectors/docs/q3.pdf]",
            extras = listOf(
                ToolExtra.File("q3.pdf", "application/pdf", "/w/inbox/connectors/docs/q3.pdf", "inbox/connectors/docs/q3.pdf", 1024, "PDF"),
                ToolExtra.File("r.html.txt", "text/plain", "/w/r.html.txt", "r.html.txt", 10, "HTML (kept as text)", claimed = "r.pdf"),
                ToolExtra.Link("https://docs.example.com/a", "Spec", "docs.example.com", "text/html", 2048),
                ToolExtra.Link("file:///etc/passwd", "Local"),
                ToolExtra.LinksNotShown(2),
            ) + FileRefusal.entries.map { ToolExtra.FileNotSaved(it) },
        )
        val text = json.encodeToString(parts, listOf(result))
        assertEquals(listOf(result), json.decodeFromString(parts, text))
        assertTrue("""{"kind":"file","name":"q3.pdf"""" in text, text)
        assertTrue("""{"kind":"file_not_saved","reason":"READ_ONLY"}""" in text, text)
        assertTrue("""{"kind":"link","url":"file:///etc/passwd","label":"Local"}""" in text, text)
    }
}
