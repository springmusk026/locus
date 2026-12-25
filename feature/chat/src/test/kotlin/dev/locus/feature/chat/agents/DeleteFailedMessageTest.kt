package dev.locus.feature.chat.agents

import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import dev.locus.core.designsystem.LocusFeedbackHost
import dev.locus.core.designsystem.ProvideLocusFeedback
import dev.locus.core.designsystem.rememberLocusFeedbackState
import dev.locus.feature.chat.A11yHost
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the Agents screen and a coding agent's chat say when a chat couldn't be deleted. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class DeleteFailedMessageTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val host = A11yHost(compose)

    @Before fun setUp() = host.register()

    @After fun tearDown() = host.close()

    @Test
    fun `a failed delete is said in the chat list's words`() {
        val failures = Channel<Unit>(Channel.CONFLATED)
        host.show {
            val feedback = rememberLocusFeedbackState()
            ProvideLocusFeedback(feedback) { DeleteFailedMessage(failures.receiveAsFlow()) }
            LocusFeedbackHost(feedback)
        }
        compose.onNodeWithText(SAID).assertDoesNotExist()
        failures.trySend(Unit)
        compose.waitUntil(SHOWN_MS) { compose.onAllNodesWithText(SAID).fetchSemanticsNodes().isNotEmpty() }
    }

    private companion object {
        const val SAID = "Couldn't delete 1 chat. Try again."
        const val SHOWN_MS = 5_000L
    }
}
