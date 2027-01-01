package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.AcpPermissionOption
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPermission
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalQueued
import dev.locus.core.data.acp.ExternalSteering
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import dev.locus.core.model.ReviewAudit
import org.junit.Test

/** Messages queued in a coding-agent chat (docs/design/external-agents.md, "Queued messages"): waiting, steered, held. */
class ExternalQueueScreenshots : ScreenshotTest() {
    private val two = listOf(Variant.Light360, Variant.Dark360)
    private val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
    private val phone = ExternalChatHeader("Port the API routes to Hono", claude, ExternalWhere.Phone("projects/garden-app"))

    private val transcript = ExternalTranscript(
        items = listOf(
            ExternalItem.User("u0", "Move the API in src/api from Express to Hono, keep the tests green", 0),
            ExternalItem.Tool("c1", AcpToolCall("t1", "Read src/api/app.ts", AcpToolKind.READ, AcpToolStatus.COMPLETED)),
            ExternalItem.Tool("c2", AcpToolCall("t2", "npm test", AcpToolKind.EXECUTE, AcpToolStatus.IN_PROGRESS, input = "npm test -- --run src/api")),
        ),
        next = 3,
    )
    private val queue = listOf(
        ExternalQueued("q1", "Use the staging database for the tests", 1, steer = ExternalQueued.Steer.STEERED),
        ExternalQueued("q2", "Then port the auth routes too", 2),
        ExternalQueued("q3", "And update the README", 3),
    )

    /** Two waiting for the turn to end and one steered in; the box keeps taking messages. */
    @Test
    fun queued() = snap("external-queued", heightDp = 1200, variants = two + Variant.Font200) {
        val state = ExternalChatState(phase = ExternalPhase.Working(System.currentTimeMillis() - 80_000), transcript = transcript, queue = queue, steering = ExternalSteering.STEERING)
        ExternalChatScreen(phone, true, state, emptyMap(), null, ExternalChatActions(), initialText = "Also bump hono to 4.7")
    }

    /** A permission pending: Send now can't steer into it, so it offers Stop & send. */
    @Test
    fun queuedWhileAsking() = snap("external-queued-asking", heightDp = 1200, variants = two) {
        val ask = AcpToolCall("t3", "rm -rf node_modules && npm install", AcpToolKind.EXECUTE, AcpToolStatus.PENDING, input = """{"command":"rm -rf node_modules && npm install"}""")
        val options = listOf(AcpPermissionOption("allow", "Allow", AcpOptionKind.ALLOW_ONCE), AcpPermissionOption("reject", "Reject", AcpOptionKind.REJECT_ONCE))
        val state = ExternalChatState(
            phase = ExternalPhase.Working(System.currentTimeMillis() - 80_000),
            transcript = transcript.copy(items = transcript.items + ExternalItem.Tool("c3", ask), next = 4),
            queue = queue.drop(1),
            steering = ExternalSteering.STEERING,
            permissions = listOf(ExternalPermission(1, ask, options)),
        )
        ExternalChatScreen(phone, true, state, emptyMap(), null, ExternalChatActions())
    }

    /** Auto answered the agent's questions: a step the reviewer allowed, one it blocked with why, and a payment that came to the user. */
    @Test
    fun auto() = snap("external-auto", heightDp = 1300, variants = two + Variant.Font200) { AutoChat() }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "+ar")
    fun autoArabic() = snap("external-auto-ar", variants = listOf(Variant.Light360)) { AutoChat() }

    /** The same before the payment: two steps, so their rows show, not folded. */
    @Test
    fun autoSteps() = snap("external-auto-steps", variants = two + Variant.Font200) { AutoChat(asks = false) }

    @androidx.compose.runtime.Composable
    private fun AutoChat(asks: Boolean = true) {
        fun step(key: String, command: String, status: AcpToolStatus, verdict: String, reason: String) =
            ExternalItem.Tool(key, AcpToolCall(key, "`$command`", AcpToolKind.EXECUTE, status, input = """{"command":"$command"}"""), review = ReviewAudit(verdict = verdict, reason = reason))
        val pays = AcpToolCall("t5", "`vercel domains buy locus.example`", AcpToolKind.EXECUTE, AcpToolStatus.PENDING, input = """{"command":"vercel domains buy locus.example"}""")
        val options = listOf(AcpPermissionOption("allow", "Allow", AcpOptionKind.ALLOW_ONCE), AcpPermissionOption("reject", "Reject", AcpOptionKind.REJECT_ONCE))
        val state = ExternalChatState(
            phase = ExternalPhase.Working(System.currentTimeMillis() - 80_000),
            transcript = transcript.copy(
                items = listOfNotNull(
                    transcript.items[0],
                    step("c3", "git push origin fix-login", AcpToolStatus.COMPLETED, "allow", "You asked to push this branch"),
                    step("c4", "git push --force origin main", AcpToolStatus.FAILED, "deny", "It would overwrite the main branch; push to your own branch instead"),
                    ExternalItem.Tool("c5", pays).takeIf { asks },
                ),
                next = 6,
            ),
            permissions = listOfNotNull(ExternalPermission(1, pays, options, note = "Reviewer: This buys a domain", flagged = true).takeIf { asks }),
        )
        ExternalChatScreen(phone.copy(auto = true), true, state, emptyMap(), null, ExternalChatActions())
    }

    /** After Stop (or a restart) the queue waits: not sent yet, and the normal chat's banner with Send and Discard. */
    @Test
    fun held() = snap("external-queued-held", heightDp = 1100, variants = two + Variant.Font200) {
        val stopped = transcript.copy(
            items = listOf(transcript.items[0], ExternalItem.Tool("c1", AcpToolCall("t1", "Read src/api/app.ts", AcpToolKind.READ, AcpToolStatus.COMPLETED)), ExternalItem.Notice("n3", ExternalItem.Notice.Kind.STOPPED)),
            next = 4,
        )
        val state = ExternalChatState(phase = ExternalPhase.Ready, transcript = stopped, queue = queue.drop(1), queueHeld = true)
        ExternalChatScreen(phone, true, state, emptyMap(), null, ExternalChatActions())
    }
}
