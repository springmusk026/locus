package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.toByteArray
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Requests made outside a run (a side question, Compact now) follow the run's rule for MCP servers' pictures: only a
 * model known to see images gets them; another reads a note in their place, so its provider never refuses the request.
 */
class ConnectorPicturesOutsideRunsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun settings(model: String) = AppSettings(
        providers = listOf(ScriptedProvider.config.copy(model = model)), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private fun TestScope.graph(model: String) = TestGraph(backgroundScope, settings(model), dispatcher = StandardTestDispatcher(testScheduler))

    /** A chat whose connector step got a picture while its model could see it. */
    private suspend fun TestGraph.chatWithPicture(): String {
        val file = File(tmp.newFolder(), "connector-images/c/${"a".repeat(64)}.png").apply { parentFile.mkdirs(); writeBytes(byteArrayOf(1, 2, 3)) }
        val picture = Part.Attachment("image-1.png", "image/png", file.path, "image-1.png", 3, 8, 8)
        val chat = conversations.create(ScriptedProvider.config.id).id
        val parts = listOf(
            Role.USER to Part.Text("chart it"),
            Role.ASSISTANT to Part.ToolCall("t1", "mcp_call", "{}"),
            Role.TOOL to Part.ToolResult("t1", "mcp_call", "[Image 1: image-1.png, 8×8]", images = listOf(picture)),
            Role.ASSISTANT to Part.Text("Sales rose."),
        )
        // Now, so the tool result isn't old enough to be cleared (ColdClearing).
        val now = System.currentTimeMillis()
        parts.forEachIndexed { i, (role, part) -> conversations.append(Message("m$i", chat, role, listOf(part), now + i)) }
        return chat
    }

    private suspend fun TestGraph.sentBody(): String = requests.single { it.url.host == "llm.test" }.body.toByteArray().decodeToString()

    private suspend fun TestScope.sideQuestion(model: String): String {
        val g = graph(model)
        g.script(ScriptedProvider.text("June."))
        val chat = g.chatWithPicture()
        g.sideQuestions.ask(chat, "which month was best?")
        assertNull(g.sideQuestions.threads.first { it[chat]?.current?.done == true }.getValue(chat).current?.error)
        return g.sentBody()
    }

    @Test
    fun `a side question to a model that can't see images carries a note, not the picture`() = runTest {
        val body = sideQuestion("deepseek-chat")
        assertFalse("image_url" in body, body)
        assertTrue("Not sent to you: image-1.png" in body, body)
    }

    @Test
    fun `nor to a model Locus doesn't know`() = runTest { assertFalse("image_url" in sideQuestion("test-model")) }

    @Test
    fun `a model that sees images still gets it`() = runTest { assertTrue("image_url" in sideQuestion("gpt-4o")) }

    @Test
    fun `Compact now sends no picture to a model that can't see images`() = runTest {
        val g = graph("deepseek-chat")
        g.script(ScriptedProvider.text("They charted sales."))
        val chat = g.chatWithPicture()
        g.runner.compactNow(chat)
        g.runner.states.first { it[chat]?.running == false && g.requests.any { r -> r.url.host == "llm.test" } }
        val body = g.sentBody()
        assertFalse("image_url" in body, body)
        assertTrue("Not sent to you: image-1.png" in body, body)
        // The chat itself keeps the picture.
        assertEquals(1, g.conversations.history(chat).flatMap { it.toolResults }.sumOf { it.images.size })
    }
}
