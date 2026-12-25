package dev.locus.core.data.agent

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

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
}
