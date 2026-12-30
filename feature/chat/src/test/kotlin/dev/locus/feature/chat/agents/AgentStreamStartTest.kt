package dev.locus.feature.chat.agents

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.feature.chat.CODE_LABEL
import dev.locus.feature.chat.ChatItem
import dev.locus.feature.chat.EARLIER
import dev.locus.feature.chat.FIRST_HEADING
import dev.locus.feature.chat.R
import dev.locus.feature.chat.Segment
import dev.locus.feature.chat.SteadyStream
import dev.locus.feature.chat.report
import dev.locus.feature.chat.startVacuity
import dev.locus.feature.chat.steadyStart
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertTrue

/**
 * The start of a reply in a coding agent's chat, through its real transcript, frame by frame ([steadyStart]): the
 * working row gives way to the reply's row, and its first text shows in the same frame, for each way a reply can
 * open and after a thought. The screen gets the chat's state as the view model splits it ([ExternalScreenFlows]):
 * rows from [forScreen], the reply's text apart.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AgentStreamStartTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun `a reply that opens with a heading takes the working line's place in one frame`() = start(FIRST_HEADING, "## ", HEADING)

    @Test
    fun `a reply that opens with a paragraph takes the working line's place in one frame`() = start(PARAGRAPH_WORDS, "", PARAGRAPH)

    @Test
    fun `a reply that opens with a code block keeps the working line until its card shows`() = start(CODE_LABEL, "```kotlin\n", CODE)

    @Test
    fun `a reply that opens with a list keeps the working line until its first item shows`() = start(ITEM_WORDS, "- ", LIST)

    @Test
    fun `a reply after a thought takes the working line's place in one frame`() = start(FIRST_HEADING, "## ", HEADING, thought = true)

    private fun start(first: String, opening: String, text: String, thought: Boolean = false) {
        val script = listOf(Segment("before the reply", "", rests = true), Segment("reply", text))
        val frames = SteadyStream(compose, first, screen = { reply -> AgentChat(reply, thought) }).record(script, SLOW) {}.stream
        val line = ApplicationProvider.getApplicationContext<Context>().getString(R.string.external_working, claude.name)
        // The run's time may stand after the words (RunningLine).
        val isStatus = { shown: String -> shown == line || shown.startsWith("$line · ") }
        val vacuous = startVacuity(frames, opening, isStatus)
        assertTrue(vacuous.isEmpty(), "The run didn't show what the checks need:\n" + vacuous.joinToString("\n"))
        val found = steadyStart(frames, opening, isStatus)
        assertTrue(found.isEmpty(), report("The agent's reply's start", found))
    }

    private companion object {
        val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
        val header = ExternalChatHeader("Fix the checkout tests", claude, ExternalWhere.Phone("projects/shop"))
        val SLOW = intArrayOf(1, 1, 2, 0, 3, 1, 2)
        const val PARAGRAPH_WORDS = "The cart call goes out"
        const val ITEM_WORDS = "Wait for the session"
        const val HEADING = "## $FIRST_HEADING\n\nThe cart call goes out before the session is ready."
        const val PARAGRAPH = "$PARAGRAPH_WORDS before the session is ready, so the test waits for it."
        const val CODE = "```kotlin\nval session = gate.session()\n```\n\nThe test waits for the session."
        const val LIST = "- $ITEM_WORDS before the cart call\n- Retry once\n\nThat's all."

        /** The normal chat's earlier messages as the agent's, then the user's question, a thought, and the reply so far. */
        fun state(reply: String, thought: Boolean): ExternalChatState {
            val earlier = EARLIER.map { item ->
                when (item) {
                    is ChatItem.User -> ExternalItem.User(item.key, item.text, 0)
                    is ChatItem.Assistant -> ExternalItem.Agent(item.key, item.text)
                    else -> error("not in EARLIER: $item")
                }
            }
            val items = earlier + listOfNotNull(
                ExternalItem.Thought("t9", "The cart and the session race on the build box.").takeIf { thought },
                ExternalItem.Agent("a9", reply).takeIf { reply.isNotEmpty() },
            )
            return ExternalChatState(phase = ExternalPhase.Working(0), transcript = ExternalTranscript(items = items, next = items.size))
        }

        @Composable
        fun AgentChat(reply: () -> String, thought: Boolean) {
            val full = remember { derivedStateOf { state(reply(), thought) } }
            // Equal from one chunk to the next, as the view model's screen state is: the rows don't recompose per chunk.
            val screen by remember { derivedStateOf(structuralEqualityPolicy()) { full.value.forScreen() } }
            ExternalChatScreen(
                header, true, screen, emptyMap(), null, ExternalChatActions(),
                streamingText = { full.value.streamingText }, liveSteps = { full.value.liveSteps },
            )
        }
    }
}
