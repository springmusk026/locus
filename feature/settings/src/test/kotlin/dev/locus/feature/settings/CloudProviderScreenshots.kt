package dev.locus.feature.settings

import dev.locus.core.model.AnthropicCloud
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProviderPresets
import dev.locus.core.model.SettingsDestination
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import dev.locus.core.screenshot.Variant
import org.junit.Test

/**
 * Settings → Models → Claude on Amazon Bedrock and on Google Vertex AI (docs/design/anthropic-cloud.md): the region, or
 * the project and location, in place of an address; Bedrock's API key or AWS access keys; Vertex's key-file field with
 * a wrong paste; a saved Vertex provider reopened. At 360 light, 411 dark and 360 at 200% font.
 */
class CloudProviderScreenshots : ScreenshotTest() {
    private val variants = listOf(Variant.Light360, Variant.Dark411, Variant.Font200)

    private val vertex = ProviderConfig("vx", "Work GCP", ApiFormat.ANTHROPIC_MESSAGES, AnthropicCloud.Vertex("acme-ml-prod", "global").baseUrl, "claude-opus-5-5")

    private fun editor(saved: Boolean = false) = @androidx.compose.runtime.Composable {
        SettingsScreen(
            state = SettingsUiState(providers = if (saved) listOf(ProviderRow(vertex, hasKey = true, isDefault = true)) else emptyList(), loading = false),
            onBack = {}, initialPage = SettingsDestination.Models, onOpenConnectors = {},
            onSaveProvider = { _, _, _, _, _ -> }, onDeleteProvider = {}, onSetDefault = {}, onSetPolicy = { _, _ -> }, onSaveInstructions = {},
            onProbe = { _, _, _ -> }, onSaveSsh = { _, _, _, _, _ -> }, onDeleteSsh = {}, onModelAction = { _, _ -> }, onSetIntegrationKey = { _, _, _ -> },
        )
    }

    /** A new Bedrock provider: a region typed (the address shown) and AWS access keys picked. */
    @Test fun bedrockAccessKeys() = snapAfter(
        "settings-models-bedrock-access-keys",
        listOf(Step.Tap("Add a model provider"), Step.Tap(ProviderPresets.BEDROCK), Step.Type("eu-central-1", index = 1), Step.Tap("AWS access keys")),
        heightDp = 2400, variants = variants - Variant.Font200, content = editor(),
    )

    /** At 200% font the choice is a row that opens. */
    @Test fun bedrockAccessKeysLargeFont() = snapAfter(
        "settings-models-bedrock-access-keys",
        listOf(
            Step.Tap("Add a model provider"), Step.Tap(ProviderPresets.BEDROCK), Step.Type("eu-central-1", index = 1), Step.Tap("How to sign in"), Step.Tap("AWS access keys"),
        ),
        heightDp = 2400, variants = listOf(Variant.Font200), content = editor(),
    )

    /** A new Bedrock provider with a wrong region: the field says why, and Save stays off. */
    @Test fun bedrockBadRegion() = snapAfter(
        "settings-models-bedrock-bad-region",
        listOf(Step.Tap("Add a model provider"), Step.Tap(ProviderPresets.BEDROCK), Step.Type("frankfurt", index = 1)),
        heightDp = 2200, variants = listOf(Variant.Light360), content = editor(),
    )

    /** A new Vertex provider: the project, the default location, and a key paste that isn't a service-account key. */
    @Test fun vertexWrongKey() = snapAfter(
        "settings-models-vertex-wrong-key",
        listOf(
            Step.Tap("Add a model provider"),
            Step.Tap(ProviderPresets.VERTEX),
            Step.Type("acme-ml-prod", index = 1),
            Step.Type("""{"type":"authorized_user"}""", index = 3),
        ),
        heightDp = 2400, variants = variants, content = editor(),
    )

    /** A saved Vertex provider reopened: its project and location back in their fields, the key kept. */
    @Test fun vertexSaved() = snapAfter(
        "settings-models-vertex-saved",
        listOf(Step.Tap("Work GCP")),
        heightDp = 2400, variants = listOf(Variant.Light360), content = editor(saved = true),
    )
}
