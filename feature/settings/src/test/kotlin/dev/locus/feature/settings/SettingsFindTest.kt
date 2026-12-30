package dev.locus.feature.settings

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.data.diagnostics.StorageArea
import dev.locus.core.data.diagnostics.StorageItem
import dev.locus.core.data.diagnostics.StorageReport
import dev.locus.core.data.updates.StoreUpdateState
import dev.locus.core.data.updates.UpdateAvailability
import dev.locus.core.data.updates.UpdateInfo
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.designsystem.UiText
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppearanceSettings
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.SettingsDestination
import dev.locus.core.model.SshHost
import dev.locus.core.model.ThemeMode
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The hub's search, its model card and its theme choice, and where each leads (docs/design/settings-search.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h640dp-mdpi")
class SettingsFindTest {
    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val claude = ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.test", "claude-sonnet-4-5")
    private val gemini = ProviderConfig("g", "Google Gemini", ApiFormat.OPENAI_CHAT, "https://gemini.test/v1", "gemini-2.5-pro")
    private val ready = SettingsUiState(
        loading = false,
        providers = listOf(ProviderRow(claude, hasKey = true, isDefault = true), ProviderRow(gemini, hasKey = true, isDefault = false)),
        integrations = Integrations.all.map { it to false },
        sshHosts = listOf(SshHost("h1", "homelab", "10.0.0.5", 22, "maya", fingerprint = "SHA256:abc")),
    )

