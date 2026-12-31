package dev.locus

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.device.PermissionRationale
import dev.locus.core.data.device.PhoneRequest
import dev.locus.core.designsystem.LocusTheme
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a tool asks through the screen (docs/design/android-bridge.md) is still asked, once, after the phone turns. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneRequestScreenTest {
    class Screen : ComponentActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            setContent { LocusTheme { PhoneRequestScreen(request) { id, value -> answers += id to value } } }
        }
    }

    private companion object {
        var request: PhoneRequest? = null
        val answers = mutableListOf<Pair<Long, Any?>>()
    }

    private val calendar = PhoneRequest.Permissions(
        7, listOf(Manifest.permission.WRITE_CALENDAR), PermissionRationale("Let Locus use your calendar", "To add the event", "Turn it on in Settings"),
    )

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, Screen::class.java))
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        request = calendar
        answers.clear()
    }

    @Test
    fun `the explanation before Android's prompt stays when the phone turns, and its answer goes to the request`() {
        ActivityScenario.launch(Screen::class.java).use { scenario ->
            settle()
            assertTrue(shows(calendar.rationale.title), said())
            scenario.recreate()
            settle()
            assertTrue(shows(calendar.rationale.title), said())
            assertTrue(answers.isEmpty())
            tap(ApplicationProvider.getApplicationContext<Context>().getString(dev.locus.feature.settings.R.string.settings_phone_not_now))
            settle()
            assertEquals(listOf<Pair<Long, Any?>>(7L to false), answers)
            assertFalse(shows(calendar.rationale.title))
        }
    }
}
