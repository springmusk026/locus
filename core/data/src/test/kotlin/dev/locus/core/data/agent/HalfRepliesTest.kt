package dev.locus.core.data.agent

import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The files half-written replies are kept in ([HalfReplies]), and what one turn asks of them ([HalfTurn]). */
class HalfRepliesTest {
    private val dir: File = Files.createTempDirectory("locus-half").toFile()
    private val reports = mutableListOf<String>()

    /** File work that waits, as on a thread that is behind; [caughtUp] does it. */
    private val waiting = ArrayDeque<Runnable>()
    private val store = HalfReplies(dir, waiting::add) { title, details -> reports += "$title: $details" }

    private fun caughtUp() {
        while (waiting.isNotEmpty()) waiting.removeFirst().run()
    }

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun user(id: String, text: String = "Hi") = Message(id, "c", Role.USER, listOf(Part.Text(text)), 1)

    private val asked = listOf(user("u1"))

    private suspend fun restored(history: List<Message>? = asked) = HalfReplies(dir) { title, details -> reports += "$title: $details" }.restore { history }

    @Test
    fun `text that streamed is there after a restart, and only the latest is written`() = runTest {
        val turn = store.turn("c", asked, shows = null, saved = true)
        turn.streamed("The answer")
        turn.save()
        turn.streamed("The answer is")
        turn.save()
        assertEquals(emptyList(), dir.list().orEmpty().toList(), "nothing is written where the text streams")
        caughtUp()
        assertEquals(mapOf("c" to HalfReply("The answer is", "u1")), restored())
        assertEquals(listOf("c.json"), dir.list()?.toList())
    }

    @Test
    fun `a stored message takes the file with it, also when a save was still waiting`() = runTest {
        val turn = store.turn("c", asked, shows = null, saved = true)
        turn.streamed("The answer")
        turn.save()
        turn.stored("a1")
        turn.save()
        caughtUp()
        assertEquals(null, turn.half)
        assertEquals(emptyList(), dir.list().orEmpty().toList())
    }

    @Test
    fun `the longest attempt is kept, and is only replaced while the reply is written again`() {
        val turn = store.turn("c", asked, shows = null, saved = true)
        turn.startedOver("A long first attempt")
        assertEquals(HalfReply("A long first attempt", "u1", replaced = true), turn.half)
        turn.startedOver("Short")
        assertEquals("A long first attempt", turn.half?.text)
        turn.startedOver("")
        turn.ended("Shorter")
        assertEquals(HalfReply("A long first attempt", "u1", replaced = false), turn.half)
    }

    @Test
    fun `a chat that went on, or is gone, has no use for it`() = runTest {
        suspend fun left(history: List<Message>?): Map<String, HalfReply> {
            store.save(SavedHalfReply("c", "u1", "The answer ${history?.size}"))
            caughtUp()
            return restored(history).also { if (it.isEmpty()) assertEquals(emptyList(), dir.list()?.toList()) }
        }
        assertEquals(emptyMap(), left(null))
        assertEquals(emptyMap(), left(asked + user("u2")))
        assertEquals(emptyMap(), left(asked + Message("a1", "c", Role.ASSISTANT, listOf(Part.Text("Whole.")), 2)))
        // What Locus notes by itself doesn't move the chat on.
        val note = user("n1", ModeNote.wrap("The user undid a change."))
        val report = Message("r1", "c", Role.USER, listOf(Part.Text("[sub-agent report] Researcher finished"), Part.Text(ModeNote.result("42"))), 3)
        assertEquals(setOf("c"), left(asked + note + report).keys)
        assertEquals(setOf("r1", "n1", "u1"), HalfReply.places(asked + note + report))
    }

    @Test
    fun `a chat that can't be read now hides no other's text, and keeps its file`() = runTest {
        store.save(SavedHalfReply("bad", "u1", "Later"))
        store.save(SavedHalfReply("c", "u1", "The answer"))
        caughtUp()
        val back = HalfReplies(dir).restore { id -> if (id == "bad") throw java.io.IOException("busy") else asked }
        assertEquals(mapOf("c" to HalfReply("The answer", "u1")), back)
        assertEquals(setOf("bad.json", "c.json"), dir.list()?.toSet())
    }

    @Test
    fun `an empty message moves the text's place, on disk too`() = runTest {
        val turn = store.turn("c", asked, shows = null, saved = true)
        turn.startedOver("The answer")
        turn.movedAfter("a1")
        turn.save()
        caughtUp()
        assertEquals(HalfReply("The answer", "a1", replaced = true), turn.half)
        assertEquals(mapOf("c" to HalfReply("The answer", "a1")), restored(asked + Message("a1", "c", Role.ASSISTANT, emptyList(), 2)))
    }

    @Test
    fun `a file that can't be read is deleted, and its words aren't reported`() = runTest {
        File(dir, "c.json").writeText("""{"chatId":"c","after":"u1","text":"private words""")
        File(dir, "other.json").writeText("""{"chatId":"c","after":"u1","text":"private words"}""")
        File(dir, "c.json.tmp").writeText("private words")
        assertEquals(emptyMap(), restored())
        assertEquals(emptyList(), dir.list()?.toList())
        assertEquals(2, reports.size)
        assertFalse(reports.any { "private" in it }, reports.toString())
    }

    @Test
    fun `a full disk is reported once, without the words`() = runTest {
        dir.deleteRecursively()
        dir.writeText("not a folder")
        val turn = store.turn("c", asked, shows = null, saved = true)
        repeat(3) {
            turn.streamed("private words" + ".".repeat(it))
            turn.save()
            caughtUp()
        }
        assertEquals(1, reports.size)
        assertFalse("private" in reports.single())
        assertEquals("private words..", turn.also { it.ended("private words..") }.half?.text, "the screen still has it")
    }

    @Test
    fun `a deleted chat's file goes, and a run that ends later can't bring it back`() = runTest {
        val now = HalfReplies(dir)
        val turn = now.turn("c", asked, shows = null, saved = true)
        turn.streamed("The answer")
        turn.save()
        File(dir, "c.json.tmp").writeText("cut off")
        assertTrue(now.forget(listOf("c")))
        assertEquals(emptyList(), dir.list()?.toList())
        turn.streamed("The answer is")
        turn.ended("The answer is")
        assertEquals(emptyList(), dir.list()?.toList())
    }

    @Test
    fun `kept in memory only, nothing is ever written`() {
        val turn = store.turn("c", asked, shows = null, saved = false)
        turn.streamed("The answer")
        turn.save()
        turn.ended("The answer is")
        assertEquals("The answer is", turn.half?.text)
        assertTrue(waiting.isEmpty())
    }
}
