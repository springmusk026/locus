package dev.locus.core.data.agent

import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UndoNotesTest {
    private val notes = UndoNotes()

    @Test
    fun `a chat's note is taken once, and only its own`() {
        notes.add("a", UndoNote(listOf("x")))
        notes.add("b", UndoNote(emptyList()))
        assertNull(notes.take("b"))
        assertEquals(UndoNote(listOf("x")), notes.take("a"))
        assertNull(notes.take("a"))
    }

    @Test
    fun `the latest undo of a file says how it is now`() {
        notes.add("a", UndoNote(listOf("x"), incomplete = listOf("y")))
        notes.add("a", UndoNote(listOf("y"), incomplete = listOf("x")))
        assertEquals(UndoNote(listOf("y"), incomplete = listOf("x")), notes.take("a"))
    }

    @Test
    fun `a note goes with what is sent once, and waits again when that fails, older than an undo made meanwhile`() = runTest {
        notes.add("a", UndoNote(listOf("x", "y")))
        assertFailsWith<IllegalStateException> {
            notes.telling("a") {
                notes.add("a", UndoNote(emptyList(), incomplete = listOf("y")))
                error("offline")
            }
        }
        assertEquals(UndoNote(listOf("x"), incomplete = listOf("y")), notes.take("a"))

        notes.add("a", UndoNote(listOf("x")))
        assertEquals("queued", notes.telling("a", reached = { false }) { "queued" })
        assertEquals("[Locus: the user undid your changes to x. Read those files again before you change them.]", notes.telling("a") { it })
        assertNull(notes.telling("a") { it })
    }

    @Test
    fun `the agent is told apart which files didn't go back whole`() {
        val note = UndoNote(listOf("a.md"), listOf("b.md")).forAgent()
        assertTrue("undid your changes to a.md." in note && "tried to put back b.md" in note, note)
        assertFalse("undid" in UndoNote(emptyList(), listOf("b.md")).forAgent())
    }

    @Test
    fun `a note given back goes before a newer one, and waits again when that send fails`() = runTest {
        notes.giveBack("a", "[older]")
        notes.giveBack("a", "[older]")
        notes.add("a", UndoNote(listOf("x")))
        val both = "[older]\n\n" + UndoNote(listOf("x")).forAgent()
        assertEquals(both, notes.telling("a", reached = { false }) { it })
        assertEquals(both, notes.telling("a") { it })
        assertNull(notes.telling("a") { it })
    }
}
