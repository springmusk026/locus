package dev.locus.feature.library

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextDirection
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.home.ProfileLine
import dev.locus.core.data.repository.AboutYou
import dev.locus.core.data.repository.ProfileEntry
import dev.locus.core.designsystem.LocusTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertTrue

/** What Locus knows about the user, written in Arabic, in an English app (#974). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class ArabicNotesTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun `an open note in Arabic reads right to left and starts at the right`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        val about = AboutYou(listOf(ProfileEntry(ProfileLine("يحب الشاي (الأخضر).", null))), size = 20)
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { LocusTheme(darkTheme = false) { LazyColumn { item { AboutYouSection(about, AboutYouActions()) } } } } }
            compose.onNode(hasText("يحب", substring = true) and hasClickAction()).performClick()
            compose.waitForIdle()
            val note = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNodes()
                .filter { node -> node.layout().layoutInput.text.text.startsWith("يحب") }.last()
            val layout = note.layout()
            assertTrue(layout.layoutInput.style.textDirection == TextDirection.Content)
            assertTrue(note.boundsInRoot.left + layout.getLineRight(0) > 300f, "at the right: ${note.boundsInRoot}")
        }
    }

    private fun androidx.compose.ui.semantics.SemanticsNode.layout(): TextLayoutResult =
        mutableListOf<TextLayoutResult>().also { config[SemanticsActions.GetTextLayoutResult].action!!(it) }.single()
}
