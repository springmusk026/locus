package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.repository.addedToDraft
import dev.locus.core.designsystem.LocusTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A chat opened again after words were added to its draft (a reply from its notification that wasn't sent, #975). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w400dp-h900dp-mdpi")
class ReopenedDraftTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun `only what was added since is taken from the saved draft`() {
        assertEquals("Ship it", addedToDraft("Half a thought ", "Half a thought\n\nShip it"))
        assertEquals("Ship it", addedToDraft("", "Ship it"))
        // The same, or a box typed in since: the box stays.
        listOf("Ship it" to "Ship it", "Ship it now" to "Ship it", "Ship" to "Ship it", "" to "").forEach { (box, saved) -> assertNull(addedToDraft(box, saved), box) }
    }

    @Test
    fun `the box Android restored gets the words added meanwhile, after its own`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        val drafts = mutableListOf<String>()
        fun content(saved: String) = @Composable {
            LocusTheme(darkTheme = false) {
                ChatScreen(
                    state = Fx.state(Fx.conversation), onBack = {}, onOpenBrowser = {}, onSend = {}, onStop = {}, onAnswer = { _, _ -> }, onDismissMessages = {}, onResume = {},
                    savedDraft = saved, onDraftChange = { drafts += it },
                )
            }
        }
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent(content = content("Half a thought")) }
            compose.onNodeWithText("Half a thought").assertExists()
            scenario.recreate().onActivity { it.setContent(content = content("Half a thought\n\nShip it")) }
            compose.onNodeWithText("Half a thought\n\nShip it").assertExists()
            compose.waitForIdle()
            assertEquals("Half a thought\n\nShip it", drafts.last())
        }
    }
}
