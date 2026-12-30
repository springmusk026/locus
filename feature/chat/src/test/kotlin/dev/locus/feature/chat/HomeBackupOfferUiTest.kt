package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.Conversation
import dev.locus.core.model.SetupItem
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** Home's backup reminder (#328): its two targets, alone in the place it shares, and gone while a chat asks something. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1200dp-mdpi")
class HomeBackupOfferUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val taps = mutableListOf<String>()
    private val actions = HomeActions(
        onStart = {}, onNewChat = {}, onOpenConversation = {}, onOpenMessage = { _, _ -> }, onDelete = {}, onPin = { _, _ -> },
        onRename = { _, _ -> }, onSearch = {}, onOpenSettings = {}, onOpenLibrary = {}, onOpenTasks = {}, onOpenWorkspace = {},
        onOpenActivity = {}, onOpenAnalytics = {}, onOpenBackup = { taps += "open" }, onDismissBackup = { taps += "dismiss" },
        onOpenSetup = { taps += it.name },
    )

    private fun home(asking: Boolean, offerBackup: Boolean = true, test: () -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        val now = System.currentTimeMillis()
        val row = ConversationRow(Conversation("c1", "Plan a trip", "a", "", now, now), running = false, needsApproval = asking, providerName = "Anthropic")
        val state = ConversationsUiState.Ready(rows = listOf(row), hasProvider = true, setup = listOf(SetupItem.Linux))
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { LocusTheme(darkTheme = false) { ConversationsScreen(state, actions, offerBackup = offerBackup) } } }
            compose.waitForIdle()
            test()
        }
    }

    @Test
    fun `it opens the backup page and can be dismissed, with no setup card beside it`() = home(asking = false) {
        compose.onNodeWithText("Install Linux").assertDoesNotExist()
        compose.onNodeWithText("Set up backups").performClick()
        compose.onNodeWithContentDescription("Dismiss: Back up your chats").performClick()
        assertEquals(listOf("open", "dismiss"), taps)
    }

    @Test
    fun `the setup card names the Linux page it opens`() = home(asking = false, offerBackup = false) {
        compose.onNodeWithText("Install Linux").assertExists()
        compose.onNodeWithText("Open Linux").performClick()
        assertEquals(listOf(SetupItem.Linux.name), taps)
    }

    @Test
    fun `a chat waiting for an approval comes first`() = home(asking = true) {
        compose.onNodeWithText("Back up your chats").assertDoesNotExist()
        compose.onNodeWithText("Install Linux").assertDoesNotExist()
    }
}