    @Before
    fun registerHost() = shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java)).let {}

    @After
    fun closeHost() {
        scenario?.close()
        animations(1f)
    }

    private fun animations(scale: Float) = Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, scale)

    private fun show(
        state: SettingsUiState = ready,
        page: SettingsDestination? = null,
        updates: UpdatesUiState = UpdatesUiState(),
        onTheme: (ThemeMode) -> Unit = {},
        onModel: SetDefaultModel = { _, _, _, _ -> },
    ) = show(settings(state, page, updates, onTheme, onModel))

    private fun settings(
        state: SettingsUiState,
        page: SettingsDestination?,
        updates: UpdatesUiState = UpdatesUiState(),
        onTheme: (ThemeMode) -> Unit = {},
        onModel: SetDefaultModel = { _, _, _, _ -> },
    ): @Composable () -> Unit = {
        SettingsScreen(
            state = state, initialPage = page, updates = updates, onBack = {}, onOpenConnectors = {},
            appearance = AppearanceSettings(), onAppearance = { change -> onTheme(change(AppearanceSettings()).theme) }, onSetDefaultModel = onModel,
            onSaveProvider = { _, _, _, _, _ -> }, onDeleteProvider = {}, onSetDefault = {}, onSetPolicy = { _, _ -> }, onSaveInstructions = {},
            onProbe = { _, _, _ -> }, onSaveSsh = { _, _, _, _, _ -> }, onDeleteSsh = {}, onModelAction = { _, _ -> }, onSetIntegrationKey = { _, _, _ -> },
        )
    }

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java)
        draw(content)
    }

    private fun draw(content: @Composable () -> Unit) {
        scenario!!.onActivity { it.setContent { LocusTheme(darkTheme = false, content = content) } }
        if (compose.mainClock.autoAdvance) compose.waitForIdle()
    }

    /** What a rotation, or a return after the system ended Locus, does to [content]. */
    private fun recreate(content: @Composable () -> Unit) {
        scenario!!.recreate()
        draw(content)
    }

    private fun back() {
        scenario!!.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun search(text: String) {
        compose.onNode(hasSetTextAction()).performTextInput(text)
        compose.waitForIdle()
    }

    private fun anchored(anchor: String) = SemanticsMatcher.expectValue(SettingAnchorKey, anchor)
    private fun said(anchor: String) = compose.onNode(anchored(anchor), useUnmergedTree = true).fetchSemanticsNode().config.getOrNull(SemanticsProperties.LiveRegion)

    @Test
    fun `a hit opens the page at the setting, and marks it for a moment`() {
        show()
        search("steps")
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("Step limit of scheduled tasks").performClick()
        compose.mainClock.advanceTimeBy(1_500)
        val row = compose.onNode(anchored(Setting.TaskSteps.name), useUnmergedTree = true)
        row.assertIsDisplayed()
        assertTrue(said(Setting.TaskSteps.name) != null, "TalkBack is told while it's marked")
        compose.mainClock.advanceTimeBy(5_000)
        assertNull(said(Setting.TaskSteps.name), "marked only for a moment")
        row.assertIsDisplayed()
    }

    @Test
    fun `back from a hit is back at what was found, and once more clears the search`() {
        show()
        search("homelab")
        compose.onAllNodes(SemanticsMatcher.expectValue(SettingAnchorKey, Setting.machine("h1")), useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithText("1 setting").assertExists()
        compose.onAllNodes(SemanticsMatcher("hit") { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == "homelab" } == true && it.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick) != null })[0].performClick()
        compose.waitForIdle()
        compose.onNode(anchored(Setting.machine("h1")), useUnmergedTree = true).assertIsDisplayed()
        back()
        compose.onNodeWithText("1 setting").assertExists()
        back()
        compose.onNodeWithText("1 setting").assertDoesNotExist()
        compose.onNodeWithText("New chats use").assertExists()
    }

    /** Locus's channel and the user's own bot are both "Telegram": each result says which it is. */
    @Test
    fun `the channel and the bot are told apart in what is found`() {
        show()
        search("telegram")
        compose.onNodeWithText("Telegram channel").assertExists()
        compose.onNodeWithText("News and new releases", substring = true).assertExists()
        compose.onNodeWithText("Messages from your own bot", substring = true).assertExists()
    }

    @Test
    fun `the channel opens as any outside link, and only when it is tapped`() {
        val opened = mutableListOf<String>()
        val links = object : UriHandler {
            override fun openUri(uri: String) { opened += uri }
        }
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { CompositionLocalProvider(LocalUriHandler provides links) { TelegramChannelRow() } } }
        }
        compose.waitForIdle()
        assertEquals(emptyList(), opened)
        compose.onNodeWithText("Telegram channel").performClick()
        assertEquals(listOf("https://t.me/LocusAIAgent"), opened)
    }

    @Test
    fun `nothing found says so`() {
        show()
        search("zzzzqqq")
        compose.onNodeWithText(context.getString(R.string.settings_search_none_title)).assertExists()
    }

    /** With Remove animations the mark is there at once and gone at once: nothing fades, nothing glides. */
    @Test
    fun `with Remove animations a setting is marked without motion`() {
        animations(0f)
        compose.mainClock.autoAdvance = false
        show()
        compose.mainClock.advanceTimeBy(500)
        compose.onNode(hasSetTextAction()).performTextInput("steps")
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Step limit of scheduled tasks").performClick()
        // The test's own frame clock doesn't know the phone's setting, so the page itself still takes a moment to come.
        compose.mainClock.advanceTimeBy(1_500)
        compose.onNode(anchored(Setting.TaskSteps.name), useUnmergedTree = true).assertIsDisplayed()
        assertTrue(said(Setting.TaskSteps.name) != null)
        compose.mainClock.advanceTimeBy(2_500)
        assertNull(said(Setting.TaskSteps.name))
    }

    @Test
    fun `leaving while a page still looks for the setting does no harm`() {
        show()
        search("steps")
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("Step limit of scheduled tasks").performClick()
        repeat(12) { compose.mainClock.advanceTimeByFrame() }
        scenario!!.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.onNodeWithText("Step limit of scheduled tasks").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertExists()
    }

    /** On the pages that need no view model of their own; [SettingsIndexTest] checks the rest by their source. */
    @Test
    fun `every setting's place is there on its page`() {
        // The usage row is the app's, and draws nothing here: UsageLinks aren't provided.
        val elsewhere = setOf(Setting.UsageLimits)
        val pages = listOf(SettingsPage.Models, SettingsPage.Extras, SettingsPage.Agent, SettingsPage.Permissions, SettingsPage.Integrations, SettingsPage.Ssh)
        val state = ready.copy(tools = listOf(ToolRow("run_command", "", dev.locus.core.model.ToolRisk.EXECUTE, dev.locus.core.model.ToolPolicy.ASK, true, dev.locus.core.model.ToolPolicy.ASK)))
        pages.forEach { page ->
            show(state, SettingsDestination.entries.firstOrNull { it.name == page.name })
            val places = Setting.entries.filter { it.page == page && it !in settingsNotHere(state, "", UpdatesUiState()) + elsewhere }.map { it.anchor }.toSet()
            val absent = places.filter { anchor -> runCatching { compose.onNode(hasScrollToNodeAction()).performScrollToNode(androidx.compose.ui.test.hasAnyDescendant(anchored(anchor)).or(anchored(anchor))) }.isFailure }
            assertEquals(emptyList(), absent, "$page")
            scenario!!.close()
        }
    }

    @Test
    fun `a setting looked for by a link is in view though its page is long`() {
        show(page = SettingsDestination.OnDeviceModels)
        compose.onNode(anchored(Setting.OnDeviceModels.name), useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun `a link's setting is shown once, also when the phone is turned afterwards`() {
        val page = settings(ready, SettingsDestination.OnDeviceModels)
        show(page)
        compose.onNode(hasScrollToNodeAction()).performScrollToIndex(0)
        compose.waitForIdle()
        compose.onNode(anchored(Setting.Providers.name), useUnmergedTree = true).assertIsDisplayed()

        compose.mainClock.autoAdvance = false
        recreate(page)
        repeat(20) {
            compose.mainClock.advanceTimeBy(100)
            if (compose.onAllNodes(anchored(Setting.OnDeviceModels.name), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()) assertNull(said(Setting.OnDeviceModels.name), "marked again")
        }
        compose.onNode(anchored(Setting.Providers.name), useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun `a link's setting isn't lost when the phone is turned while its page loads`() {
        show(settings(SettingsUiState(loading = true), SettingsDestination.OnDeviceModels))
        recreate(settings(ready, SettingsDestination.OnDeviceModels))
        compose.onNode(anchored(Setting.OnDeviceModels.name), useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun `a list the user scrolls while its page still looks for the setting stays theirs`() {
        var late by mutableStateOf(false)
        val target = SettingTarget("late")
        show {
            CompositionLocalProvider(LocalSettingTarget provides target) {
                SettingsPageScaffold("Page", onBack = {}) {
                    items(400) { Text("Row $it") }
                    if (late) item { Text("Late", Modifier.settingAnchor("late")) }
                }
            }
        }
        compose.onNode(hasScrollToNodeAction()).performTouchInput { swipeUp() }
        compose.waitForIdle()
        late = true
        compose.waitForIdle()
        compose.onNodeWithText("Late").assertDoesNotExist()
    }

    /** Each page that has nothing to show at first, opened by a hit: however long it takes, the setting is marked once it's there. */
    @Test
    fun `a setting is marked however long its page takes to load`() {
        fun marks(setting: Setting, page: @Composable (loading: Boolean) -> Unit) {
            var loading by mutableStateOf(true)
            compose.mainClock.autoAdvance = false
            val target = SettingTarget(setting.anchor)
            show { CompositionLocalProvider(LocalSettingTarget provides target) { page(loading) } }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(20_000)
            loading = false
            Snapshot.sendApplyNotifications()
            repeat(10) {
                compose.mainClock.advanceTimeBy(100)
                compose.waitForIdle() // what came is measured before the next step
            }
            assertTrue(said(setting.anchor) != null, "$setting isn't marked")
            compose.mainClock.autoAdvance = true
            scenario!!.close()
        }
        val measured = StorageReport(listOf(StorageItem(StorageArea.Database, 1)), freeBytes = 1, totalBytes = 2, takenAt = 0)
        marks(Setting.StorageUse) { StorageSettings(StorageUiState(report = measured.takeIf { _ -> !it }, measuring = it), {}, {}, {}, {}, {}) }
        marks(Setting.StorageUse) { StorageSettings(if (it) StorageUiState(error = UiText.Plain("No")) else StorageUiState(measured), {}, {}, {}, {}, {}) }
        marks(Setting.StartInLastChat) { AppearancePage(AppearanceSettings().takeIf { _ -> !it }, onBack = {}, onChange = {}) }
        marks(Setting.AddLogin) { SavedLoginsSettings(SavedLoginsState(loading = it), onBack = {}, onSave = { _, _ -> }, onDelete = { _, _ -> }) }
        marks(Setting.OnDeviceModels) { settings(ready.copy(loading = it), SettingsDestination.OnDeviceModels)() }
    }

    @Test
    fun `beta versions are found only where they can be chosen`() {
        fun from(source: UpdateAvailability, store: StoreUpdatesUi? = null) = UpdatesUiState(UpdateInfo(source, enabled = false, checkedAt = 0, installedVersion = "1"), store = store)
        val beta = context.getString(R.string.settings_updates_beta_title)
        listOf(
            from(UpdateAvailability.Available) to true,
            from(UpdateAvailability.Available, StoreUpdatesUi(StoreUpdateState.Idle)) to false,
            from(UpdateAvailability.FromStore("Google Play")) to false,
            from(UpdateAvailability.DisabledInBuild) to false,
        ).forEach { (updates, there) ->
            show(updates = updates)
            search("beta")
            assertEquals(there, compose.onAllNodesWithText(beta).fetchSemanticsNodes().isNotEmpty(), "$updates")
            scenario!!.close()
        }
    }

    @Test
    fun `the theme is chosen on the hub`() {
        var chosen: ThemeMode? = null
        show(onTheme = { chosen = it })
        compose.onNodeWithText("System").assertIsSelected()
        compose.onNodeWithText("Dark").performClick()
        assertEquals(ThemeMode.DARK, chosen)
    }

    @Test
    fun `the main card names the model, or what keeps it from answering, and leads there`() {
        show()
        compose.onNodeWithText("Change model").assertExists()
        scenario!!.close()

        val noKey = ready.copy(providers = listOf(ProviderRow(gemini, hasKey = false, isDefault = true)))
        show(noKey)
        compose.onNodeWithText("Google Gemini has no key").assertExists()
        compose.onNodeWithText("Change model").assertDoesNotExist()
        compose.onNodeWithText("Add its key").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(context.getString(R.string.settings_models_api_key)).assertExists()
        scenario!!.close()

        show(SettingsUiState(loading = false))
        compose.onNodeWithText("No model yet").assertExists()
        compose.onNodeWithText("Add a model provider").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(context.getString(R.string.settings_models_preset_subtitle)).assertExists()
    }

    @Test
    fun `Change model picks another provider's model for new chats`() {
        var saved: Pair<String, String>? = null
        show(onModel = { id, model, _, done -> saved = id to model; done(null) })
        compose.onNodeWithText("Change model").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Google Gemini").performClick()
        compose.onNodeWithText("Use this model").performClick()
        compose.waitForIdle()
        assertEquals("g" to "gemini-2.5-pro", saved)
        compose.onNodeWithText("Use this model").assertDoesNotExist()
    }
}
