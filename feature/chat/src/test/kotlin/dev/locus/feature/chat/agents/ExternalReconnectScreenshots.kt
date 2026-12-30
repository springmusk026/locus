package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalCutOff
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalProblem
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test

/** An SSH agent chat whose connection dropped (docs/design/external-agents.md, "When the SSH connection drops"): reconnecting, the cut turn's banner, given up. */
class ExternalReconnectScreenshots : ScreenshotTest() {
    private val variants = listOf(Variant.Light360, Variant.Dark360, Variant.Font200)
    private val codex = AgentCatalog.builtIn.first { it.id == "codex-acp" }
    private val mac = ExternalChatHeader("Why is the build slow?", codex, ExternalWhere.Ssh("h1", "mac-mini", "/Users/sam/garden-app"))
    private val query = "Why is the build slow? Fix what you can."

    private val cut = ExternalTranscript(
        listOf(
            ExternalItem.User("u0", query, 0),
            ExternalItem.Agent("a1", "Gradle's configuration cache is off, so every build configures all 31 modules again. I'll turn it on."),
            ExternalItem.Tool("c2", AcpToolCall("t1", "Edit gradle.properties", AcpToolKind.EDIT, AcpToolStatus.FAILED)),
            ExternalItem.Notice("n3", ExternalItem.Notice.Kind.DROPPED),
        ),
        next = 4,
        ended = true,
    )

    @Test
    fun reconnecting() = snap("external-reconnecting", heightDp = 1100, variants = variants) {
        val state = ExternalChatState(phase = ExternalPhase.Connecting(ExternalPhase.Connecting.Step.RECONNECTING), transcript = cut, cutOff = ExternalCutOff(query))
        ExternalChatScreen(mac, true, state, emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun cutOff() = snap("external-cut-off", heightDp = 1200, variants = variants) {
        val back = cut.copy(
            items = cut.items.map { if (it is ExternalItem.Tool) it.copy(call = it.call.copy(status = AcpToolStatus.COMPLETED)) else it } +
                ExternalItem.Agent("a4", "Turned on the configuration cache in `gradle.properties`.") +
                ExternalItem.Notice("n5", ExternalItem.Notice.Kind.RESUMED),
            next = 6,
        )
        ExternalChatScreen(mac, true, ExternalChatState(phase = ExternalPhase.Ready, transcript = back, cutOff = ExternalCutOff(query)), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun gaveUp() = snap("external-reconnect-gave-up", heightDp = 1100, variants = variants) {
        val state = ExternalChatState(phase = ExternalPhase.Offline(ExternalProblem.SshDropped), transcript = cut, cutOff = ExternalCutOff(query))
        ExternalChatScreen(mac, true, state, emptyMap(), null, ExternalChatActions())
    }

    /** The turn as it goes on on the machine, with the note said once in the chat. */
    private val going = cut.copy(
        items = listOf(cut.items[0], ExternalItem.Notice("n0", ExternalItem.Notice.Kind.KEPT, "4"), cut.items[1], ExternalItem.Tool("c2", AcpToolCall("t1", "Edit gradle.properties", AcpToolKind.EDIT, AcpToolStatus.IN_PROGRESS))),
        ended = false,
    )

    @Test
    fun away() = snap("external-away", heightDp = 1200, variants = variants) {
        ExternalChatScreen(mac, true, ExternalChatState(phase = ExternalPhase.Working(System.currentTimeMillis() - 80_000), transcript = going, away = true), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun awayStopping() = snap("external-away-stopping", heightDp = 1200, variants = variants) {
        ExternalChatScreen(mac, true, ExternalChatState(phase = ExternalPhase.Working(0, stopping = true), transcript = going, away = true), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun awayGivenUp() = snap("external-away-given-up", heightDp = 1200, variants = variants) {
        ExternalChatScreen(mac, true, ExternalChatState(phase = ExternalPhase.Offline(ExternalProblem.SshAway(null)), transcript = going), emptyMap(), null, ExternalChatActions())
    }

    @Test
    fun keptLimit() = snap("external-kept-limit", heightDp = 1400, variants = variants) {
        val stopped = cut.copy(items = cut.items.dropLast(1) + ExternalItem.Notice("n3", ExternalItem.Notice.Kind.KEPT_LIMIT, "4") + ExternalItem.Notice("n4", ExternalItem.Notice.Kind.RESUMED), next = 5)
        ExternalChatScreen(mac, true, ExternalChatState(phase = ExternalPhase.Ready, transcript = stopped, cutOff = ExternalCutOff(query)), emptyMap(), null, ExternalChatActions())
    }
}
