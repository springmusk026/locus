package dev.locus.feature.settings

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.designsystem.UiText
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.NetworkDefaults
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProxyConfig
import dev.locus.core.model.ProxyType
import dev.locus.core.model.SiteLogin
import dev.locus.core.model.SshHost
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Where the Settings editors send and save what's typed: only to an address the user finished, and never over another login unasked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h1600dp")
class KeyDestinationTest {
    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val openAi = ProviderConfig("p", "OpenAI", ApiFormat.OPENAI_CHAT, "https://api.openai.test/v1", "gpt")

    @Before
    fun registerHost() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false) { content() } } }
        compose.waitForIdle()
    }

    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)
    private fun field(id: Int) = compose.onNode(hasSetTextAction() and hasText(text(id)))
    private fun pastTheTypingPause() {
        // First what's on screen now (a sheet that just opened), so its pause starts before the clock moves.
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
    }

    @Test
    fun `the model list loads by itself only from the server the provider was opened with`() {
        fun loads(address: String, opened: ProviderConfig = openAi) = loadsModelsByItself(opened, address)
        assertTrue(loads("https://api.openai.test/v1"))
        assertTrue(loads("https://api.openai.test/v2"))
        for (other in listOf("https://api.openai.tes", "https://api.openai.test:8443/v1", "http://api.openai.test/v1", "https://me@api.openai.test/v1", "https://api.openai.test.evil.test/v1", "")) {
            assertFalse(loads(other), other)
        }
        val public = openAi.copy(baseUrl = "http://models.example.com/v1")
        assertFalse(loads(public.baseUrl, public))
        val home = openAi.copy(baseUrl = "http://192.168.1.20:11434/v1")
        assertTrue(loads(home.baseUrl, home))
        assertFalse(loads(openAi.baseUrl, openAi.copy(addressUnconfirmed = true)))
        // Nothing to fetch: Claude on Bedrock has a built-in list.
        assertTrue(loads("https://bedrock-mantle.eu-west-1.api.aws/anthropic", ProviderConfig("b", "Bedrock", ApiFormat.ANTHROPIC_MESSAGES, "https://bedrock-mantle.us-east-1.api.aws/anthropic", "m")))
    }

    @Test
    fun `an edited address is contacted when the user taps Load models`() {
        val asked = mutableListOf<String>()
        show {
            ModelsSettings(
                SettingsUiState(loading = false, providers = listOf(ProviderRow(openAi, hasKey = true, isDefault = true))),
                onBack = {}, onSaveProvider = { _, _, _, _, _ -> }, onDeleteProvider = {}, onSetDefault = {}, onModelAction = { _, _ -> },
                onListModels = { config, _, _ -> asked += config.baseUrl },
            )
        }
        compose.onNodeWithText("OpenAI").performClick()
        pastTheTypingPause()
        assertEquals(listOf("https://api.openai.test/v1"), asked)

        field(R.string.settings_models_base_url).performTextReplacement("https://api.example.co")
        pastTheTypingPause()
        field(R.string.settings_models_base_url).performTextReplacement("https://api.example.com/v1")
        pastTheTypingPause()
        assertEquals(1, asked.size, asked.toString())
        compose.onNodeWithText(text(R.string.settings_models_load)).performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("https://api.example.com/v1", asked.last())
    }

    @Test
    fun `an address changed outside Locus offers no Load models, and says a save comes first`() {
        val asked = mutableListOf<String>()
        show { Models(openAi.copy(addressUnconfirmed = true), onListModels = { asked += it.baseUrl }) }
        compose.onNodeWithText("OpenAI").performClick()
        pastTheTypingPause()
        compose.onNodeWithText(text(R.string.settings_models_address_changed)).assertExists()
        compose.onNodeWithText(text(R.string.settings_models_load)).assertDoesNotExist()
        field(R.string.settings_models_base_url).performTextReplacement("https://api.example.com/v1")
        pastTheTypingPause()
        compose.onNodeWithText(text(R.string.settings_models_load)).assertDoesNotExist()
        assertTrue(asked.isEmpty())
    }

    @Test
    fun `a provider with a form of its own says that its address waits too`() {
        val cases = listOf(
            ProviderConfig("a", "Azure", ApiFormat.OPENAI_CHAT, "https://mine.openai.azure.com/openai/v1", "gpt") to R.string.settings_models_address_changed,
            ProviderConfig("b", "Bedrock", ApiFormat.ANTHROPIC_MESSAGES, "https://bedrock-mantle.us-east-1.api.aws/anthropic", "m") to R.string.settings_models_address_changed,
            ProviderConfig("c", "ChatGPT", ApiFormat.CHATGPT, ProviderConfig.CHATGPT_BASE_URL, "m", requiresKey = false) to R.string.settings_models_signin_unconfirmed,
            ProviderConfig("d", "Ollama", ApiFormat.OPENAI_CHAT, "http://models.example.com/v1", "m", requiresKey = false) to R.string.settings_models_address_changed_no_key,
        )
        var shown by mutableStateOf(cases.first().first)
        show { key(shown.id) { Models(shown) } }
        for ((provider, note) in cases) {
            listOf(true, false).forEach { waits ->
                shown = provider.copy(id = "${provider.id}-$waits", addressUnconfirmed = waits)
                compose.waitForIdle()
                compose.onNodeWithText(provider.name).performClick()
                compose.waitForIdle()
                compose.onAllNodesWithText(text(note), substring = true).assertCountEquals(if (waits) 1 else 0)
            }
        }
    }

    @Test
    fun `the note under Load models mentions a key only for a provider that has one`() {
        val home = ProviderConfig("o", "Ollama", ApiFormat.OPENAI_CHAT, "http://localhost:11434/v1", "llama", requiresKey = false)
        show { Models(home) }
        compose.onNodeWithText("Ollama").performClick()
        compose.waitForIdle()
        field(R.string.settings_models_base_url).performTextReplacement("http://192.168.1.20:11434/v1")
        pastTheTypingPause()
        compose.onNodeWithText(text(R.string.settings_models_load_note_no_key)).assertExists()
        compose.onNodeWithText(text(R.string.settings_models_load_note)).assertDoesNotExist()
    }

    /** Settings → Models with one saved provider. */
    @Composable
    private fun Models(provider: ProviderConfig, onSave: (SaveResult) -> Unit = {}, onListModels: (ProviderConfig) -> Unit = {}) = ModelsSettings(
        SettingsUiState(loading = false, providers = listOf(ProviderRow(provider, hasKey = provider.requiresKey, isDefault = true))),
        onBack = {}, onSaveProvider = { _, _, _, _, done -> onSave(done) }, onDeleteProvider = {}, onSetDefault = {},
        onModelAction = { _, _ -> }, onListModels = { config, _, _ -> onListModels(config) },
    )

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun `a provider that can't be saved keeps its editor open and says why on screen`() {
        show { Models(openAi, onSave = { done -> done(UiText.Plain("Keys are closed")) }) }
        compose.onNodeWithText("OpenAI").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(text(R.string.settings_models_save)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Keys are closed").assertIsDisplayed()
        field(R.string.settings_models_base_url).assertExists()
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun `a machine that can't be saved keeps its editor open and says why on screen`() {
        val saved = SshHost("h", "box", "10.0.0.5", 22, "me", fingerprint = "SHA256:abc")
        show {
            SshSettings(SettingsUiState(loading = false, sshHosts = listOf(saved)), onBack = {}, onProbe = { _, _, _ -> }, onSaveSsh = { _, _, _, _, done -> done(UiText.Plain("Keys are closed")) }, onDeleteSsh = {})
        }
        compose.onNodeWithText("box").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(text(R.string.settings_ssh_trust_and_save)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Keys are closed").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun `the default proxy's form stays open until it's saved`() {
        val answers = ArrayDeque(listOf(UiText.Plain("Keys are closed"), null))
        val proxy = ProxyConfig(ProxyType.HTTP, "proxy.corp", 3128)
        show {
            NetworkSettings(
                NetworkUiState(NetworkDefaults(proxy = proxy)), onBack = {}, onImport = {}, onDismissMessage = {},
                onSetProxy = { _, _, done -> done(answers.removeFirst()) }, onSetTrustedByAll = { _, _ -> }, onRemove = {},
            )
        }
        compose.onNodeWithText("proxy.corp", substring = true).performClick()
        compose.waitForIdle()
        fun save() = compose.onNodeWithText(text(R.string.settings_network_save)).performClick()
        save()
        compose.onNodeWithText("Keys are closed").assertIsDisplayed()
        save()
        compose.waitForIdle()
        compose.onNodeWithText("Keys are closed").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.settings_network_save)).assertDoesNotExist()
    }

    @Test
    fun `the host key shown and saved is the one of the address in the fields`() {
        val saved = SshHost("h", "box", "10.0.0.5", 22, "me", fingerprint = "SHA256:old")
        val probes = mutableListOf<(Result<String>) -> Unit>()
        show {
            SshSettings(SettingsUiState(loading = false, sshHosts = listOf(saved)), onBack = {}, onProbe = { _, _, done -> probes += done }, onSaveSsh = { _, _, _, _, _ -> }, onDeleteSsh = {})
        }
        compose.onNodeWithText("box").performClick()
        compose.waitForIdle()
        val trust = compose.onNodeWithText(text(R.string.settings_ssh_trust_and_save))
        fun check() = compose.onNodeWithText(text(R.string.settings_ssh_check)).performClick()

        field(R.string.settings_ssh_host).performTextReplacement("10.0.0.6")
        check()
        // Edited while the check runs: its answer is for the address before.
        field(R.string.settings_ssh_host).performTextReplacement("10.0.0.7")
        probes.single()(Result.success("SHA256:six"))
        compose.waitForIdle()
        compose.onNodeWithText("SHA256:six").assertDoesNotExist()
        trust.assertIsNotEnabled()

        check()
        probes.last()(Result.success("SHA256:seven"))
        compose.waitForIdle()
        compose.onNodeWithText("SHA256:seven").assertExists()
        trust.assertIsEnabled()
    }

    @Test
    fun `a login for a site that has one asks before replacing it`() {
        val saves = mutableListOf<SiteLogin>()
        val github = SiteLogin("1", "https://github.com", "alice", "pw", label = "Work")
        val other = SiteLogin("2", "https://example.org", "bob", "pw2", label = "Forum")
        show {
            SavedLoginsSettings(SavedLoginsState(loading = false, logins = listOf(github, other)), onBack = {}, onSave = { l, _ -> saves += l }, onDelete = { _, _ -> }, initialEditing = other)
        }
        compose.onNodeWithText(text(R.string.settings_logins_replaces, "Work")).assertDoesNotExist()
        field(R.string.settings_logins_site).performTextReplacement("github.com")
        compose.waitForIdle()
        compose.onNodeWithText(text(R.string.settings_logins_replaces, "Work")).assertExists()
        compose.onNodeWithText(text(R.string.settings_logins_save)).performClick()
        compose.waitForIdle()
        assertTrue(saves.isEmpty())
        compose.onNodeWithText(text(R.string.settings_logins_replace_confirm)).performClick()
        compose.waitForIdle()
        assertEquals("https://github.com", saves.single().origin)
    }
}
