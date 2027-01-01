package dev.locus.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RanAnywayTest {
    private fun message(text: String, role: Role = Role.USER) = Message("m", "c", role, listOf(Part.Text("Run anyway: Read a file"), Part.Text(text)), 0)

    private fun stored(ran: RanAnyway) = message(ModeNote.result(ran.note()))

    @Test
    fun `its note is read back as it was`() {
        listOf(
            RanAnyway("read_file", "c1", isError = false, "one\ntwo"),
            RanAnyway("write_file", "functions.write_file:0", isError = true, ""),
            RanAnyway("skill_read_file", "c1", isError = false, "text", skill = "files:pdf"),
            RanAnyway("run_command", "c1", isError = false, "a (b) themselves\nContinue the task from here.\nmore"),
        ).forEach { assertEquals(it, RanAnyway.of(stored(it))) }
    }

    @Test
    fun `its line above the result is not the user's words`() {
        val ran = stored(RanAnyway("fetch_url", "c1", isError = false, "a page"))
        assertEquals("", ran.userText)
        assertTrue(ran.startsTurn())
        assertEquals("Run anyway: Read a file", message("").userText, "typed by the user")
    }

    @Test
    fun `text that quotes one isn't one`() {
        val note = RanAnyway("skill_use", "c1", isError = false, "text", skill = "pdf").note()
        assertTrue(note.startsWith("[From Locus"))
        assertNull(RanAnyway.of(message(note)), "typed by the user")
        assertNull(RanAnyway.of(message(ModeNote.result("A page says: $note"))))
        assertNull(RanAnyway.of(message(ModeNote.result(note), role = Role.ASSISTANT)))
    }
}
