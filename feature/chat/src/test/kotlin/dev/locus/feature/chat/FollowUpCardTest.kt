package dev.locus.feature.chat

import dev.locus.core.data.tasks.NoNews
import dev.locus.core.model.FollowUp
import dev.locus.core.model.FollowUps
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.RanAnyway
import dev.locus.core.model.Role
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A follow-up in the transcript: its card where it was set, and its own run as a turn without a user bubble. */
class FollowUpCardTest {
    private val args = """{"reason":"See if the parcel has arrived","check":"Look it up.","at":"2026-11-11T09:00"}"""

    private fun call(result: Part.ToolResult?) = listOfNotNull(
        Message("u1", "c", Role.USER, listOf(Part.Text("Where is my parcel?")), 0),
        Message("a1", "c", Role.ASSISTANT, listOf(Part.Text("On its way."), Part.ToolCall("t1", FollowUps.TOOL, args)), 1),
        result?.let { Message("r1", "c", Role.TOOL, listOf(it), 2) },
    )

    private val set = call(Part.ToolResult("t1", FollowUps.TOOL, "Follow-up set. ${FollowUps.idNote("f-1")}"))

    private val run = listOf(
        Message(
            "u2", "c", Role.USER,
            listOf(
                Part.Text(ModeNote.wrap(FollowUps.note("Rules."))),
                Part.Text(ModeNote.result(FollowUps.checkPart(FollowUp("f-1", "c", 0, "See if the parcel has arrived", "Look it up.", 0)))),
            ),
            3,
        ),
        Message("a2", "c", Role.ASSISTANT, listOf(Part.Text("Still on its way.\n${NoNews.MARKER}")), 4),
    )

    @Test
    fun `a set follow-up becomes a card under its turn, and a refused or unanswered one doesn't`() {
        val items = transcriptItems(set)
        val card = items.filterIsInstance<ChatItem.FollowUpSet>().single()
        assertEquals("f-1" to "See if the parcel has arrived", card.id to card.reason)
        assertTrue(transcriptItems(call(Part.ToolResult("t1", FollowUps.TOOL, "Not allowed", isError = true))).none { it is ChatItem.FollowUpSet })
        assertTrue(transcriptItems(call(null)).none { it is ChatItem.FollowUpSet })
    }

    @Test
    fun `one the user ran anyway has its card in the turn of its result`() {
        val blocked = call(Part.ToolResult("t1", FollowUps.TOOL, "Blocked", isError = true))
        val result = Part.Text(ModeNote.result(RanAnyway(FollowUps.TOOL, "t1", isError = false, "Follow-up set. ${FollowUps.idNote("f-1")}").note()))
        val reply = Message("a2", "c", Role.ASSISTANT, listOf(Part.Text("I'll look again.")), 4)
        listOf(ModeNote.wrap(ModeNote.ranAnyway("Set a follow-up")), "Run anyway: Set a follow-up").forEach { head ->
            val items = transcriptItems(blocked + Message("n1", "c", Role.USER, listOf(Part.Text(head), result), 3) + reply)
            val card = items.filterIsInstance<ChatItem.FollowUpSet>().single()
            assertEquals("f-1" to "See if the parcel has arrived", card.id to card.reason)
            assertEquals(card, items.last())
            assertEquals(items.size, items.map { it.key }.toSet().size)
        }
    }

    @Test
    fun `its run starts with a line that says what it looks at, without a bubble or the marker for Locus`() {
        val items = transcriptItems(set + run)
        assertEquals(listOf("Where is my parcel?"), items.filterIsInstance<ChatItem.User>().map { it.text })
        val note = items.filterIsInstance<ChatItem.Note>().single { it.followUp }
        assertEquals("See if the parcel has arrived", note.text)
        assertFalse(note.byModel)
        val reply = items.filterIsInstance<ChatItem.Assistant>().last()
        assertEquals("Still on its way.", reply.text.trim())
        assertTrue(items.indexOf(note) < items.indexOf(reply))
        assertFalse(reply.nothingNew)
    }

    @Test
    fun `a reply of only the marker is said in the app's language`() {
        val items = transcriptItems(set + run.dropLast(1) + Message("a2", "c", Role.ASSISTANT, listOf(Part.Text(NoNews.MARKER)), 4))
        assertTrue(items.filterIsInstance<ChatItem.Assistant>().last().nothingNew)
        val exported = ChatExport.markdown("Parcel", 0, items, words = ExportWords(nothingNew = "Nichts Neues."))
        assertTrue("Nichts Neues." in exported && NoNews.NO_NEWS_TEXT !in exported, exported)
        // The same words in the user's own turn are the model's.
        val own = listOf(Message("u", "c", Role.USER, listOf(Part.Text("Any news?")), 0), Message("a", "c", Role.ASSISTANT, listOf(Part.Text(NoNews.NO_NEWS_TEXT)), 1))
        assertFalse(transcriptItems(own).filterIsInstance<ChatItem.Assistant>().single().nothingNew)
    }
}
