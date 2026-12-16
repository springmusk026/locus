package dev.locus.core.data.attention

import dev.locus.core.data.acp.AcpElicitAnswer
import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitOption
import dev.locus.core.data.acp.AcpElicitValue
import dev.locus.core.data.acp.AcpElicitation
import dev.locus.core.data.attention.AttentionFixtures.choiceForm
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a coding agent's question offers on its notification. */
class QuestionRepliesTest {
    private fun form(vararg fields: AcpElicitField) = AcpElicitation(AcpElicitation.Mode.FORM, "?", sessionId = "s1", fields = fields.toList())
    private val options3 = listOf(AcpElicitOption("a", "A"), AcpElicitOption("b", "B"), AcpElicitOption("c", "C"))

    @Test
    fun `Claude's question gets two choices and Reply`() {
        val request = choiceForm()
        val replies = QuestionReplies.of(request)
        assertEquals(2, replies.buttons)
        assertEquals("question_0_custom", replies.reply?.name)
        assertTrue(replies.allButtons)
        assertEquals(AcpElicitAnswer.Accept(mapOf("question_0" to AcpElicitValue.Text("sqlite"))), replies.choose(request, 1))
        assertEquals(AcpElicitAnswer.Accept(mapOf("question_0_custom" to AcpElicitValue.Text("MySQL"))), replies.reply(request, "  MySQL "))
        assertNull(replies.choose(request, 5))
    }

    @Test
    fun `three options and no text field are three buttons, with Reply only two fit`() {
        assertEquals(3, QuestionReplies.of(form(AcpElicitField.Choice("c", required = true, options = options3))).buttons)
        val both = QuestionReplies.of(form(AcpElicitField.Choice("c", options = options3), AcpElicitField.Text("t")))
        assertEquals(2, both.buttons)
        assertFalse(both.allButtons)
    }

    @Test
    fun `a required choice with a text field, or anything else required, opens the chat instead`() {
        // Reply alone would leave the required choice empty; a button would leave the required text empty.
        val required = QuestionReplies.of(form(AcpElicitField.Choice("c", required = true, options = options3), AcpElicitField.Text("t", required = true)))
        assertNull(required.reply)
        assertNull(required.choice)
        assertTrue(QuestionReplies.of(form(AcpElicitField.Number("n", required = true))).let { it.choice == null && it.reply == null })
        assertTrue(QuestionReplies.of(form(AcpElicitField.Text("a"), AcpElicitField.Text("b"))).let { it.choice == null && it.reply == null })
        // A required switch with a default is fine: the default goes along.
        val withDefault = form(AcpElicitField.Bool("ok", required = true, default = AcpElicitValue.Bool(true)), AcpElicitField.Text("t", required = true))
        val r = QuestionReplies.of(withDefault)
        assertEquals(AcpElicitAnswer.Accept(mapOf("ok" to AcpElicitValue.Bool(true), "t" to AcpElicitValue.Text("yes"))), r.reply(withDefault, "yes"))
    }

    @Test
    fun `a reply the form refuses isn't sent`() {
        val request = form(AcpElicitField.Text("t", required = true, maxLength = 3))
        val replies = QuestionReplies.of(request)
        assertNull(replies.reply(request, "too long"))
        assertNull(replies.reply(request, "   "))
    }

    @Test
    fun `a link or a form Locus can't show has nothing to answer from the notification`() {
        val link = AcpElicitation(AcpElicitation.Mode.URL, "Sign in", sessionId = "s1", url = "https://a.example", elicitationId = "e")
        assertEquals(QuestionReplies(), QuestionReplies.of(link))
        assertEquals(QuestionReplies(), QuestionReplies.of(form().copy(unsupported = listOf("x"))))
    }
}
