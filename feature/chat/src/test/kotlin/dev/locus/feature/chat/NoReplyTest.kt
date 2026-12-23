package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.agent.RunState
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "No reply to your last message" shows only when there really is none, not between a run's end and its saved reply. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NoReplyTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var scenario: ActivityScenario<ComponentActivity>? = null

    private val asked = listOf(ChatItem.User("u1", "Hi"))
    private val working = ChatUiState(loading = false, items = asked, run = RunState(running = true))
    private val ended = working.copy(run = RunState())

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    /** Whether a frame was drawn with the run ended and no reply in the list yet: the moment that used to flash. */
    private var sawGap = false

    /** Shows [first], then each of [steps] for its milliseconds; whether the card showed at any frame, and at the end. */
    private fun play(first: ChatUiState, vararg steps: Pair<ChatUiState, Long>): Pair<Boolean, Boolean> {
        val state = mutableStateOf(first)
        val seen = mutableListOf<Boolean>()
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                sawGap = sawGap || endsWithoutReply(state.value)
                seen += rememberNoReply(state.value)
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        steps.forEach { (next, ms) ->
            compose.runOnUiThread {
                state.value = next
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(ms)
            compose.waitForIdle()
        }
        return seen.any { it } to seen.last()
    }

    @Test
    fun `a reply saved just after the run ends never flashes the card`() {
        val replied = ended.copy(items = asked + ChatItem.Assistant("a1", "Hello"))
        assertEquals(false to false, play(working, ended to 100L, replied to 2 * NO_REPLY_SETTLE_MS))
        assertTrue(sawGap, "the frames between the run's end and its reply were drawn")
    }

    @Test
    fun `a run that ends without a reply shows the card`() {
        assertEquals(true to true, play(working, ended to 2 * NO_REPLY_SETTLE_MS))
    }

    @Test
    fun `running again takes the card away`() {
        assertEquals(true to false, play(working, ended to 2 * NO_REPLY_SETTLE_MS, working to 100L))
    }

    @Test
    fun `another banner that says why comes first`() {
        assertTrue(endsWithoutReply(ended))
        listOf(RunState(error = "Failed"), RunState(notice = "Stopped"), RunState(interrupted = true)).forEach {
            assertFalse(endsWithoutReply(ended.copy(run = it)))
        }
    }
}
