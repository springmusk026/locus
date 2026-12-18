package dev.locus.core.ui

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.designsystem.LocusTheme
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals

/**
 * The Telegram and Email sheets with a key saved, at 200 % font on a 360dp phone (#547): Remove keeps
 * its word on one line instead of being squeezed beside the test button a letter per line.
 */
@RunWith(RobolectricTestRunner::class)
// Native graphics, so text has its real width (the legacy mode measures it as nothing).
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class KeySheetLargeFontTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
        RuntimeEnvironment.setFontScale(1f)
    }

    private fun showLarge(content: @Composable () -> Unit) {
        RuntimeEnvironment.setFontScale(2f)
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { content() } }
        }
        compose.waitForIdle()
    }

    @Test
    fun `the Telegram sheet's Remove stays on one line at 200 percent font`() {
        val actions = TelegramActions(
            savedChatId = { done -> done(48_213_907L) },
            findChats = { _, _ -> },
            test = { _, _, _ -> },
            save = { _, _, _ -> },
            remove = {},
        )
        showLarge { TelegramSheet(Integrations.telegram, hasKey = true, actions = actions, onDismiss = {}) }
        assertEquals(1, compose.onNodeWithText("Remove", useUnmergedTree = true).textLayout().lineCount)
    }

    @Test
    fun `the Email sheet's Remove stays on one line at 200 percent font`() {
        showLarge {
            EmailSheet(Integrations.email, hasKey = true, actions = EmailActions.None, onDismiss = {}, state = remember { EmailSheetState() })
        }
        assertEquals(1, compose.onNodeWithText("Remove", useUnmergedTree = true).textLayout().lineCount)
    }

    private fun SemanticsNodeInteraction.textLayout(): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        return layouts.single()
    }
}
