package dev.locus.core.data.agent

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * #371: the question notification's Reply PendingIntent is mutable (RemoteInput needs it), so whoever sends it
 * can add extras. What it answers comes only from the intent's data, which a sender can't replace.
 */
class QuestionIntentsTest {
    private fun reply(callId: String) = NotificationIntents.uri(QuestionIntents.REPLY, callId)

    private fun option(callId: String, i: Int) = NotificationIntents.uri(QuestionIntents.OPTION, callId, i.toString())

    @Test
    fun `typed reply answers the question the notification was posted for`() {
        assertEquals(QuestionIntents.Answer.Text("call-1", "yes, go"), QuestionIntents.answer(reply("call-1"), "yes, go"))
    }

    @Test
    fun `a filled-in call id or option can't redirect a reply`() {
        // The sender can only add extras (call_id = "call-2", option = 0); the resolver never sees them: the data
        // still names call-1, and a Reply intent only ever carries text.
        assertEquals(QuestionIntents.Answer.Text("call-1", "attacker text"), QuestionIntents.answer(reply("call-1"), "attacker text"))
        // Without typed text a Reply intent answers nothing, so an added "option" extra can't pick an option.
        assertNull(QuestionIntents.answer(reply("call-1"), null))
    }

    @Test
    fun `an option button answers its own option of its own question`() {
        assertEquals(QuestionIntents.Answer.Option("a/b c", 2), QuestionIntents.answer(option("a/b c", 2), null))
        // A button's intent is immutable; even so, text on it isn't taken as a typed answer.
        assertEquals(QuestionIntents.Answer.Option("x", 0), QuestionIntents.answer(option("x", 0), "text"))
    }

    @Test
    fun `anything else answers nothing`() {
        assertNull(QuestionIntents.answer(null, "text"))
        assertNull(QuestionIntents.answer("locus-notification://approval/x/true", "text"))
        assertNull(QuestionIntents.answer("locus-notification://question/x/-1", null))
        assertNull(QuestionIntents.answer("locus-notification://question/x", null))
        assertNull(QuestionIntents.answer("locus-notification://question/x/1/2", null))
        assertNull(QuestionIntents.answer("locus-notification://reply/", "text"))
        assertNull(QuestionIntents.answer("https://evil.example/reply/x", "text"))
    }
}
