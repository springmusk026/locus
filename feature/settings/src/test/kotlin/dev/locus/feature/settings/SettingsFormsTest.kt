package dev.locus.feature.settings

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.SettingsDestination
import dev.locus.feature.settings.ondevice.UrlSheet
import dev.locus.core.model.SshHost
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** Settings' forms never lose what was typed: Back, a swipe or a tap outside asks first (docs/design/design-system.md, "Sheets"). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1600dp-mdpi")
class SettingsFormsTest {
    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val claude = ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.test", "claude-sonnet-4-5")
    private val mine = ProviderConfig("o", "My server", ApiFormat.OPENAI_CHAT, "https://models.test/v1", "qwen3")
    private val state = SettingsUiState(
        loading = false,
        providers = listOf(ProviderRow(claude, hasKey = true, isDefault = true), ProviderRow(mine, hasKey = true, isDefault = false)),
        integrations = Integrations.all.map { it to false },
        sshHosts = listOf(SshHost("h1", "homelab", "10.0.0.5", 22, "maya", fingerprint = "SHA256:abc")),
    )

    @Before
    fun registerHost() = shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java)).let {}

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false, content = content) } }
        compose.waitForIdle()
    }

    private fun page(page: SettingsDestination, onSetDefault: (String) -> Unit = {}) = show {
        SettingsScreen(
            state = state, initialPage = page, onBack = {}, onOpenConnectors = {},
            onSaveProvider = { _, _, _, _, _ -> }, onDeleteProvider = {}, onSetDefault = onSetDefault, onSetPolicy = { _, _ -> }, onSaveInstructions = {},
            onProbe = { _, _, _ -> }, onSaveSsh = { _, _, _, _, _ -> }, onDeleteSsh = {}, onModelAction = { _, _ -> }, onSetIntegrationKey = { _, _, _ -> },
        )
    }

    private fun row(text: String): SemanticsNodeInteraction {
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))
        return compose.onAllNodesWithText(text).onFirst()
    }

    private fun tap(text: String) {
        compose.onAllNodesWithText(text).onLast().performClick()
        compose.waitForIdle()
    }

    private fun type(text: String) {
        compose.onAllNodes(hasSetTextAction()).onFirst().performTextInput(text)
        compose.waitForIdle()
    }

    private val sheet get() = ShadowDialog.getLatestDialog() as ComponentDialog

    private fun back() {
        val dialog = sheet
        scenario!!.onActivity { dialog.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun asksFirst() {
        val form = sheet
        back()
        assertTrue(form.isShowing, "the form is still there")
        compose.onNodeWithText(context.getString(dev.locus.core.designsystem.R.string.designsystem_discard_title)).assertIsDisplayed()
    }

    private fun network() = show { NetworkSettings(NetworkUiState(), onBack = {}, onImport = {}, onDismissMessage = {}, onSetProxy = { _, _, _ -> }, onSetTrustedByAll = { _, _ -> }, onRemove = {}) }

    @Test
    fun `the proxy form asks before it closes with something typed`() {
        network()
        row(context.getString(R.string.settings_network_no_proxy)).performClick()
        compose.waitForIdle()
        tap(context.getString(R.string.settings_network_use_proxy))
        type("proxy.corp")
        asksFirst()
    }

    @Test
    fun `an untouched form closes at once`() {
        network()
        row(context.getString(R.string.settings_network_no_proxy)).performClick()
        compose.waitForIdle()
        val form = sheet
        back()
        assertFalse(form.isShowing)
    }

    @Test
    fun `a new machine isn't lost`() {
        page(SettingsDestination.Ssh)
        row(context.getString(R.string.settings_ssh_add)).performClick()
        compose.waitForIdle()
        type("nas")
        asksFirst()
    }

    @Test
    fun `a new login isn't lost`() {
        show { SavedLoginsSettings(SavedLoginsState(loading = false), onBack = {}, onSave = { _, _ -> }, onDelete = { _, _ -> }) }
        row(context.getString(R.string.settings_logins_add)).performClick()
        compose.waitForIdle()
        type("example.org")
        asksFirst()
    }

    @Test
    fun `an integration's key isn't lost`() {
        page(SettingsDestination.Integrations)
        row("Brave Search").performClick()
        compose.waitForIdle()
        type("typed-key")
        asksFirst()
    }

    @Test
    fun `a helper prompt isn't lost`() {
        page(SettingsDestination.Extras)
        row(context.getString(dev.locus.core.designsystem.R.string.designsystem_helper_prompt_title)).performClick()
        compose.waitForIdle()
        type("Shorter. ")
        asksFirst()
    }

    @Test
    fun `the chosen helper model isn't lost`() {
        page(SettingsDestination.Extras)
        row(context.getString(R.string.settings_extras_helper_title)).performClick()
        compose.waitForIdle()
        tap("My server")
        asksFirst()
    }

    @Test
    fun `a header being added isn't lost`() {
        show {
            ProviderNetworkSheet(
                "o", "My server", signsIn = false, draft = androidx.compose.runtime.remember { NetworkDraft(mine.network) },
                defaults = dev.locus.core.model.NetworkDefaults(), savedSecrets = dev.locus.core.data.network.SavedNetworkSecrets(), onDismiss = {},
            )
        }
        tap(context.getString(R.string.settings_pnet_header_add))
        type("X-Team")
        asksFirst()
    }

    @Test
    fun `an address to download a model from isn't lost`() {
        show { UrlSheet(onCheck = {}, onDismiss = {}) }
        type("https://example.org/model.gguf")
        asksFirst()
    }

    /** It used to close the form, and what was typed was gone without a question. */
    @Test
    fun `Make default keeps the form open with what was typed`() {
        var default: String? = null
        page(SettingsDestination.Models, onSetDefault = { default = it })
        row("My server").performClick()
        compose.waitForIdle()
        type("Home ")
        val form = sheet
        compose.onNodeWithText(context.getString(R.string.settings_models_make_default)).performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("o", default)
        assertTrue(form.isShowing)
        compose.onNodeWithText("Home My server").assertExists()
        compose.onNodeWithText(context.getString(R.string.settings_models_make_default)).assertDoesNotExist()
    }
}
