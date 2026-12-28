package dev.locus.feature.chat

import android.os.Bundle
import android.os.Parcel
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.mutableStateOf
import dev.locus.core.browser.CodeEnd
import dev.locus.core.browser.CodeOffer
import dev.locus.core.browser.CodeStep
import dev.locus.core.browser.HandOver
import dev.locus.core.data.needsyou.NeedsYouFeed
import dev.locus.core.data.needsyou.Waiting
import dev.locus.core.designsystem.LocusTheme
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The "Your turn" card with a field for a sign-in code: what it says, what it refuses, and that it stores nothing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1600dp-mdpi")
class HandOverCardTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val host = A11yHost(compose)
    private val site = "https://accounts.example.com"
    private val offer = CodeOffer(site, "e1", "doc1", maxLength = 6)
    private var opened = 0
    private val shown = mutableStateOf(HandOver("Enter the code for bank.example", CodeStep.Offered(offer)))

    @Before fun setUp() = host.register()

    @After fun tearDown() = host.close()

    private fun show() = host.show { HandOverCard(shown.value, { opened++ }) }
    private val field get() = compose.onNode(hasSetTextAction())
    private val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    @Test
    fun `the site is on a line of its own, apart from the agent's words, and the page can still be opened`() {
        show()
        compose.onNodeWithText(site).assertIsDisplayed()
        compose.onNodeWithText("Locus’s agent says:").assertIsDisplayed()
        compose.onNodeWithText("Enter the code for bank.example").assertIsDisplayed()
        assertTrue(host.isHeading("Locus needs you in the browser"))
        compose.onNodeWithText("Open the page").performClick()
        assertEquals(1, opened)
    }

    @Test
    fun `text that isn't a code stays, and says why`() {
        show()
        compose.onNodeWithText("Fill in").assertIsNotEnabled()
        field.performTextInput("12")
        compose.onNodeWithText("Fill in").performClick()
        compose.onNodeWithText("A code is 4 to 10 letters or digits. Check it and try again.").assertIsDisplayed().assert(polite)
        field.performTextInput("3456")
        compose.onNodeWithText("A code is 4 to 10 letters or digits. Check it and try again.").assertDoesNotExist()
        compose.onNodeWithText("Fill in").performClick()
        assertTrue(offer.give("999999"), "still a code; the first one counts")
        assertEquals("", field.fetchSemanticsNode().config[SemanticsProperties.InputText].text, "the field is emptied")
    }

    @Test
    fun `the field is masked, and nothing fills or saves it`() {
        show()
        field.performTextInput("482913")
        val config = field.fetchSemanticsNode().config
        assertTrue(SemanticsProperties.Password in config)
        assertEquals(androidx.compose.ui.autofill.ContentDataType.None, config[SemanticsProperties.ContentDataType])
        assertFalse("482913" in config[SemanticsProperties.EditableText].text)
    }

    @Test
    fun `what's typed isn't in the saved state`() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent { LocusTheme(darkTheme = false) { HandOverCard(shown.value, {}) } }
        compose.waitForIdle()
        field.performTextInput("482913")
        val saved = Bundle()
        controller.saveInstanceState(saved)
        val parcel = Parcel.obtain()
        saved.writeToParcel(parcel, 0)
        val bytes = parcel.marshall()
        parcel.recycle()
        listOf(Charsets.UTF_16LE, Charsets.UTF_8).forEach { assertFalse("482913" in bytes.toString(it), "saved as $it") }
        assertFalse("482913" in saved.deepText())
        controller.pause().stop().destroy()
    }

    @Test
    fun `an offer that ended says so aloud, without the field`() {
        show()
        shown.value = HandOver("Enter the code", CodeStep.Ended(CodeEnd.CHANGED))
        compose.waitForIdle()
        field.assertDoesNotExist()
        compose.onNodeWithText("The page changed, so the code field is gone and no code was filled in. Open the page to go on.").assertIsDisplayed().assert(polite)
        shown.value = HandOver("Enter the code", CodeStep.Ended(CodeEnd.OPENED))
        compose.waitForIdle()
        compose.onNodeWithText("Enter the code").assertIsDisplayed()
        compose.onNodeWithText("Locus’s agent says:").assertDoesNotExist()
    }

    private fun needsYou(waiting: Waiting.Browser, actions: NeedsYouActions = NeedsYouActions()) =
        host.show { LazyColumn { needsYouSection(NeedsYouFeed(waiting = listOf(waiting)), actions, now = 0) } }

    @Test
    fun `Needs you takes the code too, and its other button opens the chat`() {
        val chats = mutableListOf<String>()
        needsYou(Waiting.Browser("c1", shown.value, "Pay the bill", 0), NeedsYouActions(onOpenChat = { chats += it }))
        compose.onNodeWithText(site).assertIsDisplayed()
        compose.onNodeWithText("Open chat").performClick()
        assertEquals(listOf("c1"), chats)
        field.performTextInput("482913")
        compose.onNodeWithText("Fill in").performClick()
        assertEquals("", field.fetchSemanticsNode().config[SemanticsProperties.InputText].text)
    }

    @Test
    fun `a locked chat's row has no field, site, message or title`() {
        needsYou(Waiting.Browser("c1", null, "Pay the bill", 0))
        compose.onNodeWithText("Locked chat").assertIsDisplayed()
        field.assertDoesNotExist()
        listOf(site, "Enter the code for bank.example", "Pay the bill", "Fill in").forEach { compose.onNodeWithText(it).assertDoesNotExist() }
    }

    @Test
    fun `another offer starts empty`() {
        show()
        field.performTextInput("4829")
        shown.value = HandOver("Again", CodeStep.Offered(CodeOffer(site, "e1", "doc2", maxLength = 6)))
        compose.waitForIdle()
        assertEquals("", field.fetchSemanticsNode().config[SemanticsProperties.InputText].text)
    }

    @Suppress("DEPRECATION")
    private fun Bundle.deepText(): String = keySet().joinToString { k -> (get(k) as? Bundle)?.deepText() ?: get(k).toString() }
}
