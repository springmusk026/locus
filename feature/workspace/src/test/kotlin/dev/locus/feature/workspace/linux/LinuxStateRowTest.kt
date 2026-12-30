package dev.locus.feature.workspace.linux

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.linux.InstallEstimate
import dev.locus.core.data.linux.LinuxOperation
import dev.locus.core.data.linux.LinuxPanel
import dev.locus.core.data.linux.LinuxUpdateReport
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.linux.AndroidKillNotice
import dev.locus.core.linux.EngineText
import dev.locus.core.linux.LinuxEnvironment
import kotlin.test.assertEquals
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Workspace's Linux row says every state in words, not by colour alone, and opens its page (docs/design/linux-setup.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1000dp-mdpi")
class LinuxStateRowTest {
    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun registerHost() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private val installed = LinuxPanel.Installed("3.24.3", 0, emptyList(), killed = null)
    private val service = LinuxEnvironment.ServiceStatus("web", "serve", running = true, lostOnRestart = false, startedAt = 0)
    private val kill = AndroidKillNotice("service web", 0, AndroidKillNotice.Kind.Service, "web")

    private fun says(state: LinuxUiState, words: String) {
        var opened = 0
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { LinuxStateRow(state, onOpen = { opened++ }) } }
        }
        compose.onNodeWithText(words, substring = true).assertExists().performClick()
        compose.runOnIdle { assertEquals(1, opened) }
        scenario?.close()
    }

    @Test
    fun `there's a terminal to open only while Linux is there`() {
        fun working(operation: LinuxOperation) = LinuxPanel.Working(operation, EngineText.Plain(""), null, cancellable = false)
        val with = listOf(installed, working(LinuxOperation.Repair), working(LinuxOperation.Packages), working(LinuxOperation.Update))
        val without = listOf(
            LinuxPanel.NotInstalled(InstallEstimate.of(emptySet())), LinuxPanel.Failed(EngineText.Plain("")), LinuxPanel.Unavailable(EngineText.Plain("")),
            working(LinuxOperation.Install), working(LinuxOperation.Remove),
        )
        assertEquals(with, (with + without).filter { it.isInstalled })
    }

    @Test
    fun `not installed`() = says(LinuxUiState(LinuxPanel.NotInstalled(InstallEstimate.of(emptySet()))), "Not installed")

    @Test
    fun `working says what and the step`() =
        says(LinuxUiState(LinuxPanel.Working(LinuxOperation.Install, EngineText.Plain("Unpacking"), 0.5f, cancellable = true)), "Installing · Unpacking")

    @Test
    fun failed() = says(LinuxUiState(LinuxPanel.Failed(EngineText.Plain("No internet"))), "Linux couldn't be installed")

    @Test
    fun ready() = says(LinuxUiState(installed), "Ready · No programs running")

    @Test
    fun `ready with a program running`() = says(LinuxUiState(installed.copy(services = listOf(service))), "Ready · 1 program running")

    @Test
    fun `an update waits behind what's running`() = says(LinuxUiState(installed.copy(updateTo = "3.25.0")), "Alpine 3.25.0 is available")

    @Test
    fun `stopped by Android`() = says(LinuxUiState(installed.copy(killed = kill)), "Android stopped a Linux program")

    @Test
    fun `an unfinished update comes before a kill, and a failed operation before both`() {
        val pending = LinuxUpdateReport("3.24.3", "3.25.0", reinstalled = emptyList(), failed = emptyList(), pending = listOf("git"), backup = null, backedUp = emptyList(), finished = false)
        val both = LinuxUiState(installed.copy(killed = kill), update = pending)
        says(both, "Your packages aren't all back yet")
        says(both.copy(error = EngineText.Plain("apk failed")), "That didn't work")
    }
}
