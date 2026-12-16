package dev.locus.feature.workspace.terminal

import android.content.ComponentName
import android.content.Context
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import dev.locus.core.designsystem.LocusTheme
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The terminal raises the keyboard for its own view; when the last tab closes and that view goes, the
 * keyboard goes too, instead of staying up over "No terminal open".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TerminalKeyboardTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val imm get() = shadowOf(context.getSystemService(InputMethodManager::class.java))

    private var open by mutableStateOf(true)
    private var terminal: View? = null

    @Before
    fun registerHost() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    /** As TerminalRoute: a focusable view while a tab is open, the empty state after, and the effect over both. */
    private fun show() {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    KeyboardDownWithoutTerminal(noTerminal = !open)
                    if (open) {
                        AndroidView(factory = { c -> View(c).apply { isFocusable = true; isFocusableInTouchMode = true; terminal = this } })
                    } else {
                        Text("No terminal open")
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    /** A tap on the terminal, as LocusTerminalViewClient.onSingleTapUp does it. */
    private fun tapTerminal() {
        scenario!!.onActivity {
            val v = terminal!!
            v.requestFocus()
            it.getSystemService(InputMethodManager::class.java).showSoftInput(v, 0)
        }
        compose.waitForIdle()
    }

    @Test
    fun `closing the last tab lowers the keyboard the terminal raised`() {
        show()
        tapTerminal()
        assertTrue(imm.isSoftInputVisible, "the tap raised the keyboard")
        open = false
        compose.waitForIdle()
        assertFalse(imm.isSoftInputVisible, "the keyboard went with the last tab")
    }

    @Test
    fun `while a tab is open the keyboard stays`() {
        show()
        tapTerminal()
        compose.waitForIdle()
        assertTrue(imm.isSoftInputVisible)
    }
}
