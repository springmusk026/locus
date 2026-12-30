package dev.locus.feature.tasks

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.outbox.DeliveryState
import dev.locus.core.data.outbox.DeliveryStatus
import dev.locus.core.data.outbox.OutboxError
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.designsystem.ProvideSettingsLinks
import dev.locus.core.model.Reminder
import dev.locus.core.model.SettingsDestination
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.ZoneId
import kotlin.test.assertEquals

/** Notes in Tasks that name a settings page link to it (#901), spoken as "Settings, Phone and automation". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SettingsLinksUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val opened = mutableListOf<SettingsDestination>()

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
            it.setContent { LocusTheme(darkTheme = false) { ProvideSettingsLinks({ page -> opened += page }) { content() } } }
        }
        compose.waitForIdle()
    }

    private fun showReminders(exact: Boolean) = show {
        LazyColumn { remindersSection(listOf(Reminder("a", "Tea", 60_000)), 0, ZoneId.of("UTC"), exact, onCancel = {}) }
    }

    @Test
    fun `without exact timing the reminders note opens the Phone page`() {
        showReminders(exact = false)
        compose.onNodeWithContentDescription("Settings, Phone and automation").performClick()
        assertEquals(listOf(SettingsDestination.Phone), opened)
    }

    @Test
    fun `with exact timing there is nothing to link`() {
        showReminders(exact = true)
        assertEquals(0, compose.onAllNodesWithContentDescription("Settings, Phone and automation").fetchSemanticsNodes().size)
    }

    private fun showDelivery(error: String) = show {
        DeliveryBlock(DeliveryStatus(DeliveryState.GAVE_UP, listOf("Telegram"), attempts = 2, lastError = error), at = null, onRetry = {})
    }

    @Test
    fun `a removed channel opens Integrations, and another error has no link`() {
        showDelivery(OutboxError.CHANNEL_REMOVED.code)
        compose.onNodeWithContentDescription("Settings, Integrations").performClick()
        assertEquals(listOf(SettingsDestination.Integrations), opened)
        scenario?.close()
        showDelivery("Telegram answered HTTP 502.")
        assertEquals(0, compose.onAllNodesWithContentDescription("Settings, Integrations").fetchSemanticsNodes().size)
    }
}
