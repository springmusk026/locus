package dev.locus.feature.settings

import androidx.compose.runtime.Composable
import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppearanceSettings
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.SettingsDestination
import dev.locus.core.model.SshHost
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import dev.locus.core.screenshot.Variant
import org.junit.Test
import org.robolectric.RuntimeEnvironment

/** The hub of Settings in each state, its search, and both in Arabic, in landscape and in a wide window. */
class SettingsHubScreenshots : ScreenshotTest() {
    private val claude = ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-sonnet-4-5", contextWindow = 200_000)
    private val gemini = ProviderConfig("g", "Google Gemini", ApiFormat.OPENAI_CHAT, "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.5-pro")
    private val chatGpt = ProviderConfig("c", "ChatGPT", ApiFormat.CHATGPT, "https://chatgpt.com/backend-api/codex", "gpt-5-codex", requiresKey = false)

    /** As in the chosen picture: Claude for new chats, and Gemini without a key. */
    private val asDrawn = SettingsUiState(
        loading = false,
        providers = listOf(ProviderRow(claude, hasKey = true, isDefault = true), ProviderRow(chatGpt, hasKey = true, isDefault = false), ProviderRow(gemini, hasKey = false, isDefault = false)),
        integrations = Integrations.all.map { it to (it.id in setOf("github", "firecrawl")) },
        sshHosts = listOf(SshHost("h1", "homelab", "192.168.1.40", 22, "maya", fingerprint = "SHA256:abc")),
    )

    private val longNames = asDrawn.copy(
        providers = listOf(ProviderRow(claude.copy(name = "The research group's shared inference gateway", model = "acme/llama-4-maverick-17b-128e-instruct-fp8-long-context"), hasKey = true, isDefault = true)),
        integrations = Integrations.all.map { it to true },
        sshHosts = List(2) { SshHost("h$it", "build-machine-in-the-basement-$it.okafor.example", "10.0.0.$it", 22, "maya", fingerprint = "SHA256:abc") },
    )

    @Composable
    private fun Settings(state: SettingsUiState, page: SettingsDestination? = null) = SettingsScreen(
        state = state, initialPage = page, onBack = {}, onOpenConnectors = {}, appearance = AppearanceSettings(),
        onSaveProvider = { _, _, _, _, _ -> }, onDeleteProvider = {}, onSetDefault = {}, onSetPolicy = { _, _ -> }, onSaveInstructions = {},
        onProbe = { _, _, _ -> }, onSaveSsh = { _, _, _, _, _ -> }, onDeleteSsh = {}, onModelAction = { _, _ -> }, onSetIntegrationKey = { _, _, _ -> },
    )

    @Test fun hub() = snap("settings-look-hub", heightDp = 1640, variants = Variant.look) { Settings(asDrawn) }

    /** One phone's window, as the chosen picture is. */
    @Test fun hubTop() = snap("settings-look-hub-top", heightDp = 892, variants = listOf(Variant.Light411, Variant.Dark411)) { Settings(asDrawn) }
    @Test fun hubNoModel() = snap("settings-look-hub-no-model") { Settings(SettingsUiState(loading = false)) }
    @Test fun hubNoKey() = snap("settings-look-hub-no-key", variants = Variant.look) {
        Settings(asDrawn.copy(providers = listOf(ProviderRow(gemini, hasKey = false, isDefault = true))))
    }
    @Test fun hubSignedOut() = snap("settings-look-hub-signed-out") { Settings(asDrawn.copy(providers = listOf(ProviderRow(chatGpt, hasKey = false, isDefault = true)))) }
    @Test fun hubAddressChanged() = snap("settings-look-hub-address") {
        Settings(asDrawn.copy(providers = listOf(ProviderRow(gemini.copy(addressUnconfirmed = true), hasKey = true, isDefault = true))))
    }
    @Test fun hubLongNames() = snap("settings-look-hub-long", heightDp = 1500) { Settings(longNames) }
    @Test fun changeModel() = snapAfter("settings-look-change-model", listOf(Step.Tap("Change model")), heightDp = 1000, variants = Variant.look) { Settings(asDrawn) }

    @Test fun searchTelegram() = snapAfter("settings-look-search-telegram", listOf(Step.Type("telegram", 0))) { Settings(asDrawn) }
    @Test fun search() = snapAfter("settings-look-search", listOf(Step.Type("batery", 0)), heightDp = 1300, variants = Variant.look) { Settings(asDrawn) }
    @Test fun searchNothing() = snapAfter("settings-look-search-nothing", listOf(Step.Type("zzzqqq", 0))) { Settings(asDrawn) }

    @Test fun hubLandscape() = snap("settings-look-hub-landscape", heightDp = 480, variants = listOf(Variant.Light700, Variant.Dark1280)) { Settings(asDrawn) }
    @Test fun hubWide() = snap("settings-look-hub-wide", heightDp = 1000, variants = Variant.wide + Variant.foldable) { Settings(asDrawn) }

    private fun arabic(name: String, heightDp: Int = 1500, steps: List<Step> = emptyList(), content: @Composable () -> Unit) {
        RuntimeEnvironment.setQualifiers("+ar-ldrtl")
        snap(name, heightDp, listOf(Variant.Light360, Variant.Dark411, Variant.Font200), steps, content = content)
    }

    @Test fun hubArabic() = arabic("settings-look-hub-ar") { Settings(asDrawn) }
    @Test fun searchArabic() = arabic("settings-look-search-ar", 1000, listOf(Step.Type("بطاريه", 0))) { Settings(asDrawn) }
    @Test fun modelsArabic() = arabic("settings-look-models-ar", 1700) { Settings(asDrawn, SettingsDestination.Models) }
    @Test fun agentArabic() = arabic("settings-look-agent-ar", 2400) { Settings(asDrawn, SettingsDestination.Agent) }

    private fun language(tag: String, name: String) {
        RuntimeEnvironment.setQualifiers("+$tag")
        snap(name, 1500, listOf(Variant.Light360, Variant.Font200)) { Settings(asDrawn) }
    }

    @Test fun hubSpanish() = language("es", "settings-look-hub-es")
    @Test fun hubPortuguese() = language("pt-rBR", "settings-look-hub-pt")
    @Test fun hubChinese() = language("b+zh+Hans", "settings-look-hub-zh")
}
