package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** A hardware keyboard's Tab gets out of the message box (docs/design/design-system.md, `tabMovesFocus`). */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class ComposerTabTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var text by mutableStateOf("Plan a trip")

    private fun inComposer(test: () -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity {
                it.setContent {
                    LocusTheme(darkTheme = false) {
                        Column {
                            Button(onClick = {}, Modifier.testTag("above")) { Text("Above") }
                            LocusComposer(
                                text = text, onTextChange = { text = it }, settings = ComposerSettings(), actions = ComposerActions(currentText = { text }),
                                sheet = null, onSheet = {}, onSend = {},
                            )
                        }
                    }
                }
            }
            compose.waitForIdle()
            compose.onNodeWithTag(COMPOSER_TAG).performSemanticsAction(SemanticsActions.RequestFocus)
            compose.waitForIdle()
            compose.onNodeWithTag(COMPOSER_TAG).assertIsFocused()
            test()
            assertEquals("Plan a trip", text, "nothing typed")
        }
    }

    @Test
    fun `Tab goes on to the composer's buttons`() = inComposer {
        compose.onNodeWithTag(COMPOSER_TAG).performKeyInput { pressKey(Key.Tab) }
        compose.waitForIdle()
        compose.onNodeWithTag(COMPOSER_TAG).assertIsNotFocused()
    }

    @Test
    fun `Shift and Tab goes back to what's above`() = inComposer {
        compose.onNodeWithTag(COMPOSER_TAG).performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) } }
        compose.waitForIdle()
        compose.onNodeWithTag("above").assertIsFocused()
    }
}
