package dev.locus.feature.settings

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.backup.RecoveryCopy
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

/**
 * Settings → Backup & restore's kept-copy section (#768): not there without a kept copy, there with one, and its
 * buttons hand the copy on (Delete only asks; the view model holds the confirm step) and are off while one works.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1400dp-mdpi")
class BackupRecoveryUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val copy = RecoveryCopy("1767312000000.locusbackup", bytes = 4_096, keptAt = 1_767_312_000_000)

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

    private fun page(recovery: RecoveryUiState, actions: RecoveryActions = RecoveryActions.None) = @Composable {
        BackupSettings(
            BackupUiState(recovery = recovery),
            onBack = {}, onIncludeWorkspace = {}, onIncludeVault = {}, onBackUp = {}, onCancelBackup = {}, onDismissResult = {}, onRestore = {},
            recoveryActions = actions,
        )
    }

    @Test
    fun `without a kept copy the section isn't there`() {
        show(page(RecoveryUiState()))
        compose.onNodeWithText("Earlier backup kept by Locus").assertDoesNotExist()
        compose.onNodeWithText("Save to…").assertDoesNotExist()
        compose.onNodeWithText("Back up now").assertExists()
    }

    @Test
    fun `a kept copy shows with its size, and Save to and Delete hand it on`() {
        val saved = mutableListOf<RecoveryCopy>()
        val deleted = mutableListOf<RecoveryCopy>()
        show(page(RecoveryUiState(listOf(copy)), RecoveryActions(onSave = { saved += it }, onDelete = { deleted += it })))

        compose.onNodeWithText("Earlier backup kept by Locus").assertExists()
        compose.onNodeWithText("4 KB").assertExists()
        // TalkBack names the copy each button acts on.
        compose.onNodeWithContentDescription("Delete the backup kept ", substring = true).assertExists()
        compose.onNodeWithContentDescription("Save the backup kept ", substring = true).assertExists()
        compose.onNodeWithText("Save to…").performClick()
        compose.onNodeWithText("Delete").performClick()

        assertEquals(listOf(copy), saved)
        assertEquals(listOf(copy), deleted)
    }

    @Test
    fun `while a save runs the buttons are off`() {
        show(page(RecoveryUiState(listOf(copy), working = RecoveryWork(copy.name, deleting = false))))
        compose.onNodeWithText("Saving…").assertExists()
        compose.onNodeWithText("Save to…").assertIsNotEnabled()
        compose.onNodeWithText("Delete").assertIsNotEnabled()
    }
}
