package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.TokenUsage
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.feature.chat.Fx.msg
import org.junit.Test
import org.robolectric.annotation.Config

/** A timer and an alarm handed to Clock, and one it couldn't take (docs/design/phone-integrations.md, "Timers and alarms"). */
class ClockStepScreenshots : ScreenshotTest() {
    @Composable
    private fun Chat(tool: String, args: Array<Pair<String, String>>, reply: String, error: Boolean = false) = ChatScreen(
        state = Fx.state(
            transcriptItems(
                listOf(
                    msg("u1", Role.USER, Part.Text("Set a timer for ten minutes")),
                    msg("a1", Role.ASSISTANT, Fx.call("c1", tool, *args)),
                    msg("t1", Role.TOOL, Fx.result("c1", tool, "Asked Clock.").copy(isError = error)),
                    msg("a2", Role.ASSISTANT, Part.Text(reply), usage = TokenUsage(4_100, 40)),
                ),
            ),
            title = "Timer",
        ),
        onBack = {},
        onOpenBrowser = {},
        onSend = {},
        onStop = {},
        onAnswer = { _, _ -> },
        onDismissMessages = {},
        onResume = {},
    )

    @Test
    fun timer() = snap("clock-step-timer") { Chat("device_timer", arrayOf("seconds" to "600"), "I asked Clock for a 10-minute timer.") }

    @Test
    fun alarm() = snap("clock-step-alarm") { Chat("device_alarm", arrayOf("hour" to "7", "minute" to "5"), "I asked Clock for an alarm at 7:05.") }

    @Test
    fun noClock() = snap("clock-step-failed") { Chat("device_timer", arrayOf("seconds" to "600"), "This phone has no clock app I can ask.", error = true) }

    @Test
    @Config(qualifiers = "+es")
    fun spanish() = snap("clock-step-timer-es") { Chat("device_timer", arrayOf("seconds" to "5400"), "Le pedí al reloj un temporizador de hora y media.") }
}
