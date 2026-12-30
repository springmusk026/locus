package dev.locus

import android.app.Application
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.R
import dev.locus.core.designsystem.DarkStatus
import dev.locus.core.designsystem.LightStatus
import dev.locus.core.designsystem.LocusDarkColors
import dev.locus.core.designsystem.LocusLightColors
import dev.locus.core.designsystem.StatusColors
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** The notifications' colours are the design system's, which core/data and core/ondevice can't read (docs/design/needs-you.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NoticeColorsTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun check(locus: Color, states: StatusColors) {
        fun color(id: Int) = Color(ContextCompat.getColor(app, id))
        assertEquals(locus, color(R.color.data_notice_locus))
        assertEquals(locus, color(dev.locus.core.ondevice.R.color.ondevice_notice))
        assertEquals(listOf(states.caution, states.live, states.critical), listOf(R.color.data_notice_waiting, R.color.data_notice_done, R.color.data_notice_failed).map(::color))
    }

    @Test
    fun light() = check(LocusLightColors.primary, LightStatus)

    @Test
    @Config(qualifiers = "+night")
    fun dark() = check(LocusDarkColors.primary, DarkStatus)
}
