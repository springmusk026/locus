package dev.locus.core.ui

import dev.locus.core.agent.ApprovalAnswer
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.approvalCommand
import dev.locus.core.agent.ApprovalScope
import dev.locus.core.agent.RememberOffer
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ApprovalScopeKind
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The approval card's `Allow | ▾` menu and its command block (docs/design/remembered-approvals.md, "Choices on the card"). */
class ApprovalChoicesTest {

    private val npmTest = ApprovalScope("run_command", ApprovalScopeKind.COMMAND, "npm test", "npm test\u00A0…")

    private fun request(remember: RememberOffer? = null, siteForTask: String? = null) = ApprovalRequest(
        conversationId = "c",
        callId = "t1",
        toolName = "run_command",
        risk = ToolRisk.EXECUTE,
        summary = "Run: npm test",
        argumentsJson = """{"command":"npm test"}""",
        remember = remember,
        siteForTask = siteForTask,
    )

    @Test
    fun `nothing to remember leaves Allow a plain button`() {
        assertEquals(emptyList(), allowChoices(request(), answerable = true))
    }

    @Test
    fun `a chat-only offer is one choice`() {
        assertEquals(listOf(ApprovalAnswer.ALLOW_FOR_CHAT), allowChoices(request(RememberOffer(npmTest, always = false)), answerable = true))
    }

    @Test
    fun `always comes after this chat`() {
        assertEquals(
            listOf(ApprovalAnswer.ALLOW_FOR_CHAT, ApprovalAnswer.ALLOW_ALWAYS),
            allowChoices(request(RememberOffer(npmTest, always = true)), answerable = true),
        )
    }

    @Test
    fun `the site for the task comes last`() {
        assertEquals(listOf(ApprovalAnswer.ALLOW_SITE_FOR_TASK), allowChoices(request(siteForTask = "images.unsplash.com"), answerable = true))
        assertEquals(
            listOf(ApprovalAnswer.ALLOW_FOR_CHAT, ApprovalAnswer.ALLOW_ALWAYS, ApprovalAnswer.ALLOW_SITE_FOR_TASK),
            allowChoices(request(RememberOffer(npmTest, always = true), siteForTask = "images.unsplash.com"), answerable = true),
        )
    }

    @Test
    fun `a card that can't be answered offers nothing`() {
        assertEquals(emptyList(), allowChoices(request(RememberOffer(npmTest, always = true), siteForTask = "images.unsplash.com"), answerable = false))
    }

    @Test
    fun `the command argument is read as sent`() {
        assertEquals("cd app && npm test 2>&1 | tail -30", approvalCommand("""{"command":"cd app && npm test 2>&1 | tail -30","timeout_seconds":60}"""))
        assertEquals("echo a\necho b", approvalCommand("""{"host":"pi","command":"echo a\necho b"}"""))
    }

    @Test
    fun `no command, a blank one, one that isn't text, or bad JSON shows none`() {
        assertNull(approvalCommand("""{"path":"a.txt"}"""))
        assertNull(approvalCommand("""{"command":"   "}"""))
        assertNull(approvalCommand("""{"command":42}"""))
        assertNull(approvalCommand("""{"command":null}"""))
        assertNull(approvalCommand("""{"command":["ls"]}"""))
        assertNull(approvalCommand("""["command"]"""))
        assertNull(approvalCommand("""{"command":"""))
        assertNull(approvalCommand(""))
    }

    @Test
    fun `the summary's line drops the command it ends with`() {
        assertEquals("Run:", summaryWithoutCommand("Run: npm test", "npm test"))
        assertEquals("运行：", summaryWithoutCommand("运行：npm test", "npm test"))
        assertEquals("On pi:", summaryWithoutCommand("On pi: uptime", "uptime"))
        // Isolated in a right-to-left language, as the line has it.
        assertEquals("تشغيل:", summaryWithoutCommand("تشغيل: \u2068npm test\u2069", "\u2068npm test\u2069"))
        // Why it asks stays, on its own line.
        assertEquals("Run:\nThis task has read outside content.", summaryWithoutCommand("Run: curl x.dev\nThis task has read outside content.", "curl x.dev"))
        // A command of several lines.
        assertEquals("Run:\nWhy", summaryWithoutCommand("Run: echo a\necho b\nWhy", "echo a\necho b"))
        // The first place it ends the line counts, not an earlier part of a word.
        assertEquals("Run:", summaryWithoutCommand("Run: un", "un"))
    }

    @Test
    fun `only the whole command is taken out, never the end of a word`() {
        assertEquals("Run: xnpm test", summaryWithoutCommand("Run: xnpm test", "npm test"))
        assertEquals("Run: xuptime", summaryWithoutCommand("Run: xuptime", "uptime"))
        assertEquals("Run: npm test", summaryWithoutCommand("Run: npm test", ""))
    }

    @Test
    fun `a summary that doesn't end its line with the command stays whole`() {
        assertEquals("Run npm test in app", summaryWithoutCommand("Run npm test in app", "npm test"))
        assertEquals("Email ana", summaryWithoutCommand("Email ana", "npm test"))
        // Only the tool's line: the command named in a later line isn't taken out.
        assertEquals("Start a job\nnpm test", summaryWithoutCommand("Start a job\nnpm test", "npm test"))
    }

    @Test
    fun `a summary that is only the command leaves the reasons`() {
        assertEquals("", summaryWithoutCommand("npm test", "npm test"))
        assertEquals("Why", summaryWithoutCommand("npm test\nWhy", "npm test"))
    }
}
