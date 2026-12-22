package dev.locus.core.data.mcp

import dev.locus.core.agent.tools.PreparedImage
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolExtra
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Connector pictures' private copies: kept per chat, kept across restarts, and swept only when no message shows them. */
class ConnectorImagesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun stop() = scope.cancel()

    private fun picture(seed: Int) = PreparedImage(Pictures.png(seed, seed) + ByteArray(seed), "image/png", seed, seed)

    /** Rows that say every chat in [chats] exists and the messages in [messages] remain; counts what was asked. */
    private class Rows(val chats: MutableSet<String> = mutableSetOf(), val messages: MutableList<String> = mutableListOf()) : KeptPictureRows {
        val existingCalls = AtomicInteger()
        val mentioningCalls = AtomicInteger()
        var fail: Exception? = null
        override suspend fun existing(chatIds: List<String>): Set<String> {
            existingCalls.incrementAndGet()
            fail?.let { throw it }
            return chatIds.filterTo(HashSet()) { it in chats }
        }
        override suspend fun mentioning(fragment: String): List<String> {
            mentioningCalls.incrementAndGet()
            fail?.let { throw it }
            return messages.filter { fragment in it }
        }
    }

    @Test
    fun `the same bytes give the same read-only file, and a new store after a restart keeps it`() = runBlocking {
        val root = tmp.newFolder("connector-images")
        val rows = Rows(chats = mutableSetOf("chat-1"))
        val first = assertNotNull(ConnectorImages(root, rows).save("chat-1", picture(3)))
        assertEquals(first, ConnectorImages(root, rows).save("chat-1", picture(3)))
        assertFalse(first.canWrite())
        // A restart: a new store over the same folder.
        val again = ConnectorImages(root, rows)
        assertEquals(0, again.sweep(atStart = true))
        assertTrue(first.isFile)
    }

    @Test
    fun `with no folder whose chat is gone, no message is read`() = runBlocking {
        val root = tmp.newFolder("connector-images")
        val rows = Rows(chats = mutableSetOf("chat-1"))
        val store = ConnectorImages(root, rows)
        store.save("chat-1", picture(4))
        assertEquals(0, store.sweep())
        assertEquals(1, rows.existingCalls.get())
        assertEquals(0, rows.mentioningCalls.get())
    }

    @Test
    fun `one scan of the messages for every folder whose chat is gone`() = runBlocking {
        val root = tmp.newFolder("connector-images")
        val rows = Rows()
        val store = ConnectorImages(root, rows)
        val a = assertNotNull(store.save("gone-a", picture(11)))
        val b = assertNotNull(store.save("gone-b", picture(12)))
        val c = assertNotNull(store.save("gone-c", picture(13)))
        // A fork's message still shows b's picture.
        rows.messages += """[{"path":"${b.path}"}]"""
        assertEquals(2, store.sweep())
        assertEquals(1, rows.mentioningCalls.get())
        assertFalse(a.exists() || c.exists())
        assertTrue(b.isFile)
    }

    @Test
    fun `a picture saved while the messages are read is never swept`() = runBlocking {
        val root = tmp.newFolder("connector-images")
        lateinit var store: ConnectorImages
        var saved: File? = null
        val rows = object : KeptPictureRows {
            override suspend fun existing(chatIds: List<String>) = emptySet<String>()
            override suspend fun mentioning(fragment: String): List<String> {
                // A tool writes for that chat id during the scan: the scan doesn't hold the lock, so this doesn't wait.
                saved = kotlinx.coroutines.withTimeout(5_000) { store.save("chat-1", picture(15)) }
                return emptyList()
            }
        }
        store = ConnectorImages(root, rows)
        val old = assertNotNull(store.save("chat-1", picture(14)))
        assertEquals(1, store.sweep())
        assertFalse(old.exists())
        assertTrue(assertNotNull(saved).isFile)
    }

    @Test
    fun `a database error deletes nothing`() = runBlocking {
        val root = tmp.newFolder("connector-images")
        val rows = Rows()
        val store = ConnectorImages(root, rows)
        val file = assertNotNull(store.save("gone-chat", picture(5)))
        rows.fail = IllegalStateException("disk I/O error")
        assertEquals(0, store.sweep())
        assertTrue(file.isFile)
        // The chat check passes, the message read fails: still nothing.
        val second = ConnectorImages(root, object : KeptPictureRows {
            override suspend fun existing(chatIds: List<String>) = emptySet<String>()
            override suspend fun mentioning(fragment: String): List<String> = throw IllegalStateException("database is locked")
        })
        assertEquals(0, second.sweep())
        assertTrue(file.isFile)
    }

    @Test
    fun `while a restore can still roll back, nothing is swept`() = runBlocking {
        val root = tmp.newFolder("connector-images")
        val rows = Rows()
        val file = assertNotNull(ConnectorImages(root, rows).save("gone-chat", picture(6)))
        val waiting = ConnectorImages(root, rows, restoreSettled = { false })
        assertEquals(0, waiting.sweep(atStart = true))
        assertTrue(file.isFile)
        assertEquals(0, rows.existingCalls.get())
    }

    @Test
    fun `at start the copies a death left half-written go`() = runBlocking {
        val root = tmp.newFolder("connector-images")
        val rows = Rows(chats = mutableSetOf("chat-1"))
        val store = ConnectorImages(root, rows)
        val kept = assertNotNull(store.save("chat-1", picture(7)))
        val leftover = File(kept.parentFile, ".abc.png.123.tmp").apply { writeText("half") }
        store.sweep()
        assertTrue(leftover.isFile)
        store.sweep(atStart = true)
        assertFalse(leftover.exists())
        assertTrue(kept.isFile)
    }

    @Test
    fun `a chat's space is bounded`() = runBlocking {
        val root = tmp.newFolder("connector-images")
        val store = ConnectorImages(root, Rows(), maxChatBytes = 100)
        assertNotNull(store.save("chat-1", picture(30)))
        assertNull(store.save("chat-1", picture(70)))
        // Bytes already kept take no more room.
        assertNotNull(store.save("chat-1", picture(30)))
        assertNull(store.save("../chat-1", picture(2)))
    }

    // ---- With the real repository: deletes, forks -----------------------------------------------

    private val g by lazy { TestGraph(scope) }

    /** A chat with one mcp_call result whose picture only the user sees, kept for it. */
    private suspend fun chatWithPicture(seed: Int): Pair<String, File> {
        val chat = g.conversations.create(null)
        val file = assertNotNull(g.connectorImages.save(chat.id, picture(seed)))
        val image = Part.Attachment("image-1.png", "image/png", file.path, "image-1.png", file.length(), seed, seed)
        g.conversations.appendUserMessage(chat.id, "Show me the chart")
        g.conversations.append(Message("a-${chat.id}", chat.id, Role.ASSISTANT, listOf(Part.ToolCall("c1", "mcp_call", "{}")), 2))
        g.conversations.append(
            Message("t-${chat.id}", chat.id, Role.TOOL, listOf(Part.ToolResult("c1", "mcp_call", "[Image 1]", extras = listOf(ToolExtra.Picture(image)))), 3),
        )
        return chat.id to file
    }

    @Test
    fun `a chat's pictures go with it`() = runBlocking {
        val (chat, file) = chatWithPicture(8)
        val (other, kept) = chatWithPicture(9)
        g.conversations.delete(chat)
        g.connectorImages.awaitSweeps()
        assertFalse(file.exists())
        assertFalse(file.parentFile.exists())
        assertTrue(kept.isFile, other)
    }

    @Test
    fun `an agent's chat takes its pictures with it`() = runBlocking {
        val id = g.externalAgents.create("claude-acp", projectId = null, hostId = null)
        val file = assertNotNull(g.connectorImages.save(id, picture(16)))
        val deleter = dev.locus.core.data.repository.ChatDeleter(
            g.conversations, g.runner, browser = null, drafts = null, external = g.externalAgents, appLock = null, connectorImages = g.connectorImages,
        )
        deleter.delete(id, external = true)
        g.connectorImages.awaitSweeps()
        assertFalse(file.exists())
    }

    @Test
    fun `a fork keeps the pictures after its source goes, and they go with the fork`() = runBlocking {
        val (source, file) = chatWithPicture(10)
        val fork = assertNotNull(g.conversations.fork(source, "t-$source", inclusive = true))
        g.conversations.delete(source)
        g.connectorImages.awaitSweeps()
        assertTrue(file.isFile, "the fork's copied result still shows it")
        g.conversations.delete(fork.id)
        g.connectorImages.awaitSweeps()
        assertFalse(file.exists())
        assertFalse(file.parentFile.exists())
    }
}
