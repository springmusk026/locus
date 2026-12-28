package dev.locus.core.data.agent

import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What startup recovery keeps between starts ([RecoveredChats]); the recovery itself is in [StartupRecoveryTest]. */
class RecoveredChatsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val file by lazy { File(tmp.root, RecoveredChats.FILE) }

    /** One start over [ends] (chat to its last message): the chats read in full. */
    private suspend fun start(vararg ends: Pair<String, String?>): List<String> {
        val read = mutableListOf<String>()
        val chats = RecoveredChats(file).apply { load() }
        for ((chat, leaf) in ends) chats.recover(chat, leaf, known = {}) { read += chat; if (chat == "answered") null else true }
        chats.save()
        return read
    }

    @Test
    fun `only a chat with the same end isn't read again, and one recovery changed is`() = runTest {
        assertEquals(listOf("a", "b", "answered"), start("a" to "1", "b" to "2", "answered" to "3", "empty" to null))
        assertEquals(listOf("b", "answered"), start("a" to "1", "b" to "9", "answered" to "4"))
        // Not there at one start (finished, or in the undo window): read once more when it's back.
        assertEquals(emptyList(), start("a" to "1"))
        assertEquals(listOf("b"), start("a" to "1", "b" to "9"))
    }

    @Test
    fun `a deleted chat leaves nothing here, even deleted before or while a start recovers`() = runTest {
        start("a" to "1", "b" to "2")
        // This process hasn't read the file yet.
        val chats = RecoveredChats(file)
        assertTrue(chats.forget(listOf("a")))
        assertFalse("a\t" in file.readText())
        chats.load()
        chats.recover("b", "2", known = {}) { true }
        assertTrue(chats.forget(listOf("b")))
        chats.save()
        assertEquals("", file.readText())
    }

    @Test
    fun `lines that make no sense, or from other rules, are read again`() = runTest {
        file.writeText("1\ta\t1\ttrue\n0\tb\t2\ttrue\n1\tc\t3\tperhaps\nx\n\n1\td")
        assertEquals(listOf("b", "c", "d"), start("a" to "1", "b" to "2", "c" to "3", "d" to "4"))
    }
}
