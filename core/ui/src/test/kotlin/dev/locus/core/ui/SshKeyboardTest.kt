package dev.locus.core.ui

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasImeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.input.ImeAction
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.SshAuth
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The keyboard leads through an SSH machine's fields: Next while there is one, Done at the secret, which is the last. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h900dp")
class SshKeyboardTest {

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

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false) { Column { content() } } } }
    }

    private fun assertAction(label: String, action: ImeAction) {
        compose.onNode(hasSetTextAction() and hasText(label)).assert(hasImeAction(action))
    }

    @Test
    fun `the address leads on to the next field`() {
        show { SshAddressFields("", {}, "22", {}, hostLabel = "Host", portLabel = "Port") }
        assertAction("Host", ImeAction.Next)
        assertAction("Port", ImeAction.Next)
    }

    @Test
    fun `a password is the last field`() {
        show { SshAuthFields(SshAuth.PASSWORD, {}, "", {}, "", {}, "", {}, needsSecret = true) }
        assertAction("Password", ImeAction.Done)
    }

    @Test
    fun `a key's passphrase is the last field`() {
        show { SshAuthFields(SshAuth.KEY, {}, "", {}, "", {}, "", {}, needsSecret = true) }
        compose.onNode(hasImeAction(ImeAction.Done)).assertExists()
    }
}
