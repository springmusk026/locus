package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import org.robolectric.Shadows.shadowOf

/** Shows [content] in a themed activity and reads back the custom actions TalkBack would offer. */
internal class A11yHost(private val compose: ComposeTestRule) {
    private var scenario: ActivityScenario<ComponentActivity>? = null

    fun register() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    fun close() {
        scenario?.close()
    }

    fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { content() } }
        }
        compose.waitForIdle()
    }

    private val hasActions = SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions)

    /** The custom actions of the one node that has any. */
    fun actions(): List<CustomAccessibilityAction> {
        compose.waitForIdle()
        val config = compose.onNode(hasActions).fetchSemanticsNode().config
        // TalkBack only offers custom actions on a node it can focus: one that's tappable or speaks.
        check(SemanticsActions.OnClick in config || SemanticsProperties.Text in config || SemanticsProperties.ContentDescription in config) {
            "custom actions on a node TalkBack can't focus"
        }
        return config[SemanticsActions.CustomActions]
    }

    fun hasAny(): Boolean = compose.onAllNodes(hasActions).fetchSemanticsNodes().isNotEmpty()

    fun labels(): List<String> = actions().map { it.label }

    fun invoke(label: String) {
        val action = actions().first { it.label == label }
        compose.runOnUiThread { action.action() }
        compose.waitForIdle()
    }

    fun isHeading(text: String): Boolean =
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Text, listOf(androidx.compose.ui.text.AnnotatedString(text))))
            .fetchSemanticsNode().config.getOrNull(SemanticsProperties.Heading) != null
}
