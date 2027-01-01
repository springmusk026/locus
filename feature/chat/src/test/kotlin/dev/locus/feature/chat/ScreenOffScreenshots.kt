package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.agent.RunNote
import dev.locus.core.data.agent.RunState
import dev.locus.core.data.agent.WakeStop
import dev.locus.core.data.agent.withNotice
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import dev.locus.feature.chat.agents.ExternalChatActions
import dev.locus.feature.chat.agents.ExternalChatHeader
import dev.locus.feature.chat.agents.ExternalChatScreen
import dev.locus.feature.chat.agents.ExternalChrome
import org.junit.Test
import org.robolectric.RuntimeEnvironment

/** A run with no screen-off time left (docs/design/stay-awake.md): what it says and Keep going, in each state. */
class ScreenOffScreenshots : ScreenshotTest() {
    @Composable
    private fun Chat(why: WakeStop) = ChatScreen(
        state = Fx.state(Fx.conversation, run = RunState(running = true).withNotice(RunNote.WakeBudgetSpent(why))),
        onBack = {}, onOpenBrowser = {}, onSend = {}, onStop = {}, onAnswer = { _, _ -> }, onDismissMessages = {}, onResume = {},
    )

    @Test fun limit() = snap("screen-off-limit") { Chat(WakeStop.LIMIT) }

    @Test
    fun limitArabic() {
        RuntimeEnvironment.setQualifiers("+ar-ldrtl")
        snap("screen-off-limit-ar", variants = listOf(Variant.Light360, Variant.Dark411, Variant.Font200)) { Chat(WakeStop.LIMIT) }
    }

    @Test fun longLimit() = snap("screen-off-long-limit") { Chat(WakeStop.LONG_LIMIT) }

    @Test fun phone() = snap("screen-off-phone") { Chat(WakeStop.PHONE) }

    /** A coding agent's chat says it the same way. */
    @Composable
    private fun AgentChat() {
        val transcript = ExternalTranscript(
            listOf(
                ExternalItem.User("u", "Find out why the nightly build is slow, and fix it.", 0),
                ExternalItem.Agent("a", "The dependencies are downloaded again on every run. I'm adding a cache and running the build twice to compare."),
                ExternalItem.Tool("t", AcpToolCall("t", "npm ci && npm run build", AcpToolKind.EXECUTE, AcpToolStatus.IN_PROGRESS)),
            ),
        )
        ExternalChatScreen(
            ExternalChatHeader("Why is the nightly build slow?", AgentCatalog.builtIn.first { it.id == "claude-acp" }, ExternalWhere.Phone("projects/garden-app")), true,
            ExternalChatState(phase = ExternalPhase.Working(System.currentTimeMillis() - 80_000), transcript = transcript), emptyMap(), null, ExternalChatActions(),
            chrome = ExternalChrome(screenOff = ScreenOffState(WakeStop.LIMIT)),
        )
    }

    @Test fun agent() = snap("screen-off-agent") { AgentChat() }

    @Test
    fun agentArabic() {
        RuntimeEnvironment.setQualifiers("+ar-ldrtl")
        snap("screen-off-agent-ar", variants = listOf(Variant.Light360, Variant.Dark411, Variant.Font200)) { AgentChat() }
    }
}
