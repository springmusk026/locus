package dev.locus.feature.settings

import androidx.compose.runtime.Composable
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ModelRef
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.SettingsDestination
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

    /** The helper model chosen by hand, which the reviewer also uses. */
    @Test fun helper() = snap("settings-extras-helper-retiring", heightDp = 1200, variants = variants, content = screen(SettingsDestination.Extras))

    /** Permissions: the same warning under the reviewer, since it runs on the helper model. */
    @Test fun reviewer() = snap("settings-permissions-reviewer-retiring", heightDp = 1400, variants = listOf(Variant.Light360), content = screen(SettingsDestination.Permissions))
}
