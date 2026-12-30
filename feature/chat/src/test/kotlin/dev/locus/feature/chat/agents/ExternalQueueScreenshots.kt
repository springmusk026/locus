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
