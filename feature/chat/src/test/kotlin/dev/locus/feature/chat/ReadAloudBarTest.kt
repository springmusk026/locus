package dev.locus.feature.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** The reading bar to a finger and to TalkBack. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReadAloudBarTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val host = A11yHost(compose)

    @Before fun setUp() = host.register()

    @After fun tearDown() = host.close()

    private fun state(said: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, said)

    @Test
    fun `a tap on the title opens the chat`() {
        var opened = 0
        host.show { ReadAloudBar(ReadAloudBarState("Trip plan", paragraph = 1, paragraphs = 9), ReadAloudBarActions(openChat = { opened++ })) }
        compose.onNodeWithContentDescription("Trip plan", substring = true).performClick()
        assertEquals(1, opened)
    }

    @Test
    fun `the next paragraph changes no state, which TalkBack would say over it, and a pause does`() {
        var bar by mutableStateOf(ReadAloudBarState("Trip plan", paragraph = 1, paragraphs = 9))
        host.show { ReadAloudBar(bar, ReadAloudBarActions()) }
        compose.onNodeWithContentDescription("Reading aloud: Trip plan, Paragraph 1 of 9").assert(state("Reading\u2026"))
        bar = bar.copy(paragraph = 2)
        compose.onNodeWithContentDescription("Reading aloud: Trip plan, Paragraph 2 of 9").assert(state("Reading\u2026"))
        bar = bar.copy(paused = true)
        compose.onNodeWithContentDescription("Reading aloud: Trip plan, Paragraph 2 of 9").assert(state("Paused"))
    }
}
