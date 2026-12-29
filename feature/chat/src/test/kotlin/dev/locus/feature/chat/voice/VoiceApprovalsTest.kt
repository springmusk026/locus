package dev.locus.feature.chat.voice

import dev.locus.core.agent.ApprovalFlag
import dev.locus.core.agent.ApprovalOrigin
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.model.ToolRisk
import org.junit.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VoiceApprovalsTest {

    private fun request(flags: Set<ApprovalFlag>? = emptySet(), note: String? = null, summary: String = "Write `notes.md`") =
        ApprovalRequest("chat", "c1", "write_file", ToolRisk.WRITE, summary, "{}", reviewerNote = note, flags = flags, lineSaysAll = true)

    @Test
    fun `only a plain Ask request may be answered by voice`() {
        assertNull(VoiceApprovals.tapReason(request()))
        assertTrue(VoiceApprovals.voiceAllowed(request()))
    }

    @Test
    fun `taint, the reviewer, payment-like confirmation, scope and unknown flags refuse voice`() {
        assertTrue("outside content" in VoiceApprovals.tapReason(request(setOf(ApprovalFlag.TAINTED)))!!)
        assertTrue("reviewer" in VoiceApprovals.tapReason(request(note = "Risky"))!!)
        assertTrue("payment" in VoiceApprovals.tapReason(request(setOf(ApprovalFlag.MUST_CONFIRM)))!!)
        assertNotNull(VoiceApprovals.tapReason(request(setOf(ApprovalFlag.SKILL_SCOPE))))
        assertNotNull(VoiceApprovals.tapReason(request(setOf(ApprovalFlag.ESCALATED))))
        assertNotNull(VoiceApprovals.tapReason(request(flags = null)))
        // The reviewer wins even on an otherwise plain request.
        assertFalse(VoiceApprovals.voiceAllowed(request(emptySet(), note = "Looks odd")))
    }

    @Test
    fun `a memory save or forget needs a look at the card, even as a plain Ask`() {
        val change = dev.locus.core.agent.MemoryChange(dev.locus.core.agent.MemoryChange.Kind.NEW, "coffee", summary = "Likes oat milk", content = "Oat milk, no sugar.")
        val save = ApprovalRequest(
            "chat", "m1", "memory_save", ToolRisk.WRITE, "Remember “coffee”", "{}", flags = emptySet(),
            preview = dev.locus.core.agent.ApprovalPreview(emptyList(), memory = change),
        )
        val forget = ApprovalRequest("chat", "m2", "memory_forget", ToolRisk.WRITE, "Forget “coffee”", "{}", flags = emptySet())
        for (request in listOf(save, forget, save.copy(flags = setOf(ApprovalFlag.TAINTED)))) {
            assertFalse(VoiceApprovals.voiceAllowed(request))
            assertTrue("on the screen" in VoiceApprovals.tapReason(request)!!)
            assertTrue(VoiceApprovals.tapPrompt(request, VoiceApprovals.tapReason(request)!!).endsWith("Tap Allow or Deny on the screen."))
        }
        // Any other tool's plain Ask is still voice's to answer.
        assertTrue(VoiceApprovals.voiceAllowed(request()))
    }

    @Test
    fun `what isn't said aloud whole needs a tap, whatever is answered`() {
        val more = listOf(
            request(summary = "Write notes.md\nand delete the rest"),
            request(summary = "Open https://example.com/pay?to=mallory"),
            request().copy(lineSaysAll = false),
            command("ls > notes"), command("ls; reboot"), command("ls -la"), command("ls\nreboot"), command("echo \u0024HOME"), command("cat notes.md"),
            request(summary = "Set the limit to -5"), request(summary = "Set it to a;b"), request(summary = "Merge a > b"), request(summary = "Open ~ notes"),
            // Letters no voice says and no eye sees.
            command("rm\u3164x"), command("rm\uFFA0x"), command("rm\u200Bx"), request(summary = "Write note\u3164s"),
        )
        for (request in more) {
            assertTrue("more to read" in VoiceApprovals.tapReason(request)!!, request.summary)
            assertFalse(VoiceApprovals.voiceAllowed(request))
        }
        for (plain in listOf(command("npm test"), request(summary = "Write “notes.md”."), request(summary = "Turn on the well-known lamp, please"))) assertTrue(VoiceApprovals.voiceAllowed(plain), plain.summary)
    }

    private fun command(command: String) =
        request(summary = "Run: $command").copy(argumentsJson = JsonObject(mapOf("command" to JsonPrimitive(command))).toString())

    @Test
    fun `the prompt reads the summary without markdown, and names a helper`() {
        assertEquals("Locus wants to: Write notes.md. Say allow, or deny.", VoiceApprovals.askPrompt(request()))
        val helper = request().copy(origin = ApprovalOrigin("a1", "Researcher #2"))
        assertTrue(VoiceApprovals.spokenSummary(helper).startsWith("Researcher #2 wants to:"))
        // Only the first line: the confirmation reasons under it aren't read as the action.
        assertEquals("Locus wants to: Send it", VoiceApprovals.spokenSummary(request(summary = "Send it\nThis task has read web_read")))
    }

    @Test
    fun `allow and deny phrases`() {
        for (yes in listOf("yes", "Allow", "yeah allow it", "OK", "go ahead", "approve", "sure.")) {
            assertEquals(VoiceReply.ALLOW, VoiceApprovals.parse(yes, confirming = false), yes)
        }
        for (no in listOf("no", "deny", "Don't allow", "do not allow it", "cancel", "nope", "never allow that", "don’t")) {
            assertEquals(VoiceReply.DENY, VoiceApprovals.parse(no, confirming = false), no)
        }
    }

    @Test
    fun `mixed, empty or long answers are unclear`() {
        assertEquals(VoiceReply.UNCLEAR, VoiceApprovals.parse("yes no", confirming = false))
        assertEquals(VoiceReply.UNCLEAR, VoiceApprovals.parse("", confirming = false))
        assertEquals(VoiceReply.UNCLEAR, VoiceApprovals.parse("banana", confirming = false))
        assertEquals(VoiceReply.UNCLEAR, VoiceApprovals.parse("yes I was wondering whether you could explain what that does", confirming = false))
    }

    @Test
    fun `the confirm step needs the word confirm`() {
        assertEquals(VoiceReply.CONFIRM, VoiceApprovals.parse("confirm", confirming = true))
        assertEquals(VoiceReply.CONFIRM, VoiceApprovals.parse("Yes, confirmed.", confirming = true))
        assertEquals(VoiceReply.UNCLEAR, VoiceApprovals.parse("yes", confirming = true))
        assertEquals(VoiceReply.UNCLEAR, VoiceApprovals.parse("allow", confirming = true))
        assertEquals(VoiceReply.DENY, VoiceApprovals.parse("no", confirming = true))
        assertEquals(VoiceReply.DENY, VoiceApprovals.parse("do not confirm", confirming = true))
    }

    @Test
    fun `an approval is only the words for it`() {
        for (yes in listOf("yes, please allow it", "I approve that", "OK do it now", "go ahead and allow it")) {
            assertEquals(VoiceReply.ALLOW, VoiceApprovals.parse(yes, confirming = false), yes)
        }
        for (confirm in listOf("I confirm", "Yes, I confirm it.", "confirm please", "OK, confirmed")) {
            assertEquals(VoiceReply.CONFIRM, VoiceApprovals.parse(confirm, confirming = true), confirm)
        }
        for (other in listOf("yes banana", "banana allow it", "redo it", "confirm the banana", "banana confirm")) {
            for (confirming in listOf(false, true)) assertEquals(VoiceReply.UNCLEAR, VoiceApprovals.parse(other, confirming), other)
        }
    }

    /** The words the Arabic strings give (`chat_voice_answer_*`), as [voiceWords] reads them. */
    private val arabic = VoiceAnswers() + VoiceAnswers(
        yes = words("نعم أجل موافق موافقة أوافق اسمح"), yesPhrases = emptySet(), confirms = words("أؤكد تأكيد"),
        negations = words("لا كلا ارفض أرفض إلغاء غير ليس لن لم"), negators = words("لا غير ليس لن لم"),
    )

    private fun words(list: String) = list.split(' ').map(VoiceAnswers::normalize).toSet()

    private fun arabic(said: String, confirming: Boolean = false) = VoiceApprovals.parse(said, confirming, arabic)

    @Test
    fun `an Arabic yes is understood however it is spelled`() {
        for (yes in listOf("نعم", "نَعَم.", "موافق", "موافقة", "موافقه", "أوافق", "اوافق", "أنا موافق", "نعم، من فضلك", "موافق على ذلك", "نـعـم", "\u200Fنعم")) {
            assertEquals(VoiceReply.ALLOW, arabic(yes), yes)
        }
        for (confirm in listOf("أؤكد", "اؤكد", "نعم، أؤكد", "تأكيد", "تاكيد")) assertEquals(VoiceReply.CONFIRM, arabic(confirm, confirming = true), confirm)
        assertEquals(VoiceReply.UNCLEAR, arabic("نعم", confirming = true))
    }

    @Test
    fun `an Arabic no, or one inside a longer answer, never approves`() {
        for (no in listOf("لا", "لأ", "كلا", "غير موافق", "أنا غير موافق على ذلك", "لا أوافق", "لا، لا أوافق", "لن أوافق", "لست... لا", "إلغاء", "الغاء")) {
            assertEquals(VoiceReply.DENY, arabic(no), no)
        }
        // Words the lists don't have, or a yes and a no together: asked again.
        for (unclear in listOf("نعم لا", "موافق؟ لا", "ولا موافق", "لست موافقا", "بدون موافقة", "موافق لو سمحت لي أن أراه", "ربما نعم", "نعم ولكن انتظر")) {
            for (confirming in listOf(false, true)) {
                val reply = arabic(unclear, confirming)
                assertTrue(reply == VoiceReply.UNCLEAR || reply == VoiceReply.DENY, "$unclear: $reply")
            }
        }
    }

    @Test
    fun `barge-in needs two words that aren't Locus's own`() {
        assertFalse(BargeIn.interrupts("allow", "Say allow, or deny."))
        assertFalse(BargeIn.interrupts("sunny today", "It is sunny today."))
        assertFalse(BargeIn.interrupts("okay", "It is sunny today."))
        assertTrue(BargeIn.interrupts("wait stop", "It is sunny today."))
    }
}
