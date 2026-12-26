package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.integrations.PublishHost
import dev.locus.core.data.publish.PublishedPage
import dev.locus.core.designsystem.LocusTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The publish sheet while its pages change under it (docs/design/publish.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h2400dp")
class PublishSheetTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `a page found online while the sheet is open is finished in its own sheet and in the update note`() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        val waiting = PublishedPage(
            id = "p1", host = "netlify", site = "11111111-2222-3333-4444-555555555555", url = "https://locus-x.netlify.app", title = "Garden notes",
            kind = PublishedPage.Kind.CHAT, source = "chat:c1", publishedAt = 1_795_400_000_000, unfinished = true, pending = "d1",
        )
        val pages = mutableStateOf(listOf(waiting))
        val ui = PublishUi(PublishSource.Chat("c1", "Chat", null, emptyList()), hosts = listOf(PublishHost.NETLIFY), host = PublishHost.NETLIFY, update = waiting)
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { LocusTheme { PublishSheet(ui, pages.value, PublishActions()) } } }
            val note = context.getString(R.string.chat_publish_processing_note, "Netlify")
            compose.onNodeWithText(context.getString(R.string.chat_publish_update_unfinished_note)).assertExists()
            compose.onNodeWithText("Garden notes").performScrollTo().performClick()
            compose.onNodeWithText(note).assertIsDisplayed()

            compose.runOnIdle { pages.value = listOf(waiting.copy(unfinished = false, pending = null)) }
            compose.onNodeWithText(note).assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.chat_publish_forget)).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.chat_publish_update_note)).assertExists()
        }
    }
}
