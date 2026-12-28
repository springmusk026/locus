package dev.locus.feature.chat.voice

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.ApprovalPreview
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.ToolRisk
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertTrue

/** An approval longer than the screen opens at its first line, under the title bar, not at its buttons. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoiceApprovalInViewTest {
    private var animations = 1f

    @OptIn(ExperimentalTestApi::class)
    @get:Rule val compose = createEmptyComposeRule(object : MotionDurationScale { override val scaleFactor get() = animations })

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var asked by mutableStateOf(long("first"))

    @Before
    fun host() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        RuntimeEnvironment.setFontScale(2f)
    }

    private fun long(callId: String) = ApprovalRequest(
        "c", callId, "email_send", ToolRisk.NETWORK, "Send “The keys” to bo@example.com", "{}", flags = emptySet(),
        preview = ApprovalPreview(listOf(ApprovalPreview.Row("Message", "The keys are under the blue pot by the back door. ".repeat(12)))),
    )

    private fun opensAtItsTitle() = ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
        scenario.onActivity {
            it.setContent {
                LocusTheme {
                    VoiceScreen(
                        VoicePhase.TapApproval(asked, "It needs a tap."), 0f, VoiceEngine("On-device recognition", true, ""), asked,
                        onTap = {}, onAnswer = { _, _ -> }, onExit = {},
                    )
                }
            }
        }
        titleInView()
        // The next one takes its place while the reader is at the buttons.
        compose.onNodeWithText("Deny").performScrollTo()
        asked = long("second")
        titleInView()
    }

    private fun titleInView() {
        compose.waitForIdle()
        val header = compose.onNodeWithText("On-device recognition").getUnclippedBoundsInRoot()
        val title = compose.onNodeWithText("Send this email?").getUnclippedBoundsInRoot()
        assertTrue(title.top >= header.bottom && title.bottom < 400.dp, "header $header, title $title")
    }

    @Test
    fun `a long card opens at its title`() = opensAtItsTitle()

    @Test
    fun `a long card opens at its title with animations off`() {
        animations = 0f
        opensAtItsTitle()
    }
}
