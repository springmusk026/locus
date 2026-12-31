package dev.locus

import android.app.Application
import android.content.ComponentName
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.automation.AutomationRequest
import dev.locus.core.data.automation.Caller
import dev.locus.core.designsystem.LocusTheme
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals

/** Another app's request takes an answer only once it could be read (docs/design/android-bridge.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AutomationSheetTest {
    class Screen : ComponentActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            setContent { LocusTheme { AutomationSheet(prompt, answers) } }
        }
    }

    private companion object {
        val took = mutableListOf<String>()
        var prompt by mutableStateOf(prompt(off = true))
        val answers = AutomationAnswers(
            turnOn = { took += "on"; prompt = prompt.copy(off = false) },
            runOnce = { took += "once" }, always = { took += "always" }, never = { took += "never" }, decline = { took += "decline" },
        )

        fun prompt(off: Boolean, goesOut: Boolean = false, task: String = "Weather") =
            AutomationPrompt(AutomationRequest.RunTask(task, task), Caller("com.example.auto", "Auto"), off, goesOut)
    }

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, Screen::class.java))
    }

    private fun with(first: AutomationPrompt, block: () -> Unit) {
        took.clear()
        prompt = first
        ActivityScenario.launch(Screen::class.java).use { settle(); block() }
    }

    private fun secondTapAnswersNothing() = listOf(false, true).forEach { goesOut ->
        listOf(1L, 200L, 400L, 1_000L, 3_000L).forEach { later ->
            with(prompt(off = true, goesOut)) {
                val at = placeOf("Turn on")
                touch(at)
                letPass(later)
                touch(at)
                settle()
                assertEquals(listOf("on"), took, "the same place again after $later ms")
            }
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h740dp")
    fun `a second tap where Turn on was answers nothing on a small phone`() = secondTapAnswersNothing()

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun `a second tap where Turn on was answers nothing on a large phone`() = secondTapAnswersNothing()

    @Test
    @Config(qualifiers = "w411dp-h900dp")
    fun `an answer counts once its request has been there long enough`() {
        for ((label, answer) in listOf("Run once" to "once", "Always allow" to "always", "Never" to "never")) {
            with(prompt(off = false)) {
                // Another request takes its place: what was there long enough is the one before.
                prompt = prompt(off = false, task = "Backup")
                letPass(100)
                touch(placeOf(label))
                letPass(100)
                assertEquals(emptyList(), took, label)
                settle()
                touch(placeOf(label))
                letPass(100)
                assertEquals(listOf(answer), took)
            }
        }
    }
}
