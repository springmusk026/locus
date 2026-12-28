package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.agent.HalfReply
import dev.locus.core.data.agent.RunState
import dev.locus.core.designsystem.LocusTheme
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** A half-written reply in the chat (docs/design/half-replies.md): marked for what it is, and its words never there twice. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1600dp-xhdpi")
class HalfReplyUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var scenario: ActivityScenario<ComponentActivity>? = null

    private val live = mutableStateOf(HALF)
    private val state = mutableStateOf(Fx.state(listOf(ChatItem.User("u1", "Why?")), run = RunState(running = true)))

    @Before
    fun show() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    ChatScreen(
                        state = state.value, onBack = {}, onOpenBrowser = {}, streamingText = { live.value }, onSend = {}, onStop = {},
                        onAnswer = { _, _ -> }, onDismissMessages = {}, onResume = {},
                    )
                }
            }
        }
        compose.waitForIdle()
        // Text the live bubble holds for a moment after a run counts too: the clock moves a few frames only.
        compose.mainClock.autoAdvance = false
    }

    @After
    fun close() {
        scenario?.close()
    }

    private fun now(text: String, run: RunState) {
        compose.runOnUiThread {
            live.value = text
            state.value = state.value.copy(run = run)
            Snapshot.sendApplyNotifications()
        }
        compose.mainClock.advanceTimeBy(200)
        compose.waitForIdle()
    }

    private fun shown(text: String, times: Int) = compose.onAllNodesWithText(text, substring = true).assertCountEquals(times)

    private val replaced = RunState(running = true, half = HalfReply(HALF, "u1", replaced = true))

    @Test
    fun `stopped, the text stays once, marked as unfinished, and offers to run again`() {
        shown(HALF, 1)
        now("", RunState(half = HalfReply(HALF, "u1")))
        shown(HALF, 1)
        shown("Unfinished reply", 1)
        shown("doesn't see this text", 1)
        compose.mainClock.advanceTimeBy(2 * NO_REPLY_SETTLE_MS)
        shown("The last reply wasn't finished.", 1)
        shown("No reply to your last message.", 0)
    }

    @Test
    fun `started over, the earlier text stays until the new one has all of it or is saved`() {
        now("", replaced)
        shown(HALF, 1)
        shown("being replaced", 1)
        // The same words again: one of the two shows, whichever says more.
        now(HALF.take(12), replaced)
        shown(HALF.take(12), 1)
        now("$HALF hands are", replaced)
        shown(HALF, 1)
        shown("being replaced", 0)
        // Other words: both.
        now("Someone set it", replaced)
        shown(HALF, 1)
        shown("Someone set it", 1)
        now("", RunState())
        shown(HALF, 0)
    }

    @Test
    fun `which of the two shows`() {
        val half = HalfReply("The answer is", "u1", replaced = true)
        fun both(live: String, h: HalfReply? = half) = halfBeside(h, live)?.text to liveBeside(h, live)
        assertEquals("The answer is" to "", both(""))
        assertEquals("The answer is" to "", both("The ans"))
        assertEquals(null to "The answer is", both("The answer is"))
        assertEquals(null to "The answer is 4", both("The answer is 4"))
        assertEquals("The answer is" to "It's 4", both("It's 4"))
        // Stopped: the live text that is still there for a moment is the same text.
        assertEquals("The answer is" to "", both("The answer is", half.copy(replaced = false)))
        assertEquals(null to "Hi", both("Hi", null))
    }

    private companion object {
        const val HALF = "It runs backwards because the"
    }
}
