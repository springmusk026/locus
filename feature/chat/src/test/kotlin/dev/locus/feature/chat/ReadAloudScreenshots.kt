package dev.locus.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.locus.core.data.agent.RunState
import dev.locus.core.designsystem.Spacing
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.model.ToolRisk
import dev.locus.core.screenshot.FakeKeyboard
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test
import org.robolectric.annotation.Config

/** The reading bar over a chat, and its states (docs/design/voice-mode.md, "Read aloud"). */
class ReadAloudScreenshots : ScreenshotTest() {
    private val reading = ReadAloudBarState("Trip to Lisbon with the family", paragraph = 3, paragraphs = 12, canGoBack = true, canGoForward = true)

    @Composable
    private fun Chat(state: ReadAloudBarState) = ReadAloudFrame(state, ReadAloudBarActions()) {
        ChatScreen(
            state = Fx.state(listOf(ChatItem.User("u1", "Fix the checkout tests"), ChatItem.Assistant("a1", "They pass now. The total was rounded twice.")), run = RunState()),
            onBack = {}, onOpenBrowser = {}, onSend = {}, onStop = {}, onAnswer = { _, _ -> }, onDismissMessages = {}, onResume = {},
        )
    }

    /** Over the keyboard on a screen with the height for it, the bar stays, without its title at a large font. */
    @Test
    fun overAKeyboard() = snap("read-aloud-keyboard", variants = listOf(Variant.Light360, Variant.Font200)) {
        FakeKeyboard(300.dp)
        Chat(reading)
    }

    /** At 360x640 with the keyboard open: the bar makes way, the approval scrolls, and the composer keeps its height. */
    @Test
    fun approvalOverTheKeyboard() = snap("read-aloud-approval-keyboard", heightDp = 640, variants = listOf(Variant.Light360, Variant.Font200)) {
        FakeKeyboard(260.dp)
        ReadAloudFrame(reading, ReadAloudBarActions()) {
            ChatScreen(
                state = Fx.state(listOf(ChatItem.User("u1", "Fix the checkout tests")), run = RunState(running = true, step = 7, approvals = listOf(TallApproval))),
                onBack = {}, onOpenBrowser = {}, onSend = {}, onStop = {}, onAnswer = { _, _ -> }, onDismissMessages = {}, onResume = {},
            )
        }
    }

    @Composable
    private fun States(name: String) = Surface {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            ReadAloudBar(reading.copy(title = name), ReadAloudBarActions())
            ReadAloudBar(ReadAloudBarState(name), ReadAloudBarActions())
            ReadAloudBar(reading.copy(title = null, paused = true, paragraph = 12, canGoForward = false, speed = 1.25f), ReadAloudBarActions())
            ReadAloudBar(reading.copy(title = "", paused = true, speed = 0.75f), ReadAloudBarActions(), keyboard = true)
            // The smallest phones.
            Column(Modifier.width(320.dp)) { ReadAloudBar(reading.copy(title = name, speed = 1.75f), ReadAloudBarActions()) }
        }
    }

    @Test fun overAChat() = snap("read-aloud-chat") { Chat(reading) }

    @Test fun overAChatSmall() = snap("read-aloud-chat-small", heightDp = 480, variants = listOf(Variant.Light360, Variant.Font200)) { Chat(reading) }

    @Test fun states() = snap("read-aloud-states", heightDp = 900) { States("Trip to Lisbon with the family") }

    @Test
    @Config(qualifiers = "+ar")
    fun statesArabic() = snap("read-aloud-states-ar", heightDp = 900) { States("رحلة إلى لشبونة مع العائلة") }

    @Test
    fun wide() = snap("read-aloud-wide", variants = listOf(Variant.Light700, Variant.Dark1280)) { Chat(reading) }
}

/** A command of many lines waits for an answer: a card taller than the room for it. */
internal val TallApproval = ApprovalRequest(
    conversationId = "c", callId = "t3", toolName = "run_command", risk = ToolRisk.EXECUTE,
    summary = "Run: " + (1..12).joinToString(" && ") { "npm run build:package-$it" },
    argumentsJson = """{"command":"${(1..12).joinToString(" && ") { "npm run build:package-$it" }}"}""", flags = emptySet(),
)
