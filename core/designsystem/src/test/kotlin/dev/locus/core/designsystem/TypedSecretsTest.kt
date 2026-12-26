package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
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
 * A secret typed into a form (#554) is forgotten when the form leaves for good, but not when the app lock only sets
 * the screen aside: the lock brings the form back on unlock, and the key pasted into it must come back too.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TypedSecretsTest {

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

    /** The form is shown while [shown]; [locked] is what the lock gate reports. Returns the field's state, as last composed. */
    private fun form(shown: MutableState<Boolean>, locked: MutableState<Boolean>): () -> MutableState<String>? {
        var field: MutableState<String>? = null
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                ParkableContent(parked = { locked.value }) {
                    field = if (shown.value) rememberTypedSecret("ssh-key:host") else null
                }
            }
        }
        compose.waitForIdle()
        return { field }
    }

    @Test
    fun `a secret set aside by the app lock comes back on unlock`() {
        val shown = mutableStateOf(true)
        val locked = mutableStateOf(false)
        val field = form(shown, locked)
        scenario!!.onActivity { field()!!.value = "-----BEGIN OPENSSH PRIVATE KEY-----" }
        compose.waitForIdle()
        // Locked: the gate takes the screen out of composition, then brings it back on unlock.
        scenario!!.onActivity { locked.value = true; shown.value = false }
        compose.waitForIdle()
        scenario!!.onActivity { locked.value = false; shown.value = true }
        compose.waitForIdle()
        assertEquals("-----BEGIN OPENSSH PRIVATE KEY-----", field()!!.value)
    }

    @Test
    fun `a draft with secrets survives recreation, and is forgotten when its form closes`() {
        class Draft { var proxyPassword = "" }
        val shown = mutableStateOf(true)
        var draft: Draft? = null
        val content: (ComponentActivity) -> Unit = { it.setContent { draft = if (shown.value) rememberTypedDraft("provider-network:p") { Draft() } else null } }
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity(content)
        compose.waitForIdle()
        scenario!!.onActivity { draft!!.proxyPassword = "typed" }
        scenario!!.recreate().onActivity(content)
        compose.waitForIdle()
        assertEquals("typed", draft!!.proxyPassword)
        scenario!!.onActivity { shown.value = false }
        compose.waitForIdle()
        scenario!!.onActivity { shown.value = true }
        compose.waitForIdle()
        assertEquals("", draft!!.proxyPassword)
    }

    @Test
    fun `a secret whose form closed is forgotten`() {
        val shown = mutableStateOf(true)
        val locked = mutableStateOf(false)
        val field = form(shown, locked)
        scenario!!.onActivity { field()!!.value = "secret" }
        compose.waitForIdle()
        scenario!!.onActivity { shown.value = false }
        compose.waitForIdle()
        scenario!!.onActivity { shown.value = true }
        compose.waitForIdle()
        assertEquals("", field()!!.value)
    }
}
