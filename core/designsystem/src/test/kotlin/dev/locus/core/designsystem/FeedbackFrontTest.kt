package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertSame

/** A message from above the screens shows in the host of the one in front, above its bottom bar. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FeedbackFrontTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Before
    fun host() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @Test
    fun `the front host is the open screen's own, and the app's where it has none`() {
        lateinit var app: LocusFeedbackState
        val screens = mutableMapOf<String, LocusFeedbackState>()
        var open by mutableStateOf(listOf<String>())
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity {
                it.setContent {
                    app = rememberLocusFeedbackState()
                    ProvideLocusFeedback(app) {
                        open.forEach { name ->
                            androidx.compose.runtime.key(name) { ProvideLocusFeedback(rememberLocusFeedbackState().also { host -> screens[name] = host }) {} }
                        }
                    }
                }
            }
            fun show(vararg names: String) = compose.runOnIdle { open = names.toList() }.also { compose.waitForIdle() }
            compose.waitForIdle()
            assertSame(app, app.front)
            show("chat")
            assertSame<LocusFeedback>(screens.getValue("chat"), app.front)
            // One slides in over the other, then the other is gone.
            show("chat", "browser")
            assertSame<LocusFeedback>(screens.getValue("browser"), app.front)
            show("browser")
            assertSame<LocusFeedback>(screens.getValue("browser"), app.front)
            show()
            assertSame(app, app.front)
        }
    }
}
