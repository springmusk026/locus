package dev.locus.core.ui

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.agent.integrations.Telegram
import dev.locus.core.designsystem.LocusTheme
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Two chats that messaged the bot, and [saved] as the chat already linked. */
internal fun finding(saved: Long?) = TelegramActions(
    savedChatId = { done -> done(saved) },
    findChats = { _, done -> done(Result.success(Telegram.Discovery("locus_bot", listOf(Telegram.Chat(2, "Someone Else", "private"), Telegram.Chat(1, "Ada", "private"))))) },
    test = { _, _, _ -> },
    save = { _, _, _ -> },
    remove = {},
)

/** Find my chat lists who messaged the bot; which one is the user's is only ever the user's pick. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h2000dp")
class TelegramPickChatTest {
    @get:Rule
    val compose = createEmptyComposeRule()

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

    private fun show(saved: Long?) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { TelegramSheet(Integrations.telegram, hasKey = true, actions = finding(saved), onDismiss = {}) } }
        }
        compose.onNodeWithText("Find my chat").performScrollTo().performClick()
        compose.waitForIdle()
    }

    @Test
    fun `a found chat is linked only once it's picked`() {
        show(saved = null)
        compose.onNodeWithText("Send a test").assertIsNotEnabled()
        compose.onNodeWithText("Ada", substring = true).performScrollTo().performClick()
        compose.onNodeWithText("Send a test").assertIsEnabled()
        compose.onNodeWithText("1").assertExists()
    }

    @Test
    fun `the linked chat stays linked when others are found`() {
        show(saved = 1)
        compose.onNodeWithText("1").assertExists()
        compose.onNodeWithText("Send a test").assertIsEnabled()
    }
}
