package dev.locus.feature.browser

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.browser.BrowserState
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

/** Who has the page, and a connection others can read, are said in words, not by a colour or a small icon alone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w400dp-h800dp-mdpi")
class BrowserWordsTest {
    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val page = BrowserState(url = "https://booking.com/", title = "Booking", hasPage = true)
    private var tookOver = 0

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(ui: BrowserUi) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { BrowserScreen(ui, BrowserActions(onBack = {}, takeOver = { tookOver++ })) } }
        }
        compose.waitForIdle()
    }

    @Test
    fun `while Locus browses it says so, and the button takes over`() {
        show(BrowserUi(page, agentRunning = true))
        compose.onNodeWithText("Locus is browsing").assertIsDisplayed()
        compose.onNodeWithText("Take over").performClick()
        assertEquals(1, tookOver)
    }

    @Test
    fun `what Locus asks the person to do shows whole, with Done`() {
        show(BrowserUi(page.copy(handoffReason = "Sign in, then tap Done."), agentRunning = true))
        compose.onNodeWithText("Your turn").assertIsDisplayed()
        compose.onNodeWithText("Sign in, then tap Done.").assertIsDisplayed()
        compose.onNodeWithText("Done").assertIsDisplayed()
    }

    @Test
    fun `with the page in the person's hands it says what Locus sees, and how to give it back`() {
        show(BrowserUi(page.copy(userControl = true), agentRunning = true))
        compose.onNodeWithText("You have control").assertIsDisplayed()
        compose.onNodeWithText("It sees nothing of it", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Hand back to Locus").assertIsDisplayed()
    }

    @Test
    fun `a page over plain http says others can read what's sent`() {
        show(BrowserUi(page.copy(url = "http://neverssl.com/")))
        compose.onNodeWithText("Not secure", substring = true).assertIsDisplayed()
    }

    @Test
    fun `a page that didn't load makes no claim about its connection`() {
        show(BrowserUi(page.copy(url = "http://neverssl.com/", error = "The address could not be found")))
        compose.onNodeWithText("Not secure", substring = true).assertDoesNotExist()
    }
}
