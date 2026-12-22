package dev.locus.core.agent

import dev.locus.core.model.ConnectorPictures
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The room left for MCP servers' pictures ([ConnectorPictureBudget]) counts a parked step's results, once. */
class ConnectorPictureBudgetTest {
    private fun result(pictures: Int) = Part.ToolResult(
        "t$pictures", "mcp_call", "ok",
        images = List(pictures) { Part.Attachment("image-1.png", "image/png", "/files/connector-images/c/$it.png", "image-1.png", 100) },
    )

    private fun ConnectorPictureBudget.left(): Int = generateSequence { take(100) }.takeWhile { it }.count()

    @Test
    fun `a resumed step counts the results it already had, and only until the transcript holds them`() {
        val steps = ConnectorPictureBudget.Steps()
        val before = listOf(Message("u", "c", Role.USER, listOf(Part.Text("go")), 0))
        val done = listOf(result(18))
        steps.resume(done)
        assertEquals(2, steps.of(before).left())
        // The step's other calls share what's left: nothing.
        assertFalse(steps.of(before).take(100))
        // The next step: its transcript has the results, so they count once.
        val after = before + Message("t", "c", Role.TOOL, done, 0)
        assertEquals(ConnectorPictures.MAX_IN_CONTEXT - 18, steps.of(after).left())
    }

    @Test
    fun `other pictures take no room`() {
        val viewed = Part.ToolResult("v", "view_image", "ok", images = List(20) { Part.Attachment("a.png", "image/png", "/files/tool-images/$it.png", "a.png", 100) })
        assertTrue(ConnectorPictureBudget.after(emptyList(), listOf(viewed)).take(100))
    }
}
