package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Deleting one chat from its menu says what the bulk delete says about a running task or an agent (#555). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class DeleteChatSheetUiTest {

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
    }

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { content() } }
        }
        compose.waitForIdle()
    }

    @Test
    fun `deleting a working chat from its menu names it and says it's stopped first`() {
        var confirmed = 0
        show { DeleteChatsSheet(DeletePlan(listOf("c1"), working = 1, agents = 0), onConfirm = { confirmed++ }, onDismiss = {}, chatTitle = "Fix the checkout tests") }
        compose.onNodeWithText("Delete this chat?").assertExists()
        compose.onNodeWithText("“Fix the checkout tests” and its history will be removed. Files in the workspace are not affected.").assertExists()
        compose.onNodeWithText("It's working now. It's stopped first.").assertExists()
        compose.onNodeWithText("Delete").performClick()
        compose.waitForIdle()
        kotlin.test.assertEquals(1, confirmed)
    }

    @Test
    fun `an idle agent chat says its session closes`() {
        show { DeleteChatsSheet(DeletePlan(listOf("c2"), working = 0, agents = 1), onConfirm = {}, onDismiss = {}, chatTitle = "Refactor") }
        compose.onNodeWithText("It's a coding-agent chat. Its agent's session is closed.").assertExists()
        compose.onAllNodesWithText("It's working now. It's stopped first.").assertCountEquals(0)
    }
}
