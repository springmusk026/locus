package dev.locus.feature.chat.agents

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalShortened
import dev.locus.core.designsystem.LocusTheme
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** The note under an item shortened for storage, in each state: its full text on the phone, not on it, not shortened. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class ExternalShortenedUiTest {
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
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false) { Column { content() } } } }
        compose.waitForIdle()
    }

    private val shortened = ExternalItem.Agent("a1", "Start […] end", shortened = ExternalShortened("a1.txt"))

    @Test
    fun `with its full text on the phone it says so and offers Share as a button`() {
        show { ShortenedNote(shortened, mapOf("a1" to File("a1.txt"))) }
        compose.onNodeWithText("Shortened to save space").assertExists()
        compose.onNodeWithText("Share full text").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
    }

    @Test
    fun `without it, only the words`() {
        show { ShortenedNote(shortened, emptyMap()) }
        compose.onNodeWithText("Shortened to save space. The full text isn't on this phone.").assertExists()
        compose.onNodeWithText("Share full text").assertDoesNotExist()
    }

    @Test
    fun `an item kept whole has no note`() {
        show { ShortenedNote(ExternalItem.Agent("a1", "All of it"), mapOf("a1" to File("a1.txt"))) }
        compose.onNodeWithText("Shortened to save space", substring = true).assertDoesNotExist()
    }
}
