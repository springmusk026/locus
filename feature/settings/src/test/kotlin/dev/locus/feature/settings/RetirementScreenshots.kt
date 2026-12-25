package dev.locus.feature.settings

import androidx.compose.runtime.Composable
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ModelRef
import dev.locus.core.model.OwnVoice
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.SettingsDestination
import dev.locus.core.model.VoiceSettings
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test
import java.time.Instant

/**
 * Settings' warnings for retiring models (docs/design/model-retirements.md): Models with a provider's default and a
 * backup model being retired, the same after the day, and the helper model the safety reviewer also uses.
 */
class RetirementScreenshots : ScreenshotTest() {
    private val variants = listOf(Variant.Light360, Variant.Dark411, Variant.Font200)

    private val openAi = ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-4o")
    private val anthropic = ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-sonnet-5-6")
    private val settings = AppSettings(
        providers = listOf(openAi, anthropic),
        defaultProviderId = "o",
        helperProviderId = "a",
        helperModel = "claude-opus-4-5",
        reviewerMode = ReviewerMode.REVIEW_ASKS,
        fallbackModels = listOf(ModelRef("a", "claude-sonnet-5-6"), ModelRef("a", "claude-opus-4-5")),
    )

    private fun state(now: String) = SettingsUiState(
        providers = settings.providers.map { ProviderRow(it, hasKey = true, isDefault = it.id == "o") },
        helperProviderId = settings.helperProviderId,
        helperModel = settings.helperModel,
        reviewerMode = settings.reviewerMode,
        fallbackModels = settings.fallbackModels,
        retirements = settingsRetirements(settings, Instant.parse(now)),
        loading = false,
    )

    private fun screen(page: SettingsDestination, now: String = "2026-12-28T10:00:00Z") = @Composable {
        SettingsScreen(
            state = state(now),
            onBack = {}, initialPage = page, onOpenConnectors = {},
            onSaveProvider = { _, _, _, _, _ -> }, onDeleteProvider = {}, onSetDefault = {}, onSetPolicy = { _, _ -> }, onSaveInstructions = {},
            onProbe = { _, _, _ -> }, onSaveSsh = { _, _, _, _, _ -> }, onDeleteSsh = {}, onModelAction = { _, _ -> }, onSetIntegrationKey = { _, _, _ -> },
        )
    }

    /** Before the days: GPT-4o as OpenAI's default and Claude Opus 4.5 as the second backup, each with its Switch. */
    @Test fun modelsBefore() = snap("settings-models-retiring", heightDp = 2000, variants = variants, content = screen(SettingsDestination.Models))

    /** After GPT-4o's day: switched off, so requests to it fail. */
    @Test fun modelsAfter() = snap(
        "settings-models-retired",
        heightDp = 2000,
        variants = listOf(Variant.Light360),
        content = screen(SettingsDestination.Models, now = "2027-01-15T10:00:00Z"),
    )

    /** A model whose maker names no replacement: no Switch, and the text says to choose another. */
    @Test fun modelsNoReplacement() = snap("settings-models-retiring-no-replacement", heightDp = 1400, variants = variants) {
        val qwen = ProviderConfig("q", "Qwen", ApiFormat.OPENAI_CHAT, "https://dashscope-intl.aliyuncs.com/compatible-mode/v1", "qwen3.5-plus")
        val saved = AppSettings(providers = listOf(qwen), defaultProviderId = "q")
        SettingsScreen(
            state = SettingsUiState(
                providers = listOf(ProviderRow(qwen, hasKey = true, isDefault = true)),
                retirements = settingsRetirements(saved, Instant.parse("2026-12-28T10:00:00Z")),
                loading = false,
            ),
            onBack = {}, initialPage = SettingsDestination.Models, onOpenConnectors = {},
            onSaveProvider = { _, _, _, _, _ -> }, onDeleteProvider = {}, onSetDefault = {}, onSetPolicy = { _, _ -> }, onSaveInstructions = {},
            onProbe = { _, _, _ -> }, onSaveSsh = { _, _, _, _, _ -> }, onDeleteSsh = {}, onModelAction = { _, _ -> }, onSetIntegrationKey = { _, _, _ -> },
        )
    }

    private fun voicePage(now: String, own: OwnVoice, providers: List<ProviderConfig>) = @Composable {
        VoiceSettingsPage(
            VoiceSettings(own = own), onBack = {}, onChange = {},
            own = OwnVoiceUi(providers, retirement = ownVoiceRetirement(own, providers, Instant.parse(now))),
        )
    }
    private val home = ProviderConfig("h", "My speech server", ApiFormat.OPENAI_CHAT, "http://192.168.1.20:8880/v1", "tts-1", requiresKey = false)

    /** Settings → Voice with OpenAI's tts-1, before and after its day. */
    @Test fun voiceBefore() = snap(
        "settings-voice-retiring", heightDp = 2600, variants = variants,
        content = voicePage("2026-12-25T10:00:00Z", OwnVoice(true, "o", "tts-1", "nova"), listOf(openAi, home)),
    )

    @Test fun voiceAfter() = snap(
        "settings-voice-retired", heightDp = 2600, variants = listOf(Variant.Light360),
        content = voicePage("2027-01-06T00:00:00Z", OwnVoice(true, "o", "gpt-4o-mini-tts-2025-12-15", "nova"), listOf(openAi, home)),
    )

    /** The user's own server with a model of the same name: no warning. */
    @Test fun voiceOwnServer() = snap(
        "settings-voice-own-server", heightDp = 2600, variants = listOf(Variant.Light360),
        content = voicePage("2027-01-06T00:00:00Z", OwnVoice(true, "h", "tts-1", "nova"), listOf(openAi, home)),
    )

    /** The helper model chosen by hand, which the reviewer also uses. */
    @Test fun helper() = snap("settings-extras-helper-retiring", heightDp = 1200, variants = variants, content = screen(SettingsDestination.Extras))

    /** Permissions: the same warning under the reviewer, since it runs on the helper model. */
    @Test fun reviewer() = snap("settings-permissions-reviewer-retiring", heightDp = 1400, variants = listOf(Variant.Light360), content = screen(SettingsDestination.Permissions))
}
