package dev.locus.feature.chat.voice

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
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
 * Voice mode over the chat: touches don't reach the chat, TalkBack gets no screen-sized silent button,
 * and the chat underneath is out of TalkBack's reach while voice mode is open.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class VoiceSurfaceTest {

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

    @Test
    fun `voice mode blocks the chat without being a button itself`() {
        var chatTaps = 0
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize().hiddenUnderVoice(true)) {
                            TextButton(onClick = { chatTaps++ }, modifier = Modifier.fillMaxSize()) { Text("Send") }
                        }
                        VoiceSurface { Text("Listening") }
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)
        compose.onAllNodesWithText("Send").assertCountEquals(0)
        compose.onAllNodesWithText("Listening").assertCountEquals(1)
        compose.onRoot().performTouchInput { click(center) }
        compose.waitForIdle()
        assertEquals(0, chatTaps, "a tap on voice mode doesn't reach the chat underneath")
    }
}
