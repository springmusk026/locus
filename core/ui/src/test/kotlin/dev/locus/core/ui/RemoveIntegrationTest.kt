package dev.locus.core.ui

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.integrations.Integration
import dev.locus.core.agent.integrations.Integrations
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

/** Remove closes the sheet once the integration is gone; when it can't be removed, the sheet stays and says why. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h800dp")
class RemoveIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val answers = ArrayDeque(listOf(Result.failure(IllegalStateException("Keys are closed")), Result.success(Unit)))
    private var closed = 0

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun check(sheet: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false) { sheet() } } }
        compose.waitForIdle()
        remove()
        compose.onNodeWithText("Keys are closed").assertIsDisplayed()
        assertEquals(0, closed)
        remove()
        assertEquals(1, closed)
    }

    /** The sheet's Remove, then the confirmation's, which opens on top. */
    private fun remove() {
        compose.onNodeWithText("Remove").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText("Remove").onLast().performClick()
        compose.waitForIdle()
    }

    private fun reachMe(integration: Integration) = check {
        val actions = ReachMeActions({ _, done -> done(null) }, { _, _, _, _ -> }, { _, _, _, _ -> }, { _, done -> done(answers.removeFirst()) })
        ReachMeSheet(integration, hasKey = true, actions = actions, onDismiss = { closed++ })
    }

    @Test
    fun telegram() = check {
        TelegramSheet(Integrations.telegram, hasKey = true, actions = TelegramActions({}, { _, _ -> }, { _, _, _ -> }, { _, _, _ -> }, { it(answers.removeFirst()) }), onDismiss = { closed++ })
    }

    @Test
    fun email() = check {
        EmailSheet(Integrations.email, hasKey = true, actions = EmailActions({ it(null) }, { _, _ -> }, { _, _ -> }, { _, _ -> }, { it(answers.removeFirst()) }), onDismiss = { closed++ })
    }

    @Test
    fun gotify() = reachMe(Integrations.gotify)

    @Test
    fun matrix() = reachMe(Integrations.matrix)
}
