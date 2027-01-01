package dev.locus.core.data.device

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [dev.locus.core.model.DeviceState.screenOn] as the real [AndroidDeviceConditions] reads it from Android. */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class ScreenOnTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val power = shadowOf(app.getSystemService(PowerManager::class.java))

    private fun screen(on: Boolean) {
        power.turnScreenOn(on)
        app.sendBroadcast(Intent(if (on) Intent.ACTION_SCREEN_ON else Intent.ACTION_SCREEN_OFF))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `it follows the screen, and starts with what it is`() {
        screen(on = false)
        val conditions = AndroidDeviceConditions(app)
        assertFalse(conditions.state.value.screenOn)
        screen(on = true)
        assertTrue(conditions.state.value.screenOn)
        screen(on = false)
        assertFalse(conditions.state.value.screenOn)
    }
}
