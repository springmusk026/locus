package dev.locus.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.Spacing
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.screenshot.OnScreen
import dev.locus.core.screenshot.PrivateComposable
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.feature.chat.Fx.msg
import org.junit.Test

/** What the user left out of the context, in the transcript (docs/design/leave-out.md): a message, a reply, and steps whose results are. */
class LeaveOutScreenshots : ScreenshotTest() {
    private fun steps(count: Int) = (groupSteps(
        transcriptItems(
            listOf(
                msg("u1", Role.USER, Part.Text("Why does the server restart?")),
                msg("a1", Role.ASSISTANT, *Array(count) { Fx.call("c$it", "read_file", "path" to "logs/server-$it.log") }),
                msg("t1", Role.TOOL, *Array(count) { Fx.result("c$it", "read_file", "09:14 worker exited (137)") }),
            ),
        ),
    ).first { it is TranscriptRow.Steps } as TranscriptRow.Steps).steps

    private fun leaveOut(vararg out: String) = LeaveOut(mutableStateOf(out.toSet()), mutableStateOf(emptyMap()), mutableStateOf(false)) { _, _ -> }

    private val out = LeaveOutItem(leftOut = true, running = false, unavailable = null) {}

    @Composable
    private fun Scene(content: @Composable () -> Unit) = OnScreen {
        Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.lg)) { content() }
    }

    @Composable
    private fun Transcript() = Scene {
        LeaveOutFrame(out, end = true) { UserBubble("Use the staging server, not production", emptyList(), onEdit = {}) }
        CompositionLocalProvider(LocalLeaveOut provides leaveOut("a1:c0", "a1:c1")) {
            PrivateComposable("dev.locus.feature.chat.ChatScreenKt", "StepsGroup", steps(2), null)
            PrivateComposable("dev.locus.feature.chat.ChatScreenKt", "StepsGroup", steps(4), null)
        }
        LeaveOutFrame(out) { AssistantText("The worker was killed by the system: it ran out of memory.") }
    }

    @Test
    fun leftOut() = snap("left-out-transcript", heightDp = 900) { Transcript() }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "+ar")
    fun leftOutArabic() = snap("left-out-transcript-ar", heightDp = 900) { Transcript() }

    /** Under an open step's result: the offer, that it's out, and why it can't be changed. */
    @Test
    fun result() = snap("left-out-result", heightDp = 420) {
        Scene {
            LocusCard {
                CompositionLocalProvider(LocalLeaveOut provides leaveOut("b:k")) {
                    LeaveOutResult("a:k")
                    LeaveOutResult("b:k")
                }
                val summarised = LeaveOut(mutableStateOf(emptySet()), mutableStateOf(mapOf("a" to MessageActions(leaveOut = SummariseUnavailable.SUMMARISED))), mutableStateOf(false)) { _, _ -> }
                CompositionLocalProvider(LocalLeaveOut provides summarised) { LeaveOutResult("a:k") }
            }
        }
    }

    @Test
    fun menu() = snap("message-menu-left-out", heightDp = 480) {
        PrivateMenu(LeaveOutItem(leftOut = true, running = false, unavailable = null) {})
    }

    @Composable
    private fun PrivateMenu(item: LeaveOutItem) = Scene {
        LocusCard { HistoryMenuItems(MessageActions(summariseCount = 6), running = false, onRewind = {}, onSummarise = {}, leaveOut = item) }
    }
}
