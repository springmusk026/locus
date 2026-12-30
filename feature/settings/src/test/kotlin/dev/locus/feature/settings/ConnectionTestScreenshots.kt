package dev.locus.feature.settings

import dev.locus.core.linux.EngineText
import dev.locus.core.llm.CheckOutcome
import dev.locus.core.llm.CheckResult
import dev.locus.core.llm.ConnectionCheck
import dev.locus.core.llm.ConnectionProblem
import dev.locus.core.llm.ConnectionReport
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProviderPresets
import dev.locus.core.model.SettingsDestination
import dev.locus.core.model.TokenUsage
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import dev.locus.core.screenshot.Variant
import org.junit.Test

/**
 * Settings → Models → an Azure OpenAI provider (docs/design/test-connection.md): the resource and deployment fields,
 * and Test connection running, with mixed results (passed, failed, not run), refused at the key, and turned off for a
 * provider without its key. At 360 light, 411 dark and 360 at 200% font.
 */
class ConnectionTestScreenshots : ScreenshotTest() {
    private val variants = listOf(Variant.Light360, Variant.Dark411, Variant.Font200)

    private val azure = ProviderConfig("az", ProviderPresets.AZURE, ApiFormat.OPENAI_CHAT, "https://contoso-ai.openai.azure.com/openai/v1", "gpt-5-mini-prod")

    private val mixed = ConnectionReport(
        listOf(
            CheckResult(ConnectionCheck.CONNECTION, CheckOutcome.PASS),
            CheckResult(ConnectionCheck.STREAMING, CheckOutcome.PASS),
            CheckResult(ConnectionCheck.USAGE, CheckOutcome.PASS, usage = TokenUsage(1_204, 18)),
            CheckResult(ConnectionCheck.TOOLS, CheckOutcome.FAIL, ConnectionProblem.TOOL_NOT_CALLED),
        ),
    )

    private val refused = ConnectionReport(
        listOf(
            CheckResult(ConnectionCheck.CONNECTION, CheckOutcome.FAIL, ConnectionProblem.WRONG_KEY, status = 401),
            CheckResult(ConnectionCheck.STREAMING, CheckOutcome.SKIPPED),
            CheckResult(ConnectionCheck.USAGE, CheckOutcome.SKIPPED),
            CheckResult(ConnectionCheck.TOOLS, CheckOutcome.SKIPPED),
        ),
    )

    private fun editor(state: ConnectionTestState, hasKey: Boolean = true, saved: Boolean = true, provider: ProviderConfig = azure) = @androidx.compose.runtime.Composable {
        SettingsScreen(
            state = SettingsUiState(providers = if (saved) listOf(ProviderRow(provider, hasKey = hasKey, isDefault = true)) else emptyList(), loading = false),
            onBack = {}, initialPage = SettingsDestination.Models, onOpenConnectors = {},
            onSaveProvider = { _, _, _, _, _ -> }, onDeleteProvider = {}, onSetDefault = {}, onSetPolicy = { _, _ -> }, onSaveInstructions = {},
            onProbe = { _, _, _ -> }, onSaveSsh = { _, _, _, _, _ -> }, onDeleteSsh = {}, onModelAction = { _, _ -> }, onSetIntegrationKey = { _, _, _ -> },
            connectionTests = ConnectionTests(mapOf(azure.id to state)),
        )
    }

    private val open = listOf(Step.Tap(ProviderPresets.AZURE))

    /** Out of credit: the way to Usage & limits under the checks. */
    @Test fun outOfCredit() = snapAfter("settings-models-test-quota", open, heightDp = 2600, variants = variants) {
        val limit = kotlinx.coroutines.flow.flowOf(null)
        val quota = ConnectionReport(refused.checks.map { if (it.outcome == CheckOutcome.FAIL) it.copy(problem = ConnectionProblem.QUOTA, status = 402) else it })
        dev.locus.core.ui.ProvideUsageLinks(dev.locus.core.ui.UsageLinks({}, limit, { limit }, { _, _, _ -> "" }), editor(ConnectionTestState.Done(azure, quota)))
    }

    @Test fun results() = snapAfter("settings-models-test-results", open, heightDp = 2600, variants = variants, content = editor(ConnectionTestState.Done(azure, mixed)))

    @Test fun running() = snapAfter("settings-models-test-running", open, heightDp = 2400, variants = variants, content = editor(ConnectionTestState.Running))

    @Test fun keyRefused() = snapAfter("settings-models-test-key-refused", open, heightDp = 2600, variants = listOf(Variant.Light360), content = editor(ConnectionTestState.Done(azure, refused)))

    @Test fun noKey() = snapAfter("settings-models-test-no-key", open, heightDp = 2400, variants = listOf(Variant.Light360), content = editor(ConnectionTestState.Idle, hasKey = false))

    /** A new Azure provider with a legacy deployment URL pasted: both fields filled, the v1 address shown. */
    @Test fun azureNewPasted() = snapAfter(
        "settings-models-azure-new-pasted",
        listOf(
            Step.Tap("Add a model provider"),
            Step.Tap(ProviderPresets.AZURE),
            Step.Type("https://contoso-ai.openai.azure.com/openai/deployments/gpt-5-mini-prod/chat/completions?api-version=2024-10-21", index = 1),
        ),
        heightDp = 2200, variants = variants, content = editor(ConnectionTestState.Idle, saved = false),
    )

    /** From a backup, with another address than this phone's key was saved for: said under the fields, and the test waits for a save. */
    @Test fun azureUnconfirmed() = snapAfter(
        "settings-models-azure-unconfirmed", open, heightDp = 2400, variants = variants, content = editor(ConnectionTestState.Idle, provider = azure.copy(addressUnconfirmed = true)),
    )

    /** A new Azure provider with plain http typed: the field says why, and Save stays off. */
    @Test fun azureNewInvalid() = snapAfter(
        "settings-models-azure-new-invalid",
        listOf(Step.Tap("Add a model provider"), Step.Tap(ProviderPresets.AZURE), Step.Type("http://contoso-ai.openai.azure.com", index = 1)),
        heightDp = 2200, variants = listOf(Variant.Light360), content = editor(ConnectionTestState.Idle, saved = false),
    )

    @Test
    fun notRun() = snapAfter("settings-models-test-not-run", open, heightDp = 2400, variants = listOf(Variant.Light360)) {
        editor(ConnectionTestState.NotRun(EngineText.Res(dev.locus.core.data.R.string.data_vault_unavailable)))()
    }
}
