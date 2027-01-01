package dev.locus.feature.settings

import dev.locus.core.backup.BackupEstimate
import dev.locus.core.backup.BackupPermissions
import dev.locus.core.backup.PermissionKind
import dev.locus.core.data.diagnostics.DiagnosticEntry
import dev.locus.core.data.diagnostics.DiagnosticKind
import dev.locus.core.data.diagnostics.SelfTestFix
import dev.locus.core.data.diagnostics.SelfTestLevel
import dev.locus.core.data.diagnostics.SelfTestResult
import dev.locus.core.data.diagnostics.StorageArea
import dev.locus.core.data.diagnostics.StorageItem
import dev.locus.core.data.diagnostics.StorageReport
import dev.locus.core.data.mcp.McpFirstStatus
import dev.locus.core.data.network.SavedNetworkSecrets
import dev.locus.core.data.updates.Release
import dev.locus.core.data.updates.ReleaseAsset
import dev.locus.core.data.updates.UpdateAvailability
import dev.locus.core.data.updates.UpdateInfo
import dev.locus.core.data.updates.UpdateProblem
import dev.locus.core.data.updates.UpdateState
import dev.locus.core.integrations.Integrations
import dev.locus.core.linux.EngineText
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.DeviceState
import dev.locus.core.model.HelperPrompt
import dev.locus.core.model.ModelRef
import dev.locus.core.model.NetworkDefaults
import dev.locus.core.model.NetworkKind
import dev.locus.core.model.PowerSettings
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProviderNetwork
import dev.locus.core.model.ProxyConfig
import dev.locus.core.model.ProxyMode
import dev.locus.core.model.ProxyType
import dev.locus.core.model.RememberedApproval
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.SettingsDestination
import dev.locus.core.model.SshAuth
import dev.locus.core.model.SshHost
import dev.locus.core.model.TaskBudget
import dev.locus.core.model.TaskConditions
import dev.locus.core.model.ThermalLevel
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.TrustedCertificate
import dev.locus.core.model.VoiceSettings
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import dev.locus.core.screenshot.PrivateComposable
import dev.locus.core.screenshot.OnScreen
import dev.locus.core.screenshot.UtcRule
import dev.locus.core.screenshot.Variant
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import androidx.compose.foundation.layout.padding
import org.junit.After
import org.junit.Rule
import org.junit.Test
import dev.locus.core.designsystem.UiText
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Every Settings page, sheet and state (docs/design/design-system.md, "Review gate"). */
class SettingsScreenshots : ScreenshotTest() {

    @get:Rule
    val main = MainDispatcherRule()

    /** Sheets that show a date or clock time take a fixed epoch, read in UTC. */
    @get:Rule
    val utc = UtcRule()

    private val scope = CoroutineScope(SupervisorJob())
    private val graph by lazy { TestGraph(scope) }

    @After
    fun tearDown() = scope.cancel()

    /**
     * The real clock, for what the pages show relative to now ("3 hours ago", "28 days left"): counted
     * back from it, the words stay the same on every run. What they show as a date uses [FIXED] instead.
     */
    private val now = System.currentTimeMillis()
    private val hour = 3_600_000L
    private val day = 24 * hour

    // ---- Fixtures

    private val anthropic = ProviderConfig("anthropic", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-sonnet-4-5", contextWindow = 200_000)
    private val chatGpt = ProviderConfig("chatgpt", "ChatGPT", ApiFormat.CHATGPT, "https://chatgpt.com/backend-api/codex", "gpt-5-codex", requiresKey = false)
    private val openRouter = ProviderConfig(
        "openrouter", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "deepseek/deepseek-chat-v3.1",
        network = ProviderNetwork(headerNames = listOf("HTTP-Referer", "X-Title"), proxyMode = ProxyMode.DEFAULT),
    )
    private val ollama = ProviderConfig("ollama", "Ollama on the desktop", ApiFormat.OPENAI_CHAT, "http://192.168.1.20:11434/v1", "qwen3:14b", requiresKey = false)
    private val gemini = ProviderConfig("gemini", "Google Gemini", ApiFormat.OPENAI_CHAT, "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.5-pro")

    private val certificate = TrustedCertificate(
        id = "corp-root",
        pem = "-----BEGIN CERTIFICATE-----\nMIIB…\n-----END CERTIFICATE-----",
        subject = "Northwind Corp Root CA 2024",
        sha256 = "3A:9F:12:C4:7B:E0:55:81:9D:2E:6F:A3:14:B8:C9:70:5D:E2:41:0A:88:3C:F1:67:9B:24:D5:E8:0C:73:A6:1F",
        notAfter = now + 400 * day,
    )

    private val network = NetworkDefaults(
        proxy = ProxyConfig(ProxyType.HTTP, "proxy.northwind.lan", 3128, hasCredentials = true),
        certificates = listOf(certificate, certificate.copy(id = "lab", subject = "homelab.internal", allProviders = true, notAfter = now + 30 * day)),
    )

    private val tools: List<ToolRow> by lazy {
        val overrides = mapOf("run_command" to ToolPolicy.ALLOW, "send_email" to ToolPolicy.DENY)
        graph.tools.registry.all.map { tool ->
            val override = overrides[tool.spec.name]
            ToolRow(tool.spec.name, tool.spec.description, tool.risk, override ?: tool.defaultPolicy, override == null, tool.defaultPolicy)
        }
    }

    private val populated: SettingsUiState by lazy {
        val integrations = Integrations.all.map { it to (it.id in setOf("firecrawl", "github", "telegram", "brave")) }
        SettingsUiState(
            providers = listOf(
                ProviderRow(anthropic, hasKey = true, isDefault = true, hasBackupKeys = true),
                ProviderRow(chatGpt, hasKey = true, isDefault = false),
                ProviderRow(openRouter, hasKey = true, isDefault = false),
                ProviderRow(ollama, hasKey = false, isDefault = false),
                ProviderRow(gemini, hasKey = false, isDefault = false),
            ),
            chatGptAccounts = mapOf("chatgpt" to "maya.okafor@fastmail.com"),
            tools = tools,
            customInstructions = "I'm a backend developer in Lagos (WAT). Answer briefly, use metric units, and ask before deleting files or pushing to main.",
            helperProviderId = "openrouter",
            helperModel = "google/gemini-2.5-flash",
            helperPrompts = mapOf(HelperPrompt.TITLE to "Write a 3–6 word title for this chat. No quotes.\n\n{chat}"),
            reviewerMode = ReviewerMode.REVIEW_ASKS,
            reviewerApprovesOutward = false,
            sshHosts = listOf(
                SshHost("h1", "homelab", "192.168.1.40", 22, "maya", SshAuth.KEY.id, "SHA256:Xw3n0l8Pq2yH7v6tF1mJk9cR4sUe5dZaB0gL2oNiT8E"),
                SshHost("h2", "vps-fra", "fra1.okafor.dev", 2222, "deploy", SshAuth.PASSWORD.id, "SHA256:aK8d2Lq0Rm3Zp7Xv1Nc5Bt9Wy4Hs6Ju0Ef2Gi8Ko3Ql"),
            ),
            integrations = integrations,
            mcpFirst = mapOf(
                "github" to McpFirstStatus(Integrations.github, connector = null, builtInKey = true, mcpReady = false),
            ),
            network = network,
            networkSecrets = SavedNetworkSecrets(headers = mapOf("openrouter" to setOf("http-referer")), proxies = mapOf(SavedNetworkSecrets.DEFAULT_SCOPE to setOf(network.proxy!!.address))),
            taskBudget = TaskBudget(tokens = 500_000, costUsd = 2.0, minutes = 30),
            fallbackModels = listOf(ModelRef("openrouter", "deepseek/deepseek-chat-v3.1"), ModelRef("chatgpt", "gpt-5-codex")),
            remembered = listOf(
                RememberedApproval("r1", "browser_open", ApprovalScopeKind.SITE, "github.com", createdAt = now - 2 * hour, expiresAt = now + 29 * day),
                RememberedApproval("r2", "write_file", ApprovalScopeKind.FOLDER, "projects/invoice-parser", conversationId = "c1", createdAt = now - day),
                RememberedApproval("r3", "run_command", ApprovalScopeKind.COMMAND, "./gradlew test", createdAt = now - 3 * day, expiresAt = now + 27 * day),
            ),
            loading = false,
        )
    }

    private val fresh = SettingsUiState(tools = emptyList(), integrations = Integrations.all.map { it to false }, loading = false)

    // ---- The hub and the pages that read SettingsUiState

    @Test fun hub() = snap("settings-hub", heightDp = 1500, variants = Variant.look) { SettingsScreenHost(populated, null) }
    @Test fun hubFresh() = snap("settings-hub-fresh", heightDp = 1400) { SettingsScreenHost(fresh, null) }
    @Test fun hubLoading() = snap("settings-hub-loading") { SettingsScreenHost(SettingsUiState(), null) }
    @Test fun languageSheet() = snap("settings-language-sheet", heightDp = 600) { LanguageSheet(current = "", onPick = {}, onDismiss = {}) }
    @Test fun languageSheetChosen() = snap("settings-language-sheet-chosen", heightDp = 600) { LanguageSheet(current = "pt", onPick = {}, onDismiss = {}) }

    @Test fun models() = snap("settings-models", heightDp = 1600, variants = Variant.look) { SettingsScreenHost(populated, SettingsDestination.Models) }
    /** Usage & limits under the providers, with its headline (docs/design/usage-limits.md, "Ways in"). */
    @Test fun modelsUsage() = snap("settings-models-usage", heightDp = 1500) {
        val limit = kotlinx.coroutines.flow.MutableStateFlow(dev.locus.core.data.usage.LimitHeadline.Reached("OpenRouter", null))
        dev.locus.core.ui.ProvideUsageLinks(dev.locus.core.ui.UsageLinks({}, limit, { limit }, { _, _, _ -> "OpenRouter · $1.80 left of $10.00 · resets Sat 9:05" })) {
            SettingsScreenHost(populated, SettingsDestination.Models)
        }
    }

    @Test fun modelsLoading() = snap("settings-models-loading") { SettingsScreenHost(SettingsUiState(), SettingsDestination.Models) }
    @Test fun modelsEmpty() = snap("settings-models-empty") { SettingsScreenHost(fresh, SettingsDestination.Models) }

    /** A provider still on the old "high" default, on a model whose own level is medium (docs/design/cost.md#effort). */
    private val effortOffer: SettingsUiState by lazy {
        val opus = anthropic.copy(model = "claude-opus-5-5", effort = "high")
        populated.copy(
            providers = listOf(ProviderRow(opus, hasKey = true, isDefault = true, offersModelDefault = true, modelEffort = dev.locus.core.model.Effort.MEDIUM)) +
                populated.providers.drop(1),
        )
    }

    @Test fun modelsEffortOffer() = snap("settings-models-effort-offer", heightDp = 1400) { SettingsScreenHost(effortOffer, SettingsDestination.Models) }
    @Test fun modelsEffortOfferSheet() = snapAfter("settings-models-effort-offer-sheet", listOf(Step.Tap("Anthropic")), heightDp = 1900) {
        SettingsScreenHost(effortOffer, SettingsDestination.Models)
    }

    /** The provider editor's "Models in the picker" row (docs/design/model-picker.md): 8 of an aggregator's 300 models. */
    @Test fun modelsPickerRow() = snapAfter("settings-models-provider-picker-row", listOf(Step.Tap("OpenRouter")), heightDp = 2200) {
        val ids = (1..300).map { "vendor/model-$it" } + "deepseek/deepseek-chat-v3.1"
        SettingsScreenHost(
            populated, SettingsDestination.Models,
            PickerModelsState(
                lists = mapOf("openrouter" to dev.locus.core.data.repository.ModelList.Loaded(ids.drop(1).map { dev.locus.core.llm.RemoteModel(it) })),
                choices = mapOf("openrouter" to dev.locus.core.model.PickerChoice(chosen = ids.drop(1).take(7))),
            ),
        )
    }

    @Test fun extras() = snap("settings-extras", heightDp = 1000) { SettingsScreenHost(populated, SettingsDestination.Extras) }
    @Test fun extrasDefaults() = snap("settings-extras-defaults", heightDp = 1000) { SettingsScreenHost(fresh, SettingsDestination.Extras) }

    @Test fun agent() = snap("settings-agent", heightDp = 2700) { SettingsScreenHost(populated, SettingsDestination.Agent) }
    @Test fun agentEmpty() = snap("settings-agent-empty", heightDp = 1900) { SettingsScreenHost(fresh, SettingsDestination.Agent) }

    /** "Ask before saving to memory" set to Always: the note says what that means (docs/design/memory-approval.md). */
    @Test fun agentMemoryAlways() = snap("settings-agent-memory-always", heightDp = 1900) {
        SettingsScreenHost(populated.copy(memoryApproval = dev.locus.core.model.MemoryApproval.ALWAYS), SettingsDestination.Agent)
    }

    /** The line on what the agent writes to other people (docs/design/ai-marks.md): named, off, and at a large font. */
    @Test fun agentDisclosureNamed() = snap("settings-agent-disclosure", heightDp = 3600) {
        SettingsScreenHost(populated.copy(aiDisclosure = dev.locus.core.model.AiDisclosure(name = "Ana Ruiz")), SettingsDestination.Agent)
    }

    @Test fun agentDisclosureOff() = snap("settings-agent-disclosure-off", heightDp = 2200) {
        SettingsScreenHost(populated.copy(aiDisclosure = dev.locus.core.model.AiDisclosure(enabled = false)), SettingsDestination.Agent)
    }

    @Test fun permissions() = snap("settings-permissions", heightDp = 2400) { SettingsScreenHost(populated, SettingsDestination.Permissions) }
    @Test fun permissionsAuto() = snap("settings-permissions-auto", heightDp = 2400) {
        // One tool set to Ask by the user, so the row that hands it to Auto shows.
        val asked = populated.tools.mapIndexed { i, t -> if (i == 0) t.copy(policy = ToolPolicy.ASK, isDefault = false) else t }
        SettingsScreenHost(populated.copy(reviewerMode = ReviewerMode.AUTO, tools = asked), SettingsDestination.Permissions)
    }

    /** A group of tools open: Allow, Ask or Deny under each tool's name. */
    @Test
    fun permissionsGroupOpen() = snapAfter("settings-permissions-open", listOf(Step.Tap("Memory & skills")), heightDp = 2800) {
        SettingsScreenHost(populated, SettingsDestination.Permissions)
    }

    /** Tools that ask, one that is denied, and one open to change. */
    @Test
    fun permissionsToolOpen() = snapAfter("settings-permissions-tool", listOf(Step.Tap("Files"), Step.Tap("write_file")), heightDp = 2800, variants = listOf(Variant.Light360, Variant.Dark360)) {
        val denied = populated.tools.map { if (it.name == "delete_path") it.copy(policy = ToolPolicy.DENY, isDefault = false) else it }
        SettingsScreenHost(populated.copy(tools = denied), SettingsDestination.Permissions)
    }

    /** The longest words for it, in Spanish and right to left. */
    @Test
    @org.robolectric.annotation.Config(qualifiers = "+es")
    fun permissionsGroupOpenSpanish() = snapAfter("settings-permissions-open-es", listOf(Step.Tap("Memoria y habilidades")), heightDp = 2800, variants = listOf(Variant.Light360)) {
        SettingsScreenHost(populated, SettingsDestination.Permissions)
    }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "+ar")
    fun permissionsGroupOpenArabic() = snapAfter("settings-permissions-open-ar", listOf(Step.Tap("الذاكرة والمهارات")), heightDp = 2800, variants = listOf(Variant.Dark411)) {
        SettingsScreenHost(populated, SettingsDestination.Permissions)
    }

    @Test fun integrations() = snap("settings-integrations", heightDp = 1500, variants = Variant.look) { SettingsScreenHost(populated, SettingsDestination.Integrations) }
    @Test fun integrationsNone() = snap("settings-integrations-none", heightDp = 1400) { SettingsScreenHost(fresh, SettingsDestination.Integrations) }

    @Test fun ssh() = snap("settings-ssh") { SettingsScreenHost(populated, SettingsDestination.Ssh) }
    @Test fun sshWhole() = snap("settings-ssh-whole", heightDp = 1700) { SettingsScreenHost(populated, SettingsDestination.Ssh) }
    @Test fun sshEmpty() = snap("settings-ssh-empty") { SettingsScreenHost(fresh, SettingsDestination.Ssh) }

    /** Remove machine asks first: it deletes the saved key or password and the trusted host key. */
    @Test
    fun sshRemoveConfirm() = snapAfter("settings-ssh-remove-confirm", listOf(Step.Tap("homelab"), Step.Tap("Remove machine")), heightDp = 1400) {
        SettingsScreenHost(populated, SettingsDestination.Ssh)
    }

    /** Another address for a saved machine: its host key is asked for again. */
    @Test
    fun sshOtherAddress() = snapAfter("settings-ssh-other-address", listOf(Step.Tap("homelab"), Step.Type("192.168.1.77", index = 1)), heightDp = 1400) {
        SettingsScreenHost(populated, SettingsDestination.Ssh)
    }

    // ---- Pages with their own view models: their stateless content

    private val logins = listOf(
        dev.locus.core.model.SiteLogin("l1", "https://github.com", "alice-dev", "x-test-only", totpSecret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"),
        dev.locus.core.model.SiteLogin("l2", "https://accounts.example.com", "alice@example.com", "x-test-only", label = "Example Cloud"),
        dev.locus.core.model.SiteLogin("l3", "http://localhost:3000", "admin", "x-test-only"),
    )

    @Test
    fun savedLogins() = snap("settings-saved-logins") {
        SavedLoginsSettings(SavedLoginsState(loading = false, logins = logins), onBack = {}, onSave = { _, _ -> }, onDelete = { _, _ -> })
    }

    @Test
    fun savedLoginsLoading() = snap("settings-saved-logins-loading") {
        SavedLoginsSettings(SavedLoginsState(), onBack = {}, onSave = { _, _ -> }, onDelete = { _, _ -> })
    }

    @Test
    fun savedLoginsEmpty() = snap("settings-saved-logins-empty") {
        SavedLoginsSettings(SavedLoginsState(loading = false), onBack = {}, onSave = { _, _ -> }, onDelete = { _, _ -> })
    }

    @Test
    fun savedLoginsLocked() = snap("settings-saved-logins-locked") {
        SavedLoginsSettings(SavedLoginsState(loading = false, problem = UiText.Res(R.string.settings_logins_problem, "Saved keys aren't open.")), onBack = {}, onSave = { _, _ -> }, onDelete = { _, _ -> })
    }

    @Test
    fun savedLoginAdd() = snap("settings-saved-login-add", heightDp = 1000) {
        SavedLoginsSettings(
            SavedLoginsState(loading = false, logins = logins), onBack = {}, onSave = { _, _ -> }, onDelete = { _, _ -> },
            initialEditing = dev.locus.core.model.SiteLogin("new", "", "", ""),
        )
    }

    @Test
    fun savedLoginEdit() = snap("settings-saved-login-edit", heightDp = 1000) {
        SavedLoginsSettings(SavedLoginsState(loading = false, logins = logins), onBack = {}, onSave = { _, _ -> }, onDelete = { _, _ -> }, initialEditing = logins.first())
    }

    /** A login for a site that has one: the editor names it, and Save asks. */
    @Test
    fun savedLoginReplaces() = snap("settings-saved-login-replaces", heightDp = 1000) { replacing() }

    @Test
    fun savedLoginReplaceConfirm() = snapAfter("settings-saved-login-replace-confirm", listOf(Step.Tap("Save")), heightDp = 1000) { replacing() }

    @androidx.compose.runtime.Composable
    private fun replacing() = SavedLoginsSettings(
        SavedLoginsState(loading = false, logins = logins), onBack = {}, onSave = { _, _ -> }, onDelete = { _, _ -> },
        initialEditing = logins.first().copy(id = "new", username = "alice-work", password = "x-test-only"),
    )

    @Test
    fun network() = snap("settings-network", heightDp = 1000) {
        NetworkSettings(
            NetworkUiState(
                defaults = network,
                saved = SavedNetworkSecrets(proxies = mapOf(SavedNetworkSecrets.DEFAULT_SCOPE to setOf(network.proxy!!.address))),
                usedBy = mapOf("corp-root" to listOf("OpenRouter", "Ollama on the desktop")),
            ),
            onBack = {}, onImport = {}, onDismissMessage = {}, onSetProxy = { _, _, _ -> }, onSetTrustedByAll = { _, _ -> }, onRemove = {},
        )
    }

    /** A proxy with a sign-in and no password for its address, as after a restore: the row and the sheet say so. */
    @Test
    fun networkPasswordNeeded() = snap("settings-network-password-needed", heightDp = 1000, content = networkPage(NetworkUiState(defaults = network)))

    @Test
    fun networkPasswordNeededSheet() = snapAfter(
        "settings-network-password-needed-sheet", listOf(Step.Tap("proxy.northwind.lan:3128")), heightDp = 1100, content = networkPage(NetworkUiState(defaults = network)),
    )

    @Test
    fun networkEmpty() = snap("settings-network-empty") {
        NetworkSettings(NetworkUiState(), onBack = {}, onImport = {}, onDismissMessage = {}, onSetProxy = { _, _, _ -> }, onSetTrustedByAll = { _, _ -> }, onRemove = {})
    }

    @Test
    fun networkImportFailed() = snap("settings-network-import-failed") {
        NetworkSettings(
            NetworkUiState(message = UiText.Plain("That file isn't a PEM or DER certificate.") to true),
            onBack = {}, onImport = {}, onDismissMessage = {}, onSetProxy = { _, _, _ -> }, onSetTrustedByAll = { _, _ -> }, onRemove = {},
        )
    }

    /** Battery optimisation still on for Locus: the caution chip and what it means for long runs. */
    @Test
    fun battery() = snap("settings-battery", heightDp = 1400) {
        BatterySettings(BatteryUiState(DeviceState(batteryPercent = 64, charging = false, network = NetworkKind.UNMETERED), PowerSettings(), unrestricted = false), onBack = {}, onChange = {})
    }

    @Test
    fun batteryHot() = snap("settings-battery-hot", heightDp = 1400) {
        BatterySettings(
            BatteryUiState(
                DeviceState(thermal = ThermalLevel.SEVERE, batteryPercent = 12, powerSave = true, network = NetworkKind.METERED, lowMemory = true),
                PowerSettings(deferWhenHot = false, taskDefaults = TaskConditions(requiresCharging = true, unmeteredOnly = true), downloadsUnmeteredOnly = false),
                unrestricted = true,
            ),
            onBack = {}, onChange = {},
        )
    }

    /** Keep long runs going turned on, and the same page right to left. */
    @Test
    fun batteryLongRuns() = snap("settings-battery-long-runs", heightDp = 1400) { BatteryLongRuns() }

    @Test
    fun batteryLongRunsArabic() {
        RuntimeEnvironment.setQualifiers("+ar-ldrtl")
        snap("settings-battery-long-runs-ar", heightDp = 1400, variants = listOf(Variant.Light360, Variant.Dark411, Variant.Font200)) { BatteryLongRuns() }
    }

    @androidx.compose.runtime.Composable
    private fun BatteryLongRuns() = BatterySettings(
        BatteryUiState(DeviceState(batteryPercent = 64, network = NetworkKind.UNMETERED), PowerSettings(longRuns = true), unrestricted = true),
        onBack = {}, onChange = {},
    )

    /** Before the state is read (or where Android can't say): no chip, no claim. */
    @Test
    fun batteryOptimisationUnknown() = snap("settings-battery-optimisation-unknown", heightDp = 700) {
        BatterySettings(BatteryUiState(DeviceState(batteryPercent = 80, charging = true, network = NetworkKind.UNMETERED), PowerSettings(), unrestricted = null), onBack = {}, onChange = {})
    }

    /** The once-only notice after the GPU took Locus down, and after a kill for memory. */
    @Test
    fun engineStopGpuOff() = snap("settings-engine-stop-gpu-off-sheet") {
        dev.locus.feature.settings.ondevice.EngineStopSheet(
            dev.locus.core.ondevice.EngineStop("gemma-4-e2b", dev.locus.core.ondevice.Accelerator.GPU, dev.locus.core.ondevice.NativePhase.LOAD, dev.locus.core.ondevice.ExitCause.NATIVE_CRASH, 0, gpuTurnedOff = true),
            onDismiss = {},
        )
    }

    @Test
    fun engineStopMemory() = snap("settings-engine-stop-memory-sheet") {
        dev.locus.feature.settings.ondevice.EngineStopSheet(
            dev.locus.core.ondevice.EngineStop("gemma-4-e4b", dev.locus.core.ondevice.Accelerator.GPU, dev.locus.core.ondevice.NativePhase.GENERATE, dev.locus.core.ondevice.ExitCause.MEMORY, 0, gpuTurnedOff = false),
            onDismiss = {},
        )
    }

    private val gpuOffState = dev.locus.feature.settings.ondevice.DetailUiState(
        loading = false,
        info = dev.locus.feature.settings.ondevice.ModelInfo(
            "Gemma 4 E2B", UiText.Plain("Google (LiteRT community)"), "Fast, good for everyday tasks. Best on phones with 8 GB of memory or more.",
            dev.locus.feature.settings.ondevice.Engine.LiteRt, "Apache 2.0", "https://ai.google.dev/gemma/docs/gemma_4_license", null, null, true,
            UiText.Plain("litert-community/gemma-4-E2B-it-litert-lm"),
        ),
        installed = dev.locus.feature.settings.ondevice.InstalledInfo("gemma-4-e2b", 2_588_147_712, null, null, null, null, null, "181938105e0e", true, null, false, true),
        engine = dev.locus.core.ondevice.EngineStatus(modelId = "gemma-4-e2b", backend = dev.locus.core.ondevice.Accelerator.CPU, gpuSkipped = true, loadMillis = 6_200),
        // 2026-12-16 21:40 UTC: the night it stopped.
        gpuOff = dev.locus.core.ondevice.GpuOff(dev.locus.core.ondevice.NativePhase.LOAD, dev.locus.core.ondevice.ExitCause.NATIVE_CRASH, 1_797_457_200_000L),
    )

    /** A Gemma model whose GPU took Locus down: the banner with "Try GPU again", and the engine line saying CPU and why. */
    @Test
    fun onDeviceGpuOff() = snap("settings-ondevice-gpu-off", heightDp = 1400) {
        dev.locus.feature.settings.ondevice.OnDeviceModelDetail(
            gpuOffState,
            onBack = {},
            actions = dev.locus.feature.settings.ondevice.DetailActions(),
        )
    }

    private fun quantOption(name: String, quant: String, size: Long, fit: dev.locus.feature.settings.ondevice.Fit, ram: Long, recommended: Boolean = false) =
        dev.locus.feature.settings.ondevice.QuantOption(name, name, quant, size, ram, fit, "a".repeat(64), null, recommended = recommended)

    private val quantState = dev.locus.feature.settings.ondevice.DetailUiState(
        loading = false,
        info = dev.locus.feature.settings.ondevice.ModelInfo(
            "Qwen3 8B", UiText.Plain("unsloth"), null, dev.locus.feature.settings.ondevice.Engine.LlamaCpp, "apache-2.0", "https://huggingface.co/unsloth/Qwen3-8B-GGUF",
            null, null, null, UiText.Plain("unsloth/Qwen3-8B-GGUF at f6d5376"),
        ),
        options = listOf(
            quantOption("Qwen3-8B-Q2_K.gguf", "Q2_K", 3_280_000_000, dev.locus.feature.settings.ondevice.Fit.Fits, 5_900_000_000),
            quantOption("Qwen3-8B-Q4_K_M.gguf", "Q4_K_M", 5_030_000_000, dev.locus.feature.settings.ondevice.Fit.Fits, 7_900_000_000, recommended = true),
            quantOption("Qwen3-8B-Q6_K.gguf", "Q6_K", 6_730_000_000, dev.locus.feature.settings.ondevice.Fit.Tight, 9_700_000_000),
            quantOption("Qwen3-8B-Q8_0.gguf", "Q8_0", 8_710_000_000, dev.locus.feature.settings.ondevice.Fit.TooLarge, 11_800_000_000),
        ),
        selected = "Qwen3-8B-Q4_K_M.gguf",
        memory = dev.locus.core.ondevice.DeviceMemory(12L * 1024 * 1024 * 1024, null, 6L * 1024 * 1024 * 1024, false),
    )

    /** A search result whose header couldn't be read: every chip, the recommended file, and the "rough figures" note. */
    @Test
    fun onDeviceQuantFit() = snap("settings-ondevice-quant-fit", heightDp = 1400) {
        dev.locus.feature.settings.ondevice.OnDeviceModelDetail(
            quantState.copy(estimateRough = true),
            onBack = {},
            actions = dev.locus.feature.settings.ondevice.DetailActions(),
        )
    }

    /** Over Play's background memory limit on a 12 GB phone (1.75 GB): the note alone, titled (#658). */
    private val backgroundNote = dev.locus.core.ondevice.gguf.BackgroundMemoryWarning(5_600_000_000, (1.75 * 1024 * 1024 * 1024).toLong())

    @Test
    fun onDeviceBackgroundNote() = snap("settings-ondevice-background-note", heightDp = 1400) {
        dev.locus.feature.settings.ondevice.OnDeviceModelDetail(
            quantState.copy(options = quantState.options.map { if (it.quant == "Q4_K_M") it.copy(background = backgroundNote) else it }),
            onBack = {},
            actions = dev.locus.feature.settings.ondevice.DetailActions(),
        )
    }

    /** A tight file that is also over the limit: the fit warning, then the note without a second title. */
    @Test
    fun onDeviceBackgroundNoteTight() = snap("settings-ondevice-background-note-tight", heightDp = 1400) {
        dev.locus.feature.settings.ondevice.OnDeviceModelDetail(
            quantState.copy(
                options = quantState.options.map { if (it.quant == "Q6_K") it.copy(background = backgroundNote.copy(anonymousBytes = 7_300_000_000)) else it },
                selected = "Qwen3-8B-Q6_K.gguf",
            ),
            onBack = {},
            actions = dev.locus.feature.settings.ondevice.DetailActions(),
        )
    }

    /** A pasted file checked before download, over the limit: the note in the offer sheet. */
    @Test
    fun onDeviceOfferBackgroundNote() = snap("settings-ondevice-offer-background-note", heightDp = 1200) {
        dev.locus.feature.settings.ondevice.OfferSheet(
            dev.locus.feature.settings.ondevice.OfferCheck.Ready(
                dev.locus.core.ondevice.gguf.GgufOffer(
                    "Qwen3 4B Instruct", "Qwen3-4B-Q4_K_M.gguf", "https://huggingface.co/unsloth/Qwen3-4B-GGUF/resolve/f6d5376/Qwen3-4B-Q4_K_M.gguf",
                    2_500_000_000, null, "unsloth/Qwen3-4B-GGUF@f6d5376", "apache-2.0", quant = "Q4_K_M", sizeLabel = "4B", tools = true,
                    ramBytes = 4_100_000_000, anonymousBytes = 3_400_000_000,
                ),
                warning = null,
                fit = dev.locus.feature.settings.ondevice.Fit.Fits,
                background = backgroundNote.copy(anonymousBytes = 3_400_000_000),
            ),
            onDownload = {},
            onDismiss = {},
        )
    }

    /** Settings → Models, the on-device default: an imported model over the limit, and one short of memory too. */
    @Test
    fun modelsGgufBackgroundNote() = snap("settings-models-gguf-background-note", heightDp = 600) {
        fun gguf(id: String, name: String, size: Long) = dev.locus.core.ondevice.gguf.GgufModel(
            id = id, name = name, fileName = "$id.gguf", architecture = "qwen3", quant = "Q4_K_M", sizeLabel = "4B", license = "apache-2.0",
            sizeBytes = size, trainedContext = 32_768, contextTokens = 16_384, kvBytesPerToken = 147_456, tools = true, hasTemplate = true, importedAt = 0,
        )
        androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.padding(dev.locus.core.designsystem.Spacing.lg)) {
            GgufModelChoices(
                listOf(
                    GgufRow(gguf("gguf:qwen3-4b", "Qwen3 4B", 2_500_000_000), null, false, backgroundNote.copy(anonymousBytes = 5_600_000_000)),
                    GgufRow(
                        gguf("gguf:qwen3-8b", "Qwen3 8B", 5_030_000_000),
                        "Qwen3 8B needs about 7.9 GB of this phone's 11.2 GB. It may be slow, or Android may stop Locus to free memory. Close other apps first.",
                        false,
                        backgroundNote.copy(anonymousBytes = 8_400_000_000),
                    ),
                ),
                selected = "gguf:qwen3-4b",
                onSelect = {},
            )
        }
    }

    /** The header is being read: the files show fallback figures and a "checking" row. */
    @Test
    fun onDeviceQuantEstimating() = snap("settings-ondevice-quant-estimating", heightDp = 1400) {
        dev.locus.feature.settings.ondevice.OnDeviceModelDetail(
            quantState.copy(estimateLoading = true),
            onBack = {},
            actions = dev.locus.feature.settings.ondevice.DetailActions(),
        )
    }

    @Test
    fun voice() {
        // The shadow's flag outlives a test: say which recognizer this phone has.
        org.robolectric.shadows.ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(false)
        snap("settings-voice") { VoiceSettingsPage(VoiceSettings(speechRate = 1.25f), onBack = {}, onChange = {}) }
    }

    /** Phone and automation, as one page: calendars, reminders, other apps' menu, then what other apps may start. */
    @Test
    fun automation() = snap("settings-phone-automation", heightDp = 2600, variants = Variant.look) {
        PhoneAndAutomation(
            AutomationUiState(
                enabled = true,
                apps = listOf(
                    AutomationApp("net.dinglisch.android.taskerm", "Tasker", allowed = true),
                    AutomationApp("com.arlosoft.macrodroid", "MacroDroid", allowed = true),
                    AutomationApp("com.example.unknownapp", "com.example.unknownapp", allowed = false),
                ),
                permission = "dev.locus.permission.RUN_TASK",
            ),
            assistant = false,
        )
    }

    @androidx.compose.runtime.Composable
    private fun PhoneAndAutomation(automation: AutomationUiState, assistant: Boolean) = PhoneSettings(
        PhoneUiState(PhoneProbe(CalendarAccess.ALLOWED, calendars, exactAlarms = true, notifications = true, loaded = true), chosenId = 3, chosenName = "Work (Exchange)", upcoming = 2),
        onBack = {}, onAllowCalendar = {}, onPick = {}, onAppInfo = {}, onExactAlarms = {}, onNotifications = {},
        automation = { automationSections(automation, onSetEnabled = {}, assistant = assistant) },
    )

    private val calendars = listOf(
        dev.locus.core.data.device.WritableCalendar(1, "Personal", "ana@example.com", primary = true),
        dev.locus.core.data.device.WritableCalendar(2, "Family", "ana@example.com"),
        dev.locus.core.data.device.WritableCalendar(3, "Work (Exchange)", "ana.silva@contoso.example"),
        dev.locus.core.data.device.WritableCalendar(4, "Nextcloud", "ana@cloud.example"),
    )

    private fun phone(state: PhoneUiState, textMenu: Boolean = true) = @androidx.compose.runtime.Composable {
        PhoneSettings(state, onBack = {}, onAllowCalendar = {}, onPick = {}, onAppInfo = {}, onExactAlarms = {}, onNotifications = {}, textMenu = textMenu)
    }

    /** Settings → Phone with access: the writable calendars, Work picked, exact timing on, reminders to come. */
    @Test
    fun phone() = snap("settings-phone", heightDp = 1400, content = phone(PhoneUiState(PhoneProbe(CalendarAccess.ALLOWED, calendars, exactAlarms = true, notifications = true, loaded = true), chosenId = 3, chosenName = "Work (Exchange)", upcoming = 2)))

    /** Before calendar access: one row to allow it; exact timing off. */
    @Test
    fun phoneNotAsked() = snap("settings-phone-not-asked", content = phone(PhoneUiState(PhoneProbe(CalendarAccess.NOT_ASKED, exactAlarms = false, notifications = true, loaded = true))))

    /** Android won't ask again, and notifications are off: both say what to do. */
    @Test
    fun phoneBlocked() = snap("settings-phone-blocked", content = phone(PhoneUiState(PhoneProbe(CalendarAccess.BLOCKED, exactAlarms = false, notifications = false, loaded = true))))

    /** "Locus" taken out of other apps' text-selection menu (docs/design/everyday-tools.md). */
    @Test
    fun phoneTextMenuOff() = snap(
        "settings-phone-text-menu-off",
        heightDp = 1400,
        content = phone(PhoneUiState(PhoneProbe(CalendarAccess.NOT_ASKED, exactAlarms = true, notifications = true, loaded = true)), textMenu = false),
    )

    /** Access, but every calendar is read-only. */
    @Test
    fun phoneNoWritable() = snap("settings-phone-no-calendar", content = phone(PhoneUiState(PhoneProbe(CalendarAccess.ALLOWED, emptyList(), loaded = true))))

    /** Locus's explanation before Android's calendar prompt. */
    @Test
    fun calendarRationale() = snap("settings-phone-rationale-sheet") { CalendarRationaleSheet(onContinue = {}, onDismiss = {}) }

    /** When Android won't show its prompt again. */
    @Test
    fun calendarBlockedSheet() = snap("settings-phone-blocked-sheet") {
        PermissionBlockedSheet("Calendar access is turned off for Locus. Allow it in App info → Permissions → Calendar.", onAppInfo = {}, onDismiss = {})
    }

    @Test
    fun automationOff() = snap("settings-phone-automation-off", heightDp = 2400) {
        PhoneAndAutomation(AutomationUiState(enabled = false, permission = "dev.locus.permission.RUN_TASK"), assistant = true)
    }

    private fun backup(state: BackupUiState) = @androidx.compose.runtime.Composable {
        BackupSettings(state, onBack = {}, onIncludeWorkspace = {}, onIncludeVault = {}, onBackUp = {}, onCancelBackup = {}, onDismissResult = {}, onRestore = {})
    }

    // The backup password sheet's new states (the empty, short and mismatched ones are with the restore
    // sheets below): a password anyone would try, and a strong one.
    private val passwordSheet = @androidx.compose.runtime.Composable { NewPasswordSheet(includesVault = true, fields = androidx.compose.runtime.remember { BackupPasswordFields() }, onDismiss = {}, onDone = {}) }

    @Test
    fun backupPasswordWeak() = snapAfter("settings-backup-password-weak", listOf(Step.Type("aaaaaaaa", 0), Step.Type("aaaaaaaa", 1)), heightDp = 900, content = passwordSheet)

    @Test
    fun backupPasswordStrong() = snapAfter("settings-backup-password-strong", listOf(Step.Type("violet harbor lamp", 0), Step.Type("violet harbor lamp", 1)), heightDp = 900, content = passwordSheet)

    // Settings → Backup & restore → Automatic backups: off, on and fine, never run, running, and each problem.
    private fun autoBackup(state: AutoBackupUiState) = @androidx.compose.runtime.Composable {
        BackupSettings(
            BackupUiState(estimate = BackupEstimate(48_300_000, 1_240_000_000)),
            onBack = {}, onIncludeWorkspace = {}, onIncludeVault = {}, onBackUp = {}, onCancelBackup = {}, onDismissResult = {}, onRestore = {},
            autoBackup = state,
        )
    }

    private val autoOn = AutoBackupUiState(
        enabled = true,
        folderName = "Backups",
        lastRunAt = 1_767_234_900_000,
        lastOutcome = dev.locus.core.model.AutoBackupOutcome.Success,
    )

    @Test fun autoBackupOff() = snap("settings-backup-auto-off", heightDp = 2000, content = autoBackup(AutoBackupUiState()))
    @Test fun autoBackupOn() = snap("settings-backup-auto-on", heightDp = 2400, content = autoBackup(autoOn))
    @Test fun autoBackupNeverRun() = snap("settings-backup-auto-never-run", heightDp = 2400, content = autoBackup(AutoBackupUiState(enabled = true, everyDays = 7, keep = 10, folderName = "Backups")))
    @Test fun autoBackupRunning() = snap("settings-backup-auto-running", heightDp = 2400, content = autoBackup(autoOn.copy(running = true)))
    @Test fun autoBackupFolderLost() = snap("settings-backup-auto-folder-lost", heightDp = 2600, content = autoBackup(autoOn.copy(lastOutcome = dev.locus.core.model.AutoBackupOutcome.FolderLost)))
    @Test fun autoBackupKeyLost() = snap("settings-backup-auto-key-lost", heightDp = 2600, content = autoBackup(autoOn.copy(lastOutcome = dev.locus.core.model.AutoBackupOutcome.KeyLost)))

    @Test fun autoBackupKeysUnread() = snap("settings-backup-auto-keys-unread", heightDp = 2600, content = autoBackup(autoOn.copy(lastKeysUnread = true)))
    @Test fun autoBackupNotificationsOff() = snap("settings-backup-auto-notifications-off", heightDp = 2600, content = autoBackup(autoOn.copy(notificationsOff = true, saveFailed = true)))
    @Test fun autoBackupKeyUnavailable() = snap("settings-backup-auto-key-unavailable", heightDp = 2600, content = autoBackup(autoOn.copy(lastOutcome = dev.locus.core.model.AutoBackupOutcome.KeyUnavailable)))

    @Test
    fun autoBackupFailed() = snap(
        "settings-backup-auto-failed",
        heightDp = 2600,
        content = autoBackup(autoOn.copy(lastOutcome = dev.locus.core.model.AutoBackupOutcome.Failed, lastMessage = "No space left on device")),
    )

    @Test fun backupIdle() = snap("settings-backup", content = backup(BackupUiState(estimate = BackupEstimate(baseBytes = 48_300_000, workspaceBytes = 1_240_000_000), includeWorkspace = true)))
    @Test fun backupEstimating() = snap("settings-backup-estimating", content = backup(BackupUiState()))
    @Test fun backupWithKeys() = snap("settings-backup-with-keys", content = backup(BackupUiState(estimate = BackupEstimate(48_300_000, 1_240_000_000), includeVault = true)))

    @Test
    fun backupRunning() = snap(
        "settings-backup-running",
        content = backup(BackupUiState(estimate = BackupEstimate(48_300_000, 1_240_000_000), includeWorkspace = true, backupProgress = BackupProgress(UiText.Res(R.string.settings_backup_progress_backing_up), 512_000_000, 1_288_300_000))),
    )

    @Test fun backupDone() = snap("settings-backup-done", content = backup(BackupUiState(estimate = BackupEstimate(48_300_000, 0), result = BackupResult(UiText.Res(R.string.settings_backup_saved, "46.1 MB"), failed = false))))

    @Test
    fun backupDoneUnchecked() = snap(
        "settings-backup-done-unchecked",
        content = backup(BackupUiState(estimate = BackupEstimate(48_300_000, 0), result = BackupResult(UiText.Res(R.string.settings_backup_saved_unchecked, "46.1 MB"), failed = false, caution = true))),
    )

    @Test
    fun backupFailed() = snap(
        "settings-backup-failed",
        content = backup(BackupUiState(estimate = BackupEstimate(48_300_000, 0), result = backupFailure(java.io.IOException("write failed: ENOSPC (No space left on device)")))),
    )

    @Test fun backupRunActive() = snap("settings-backup-run-active", content = backup(BackupUiState(estimate = BackupEstimate(48_300_000, 0), runActive = true)))

    private val diagnostics = listOf(
        DiagnosticEntry("d1", DiagnosticKind.CRASH, now - 3 * hour, "Crash in ChatViewModel", "java.lang.IllegalStateException: Conversation 4f2a not found\n\tat dev.locus.feature.chat.ChatViewModel.load(ChatViewModel.kt:212)"),
        DiagnosticEntry("d2", DiagnosticKind.EXIT, now - day, "Stopped by Android: low memory", "The system killed Locus while it was in the background (importance 400)."),
        DiagnosticEntry("d3", DiagnosticKind.ERROR, now - 2 * day, "Provider error: OpenRouter 429", "Rate limited: retry after 30 s."),
        DiagnosticEntry("d4", DiagnosticKind.STORAGE, now - 5 * day, "Database grew past 500 MB", "Chats and history use 512 MB."),
    )

    @Test fun diagnosticsPopulated() = snap("settings-diagnostics", heightDp = 1000) { DiagnosticsSettings(diagnostics, onBack = {}, onShare = {}, onClear = {}, wakeUsedMs = 42 * 60_000L) }
    @Test fun diagnosticsEmpty() = snap("settings-diagnostics-empty") { DiagnosticsSettings(emptyList(), onBack = {}, onShare = {}, onClear = {}) }

    // The Memory row (#658): this phone's Play tier, a phone outside the tiers, and /proc unreadable. The empty page above shows "Reading…".
    @Test fun diagnosticsMemoryTier() = snap("settings-diagnostics-memory-tier", heightDp = 1000) {
        DiagnosticsSettings(emptyList(), onBack = {}, onShare = {}, onClear = {}, memory = MemoryReading(412L * 1024 * 1024, 11L * 1024 * 1024 * 1024))
    }
    @Test fun diagnosticsMemoryNoTier() = snap("settings-diagnostics-memory-no-tier", heightDp = 1000) {
        DiagnosticsSettings(emptyList(), onBack = {}, onShare = {}, onClear = {}, memory = MemoryReading(412L * 1024 * 1024, 24L * 1024 * 1024 * 1024))
    }
    @Test fun diagnosticsMemoryUnreadable() = snap("settings-diagnostics-memory-unreadable", heightDp = 1000) {
        DiagnosticsSettings(emptyList(), onBack = {}, onShare = {}, onClear = {}, memory = MemoryReading(null, 7L * 1024 * 1024 * 1024 + 512L * 1024 * 1024))
    }

    private val checks = listOf(
        SelfTestRow("vault", EngineText.Plain("Saved keys"), SelfTestResult("vault", EngineText.Plain("Saved keys"), SelfTestLevel.Pass, EngineText.Plain("7 keys open with the hardware key."))),
        SelfTestRow("database", EngineText.Plain("Database"), SelfTestResult("database", EngineText.Plain("Database"), SelfTestLevel.Pass, EngineText.Plain("Integrity check passed (48 MB)."))),
        SelfTestRow("storage", EngineText.Plain("Free space"), SelfTestResult("storage", EngineText.Plain("Free space"), SelfTestLevel.Warn, EngineText.Plain("1.2 GB free. Downloads and Linux packages need more."), SelfTestFix.OpenStorage)),
        SelfTestRow("notifications", EngineText.Plain("Notifications"), SelfTestResult("notifications", EngineText.Plain("Notifications"), SelfTestLevel.Fail, EngineText.Plain("Turned off: tasks can't tell you when they finish."), SelfTestFix.NotificationSettings)),
        SelfTestRow("linux", EngineText.Plain("Linux"), SelfTestResult("linux", EngineText.Plain("Linux"), SelfTestLevel.Skipped, EngineText.Plain("Not installed."))),
        SelfTestRow("workspace", EngineText.Plain("Workspace"), SelfTestResult("workspace", EngineText.Plain("Workspace"), SelfTestLevel.Pass, EngineText.Plain("Readable and writable."))),
    )

    @Test
    fun selfTestDone() = snap("settings-self-test", heightDp = 1100) {
        SelfTestSettings(SelfTestUiState(rows = checks, includeProviders = false, providerCount = 3, finishedAt = now - 60_000), onBack = {}, onRun = {}, onIncludeProviders = {}, onFix = { _, _ -> })
    }

    @Test
    fun selfTestRunning() = snap("settings-self-test-running", heightDp = 1100) {
        val rows = checks.mapIndexed { i, r -> if (i < 2) r else r.copy(result = null) }
        SelfTestSettings(SelfTestUiState(rows = rows, checking = "storage", running = true, providerCount = 3), onBack = {}, onRun = {}, onIncludeProviders = {}, onFix = { _, _ -> })
    }

    @Test
    fun selfTestAllPass() = snap("settings-self-test-all-pass", heightDp = 1100) {
        // Every check passing, with the words a pass actually shows.
        val passed = mapOf(
            "storage" to "18.4 GB free.",
            "notifications" to "On: tasks can tell you when they finish.",
            "linux" to "Installed and starts.",
        )
        val rows = checks.map { r -> r.copy(result = r.result!!.copy(level = SelfTestLevel.Pass, fix = null, detail = passed[r.id]?.let(EngineText::Plain) ?: r.result!!.detail)) }
        SelfTestSettings(SelfTestUiState(rows = rows, includeProviders = true, providerCount = 3, finishedAt = now - 60_000), onBack = {}, onRun = {}, onIncludeProviders = {}, onFix = { _, _ -> })
    }

    @Test
    fun selfTestError() = snap("settings-self-test-error") {
        SelfTestSettings(SelfTestUiState(error = "Couldn't read the provider list: settings file is locked."), onBack = {}, onRun = {}, onIncludeProviders = {}, onFix = { _, _ -> })
    }

    private val storageReport = StorageReport(
        items = listOf(
            StorageItem(StorageArea.Database, 48_300_000),
            StorageItem(StorageArea.Workspace, 1_240_000_000),
            StorageItem(StorageArea.Trash, 86_000_000),
            StorageItem(StorageArea.Snapshots, 23_600_000),
            StorageItem(StorageArea.Linux, 712_000_000),
            StorageItem(StorageArea.Models, 2_580_000_000),
            StorageItem(StorageArea.Browser, 64_000_000),
            StorageItem(StorageArea.Caches, 12_400_000),
            StorageItem(StorageArea.Logs, 380_000),
            StorageItem(StorageArea.AgentHome, null),
        ),
        freeBytes = 18_400_000_000,
        totalBytes = 128_000_000_000,
        takenAt = now - 30_000,
    )

    private fun storage(state: StorageUiState) = @androidx.compose.runtime.Composable {
        StorageSettings(state, onBack = {}, onRefresh = {}, onAction = {}, onOpenModels = {}, onOpenLinux = {})
    }

    @Test fun storageReport() = snap("settings-storage", heightDp = 1300, content = storage(StorageUiState(report = storageReport, measuring = false)))
    @Test fun storageMeasuring() = snap("settings-storage-measuring", content = storage(StorageUiState()))
    @Test fun storageError() = snap("settings-storage-error", content = storage(StorageUiState(measuring = false, error = UiText.Plain("Permission denied: /data/user/0/dev.locus/files/linux"))))
    @Test fun storageBusy() = snap("settings-storage-clearing", heightDp = 1200, content = storage(StorageUiState(report = storageReport, measuring = true, busy = StorageAction.ClearCaches)))

    /** Command snapshots being cleared (docs/design/shell-snapshots.md): the row's Clear turns into a spinner. */
    @Test fun storageClearingSnapshots() = snap("settings-storage-clearing-snapshots", heightDp = 1300, content = storage(StorageUiState(report = storageReport, measuring = false, busy = StorageAction.ClearSnapshots)))

    // ---- About and its Updates section

    @Test
    fun about() {
        val vm = main.own(UpdatesViewModel(graph.updates(), graph.storeUpdates()))
        runBlocking { withTimeout(10_000) { vm.uiState.first { it.info != null } } }
        snap("settings-about", heightDp = 1600) { AboutSettings(onBack = {}, onRunSetup = {}, updatesViewModel = vm, lock = AppLockSectionState()) }
    }

    /** A build with `-Plocus.privacyUrl`: Privacy policy under the privacy map. */
    @Test
    fun aboutPrivacyPolicy() {
        val vm = main.own(UpdatesViewModel(graph.updates(), graph.storeUpdates()))
        runBlocking { withTimeout(10_000) { vm.uiState.first { it.info != null } } }
        snap("settings-about-privacy-policy", heightDp = 1700) {
            AboutSettings(onBack = {}, onRunSetup = {}, updatesViewModel = vm, lock = AppLockSectionState(), privacyUrl = "https://example.org/locus/privacy")
        }
    }

    // ---- Where your data goes, the privacy map (docs/design/privacy-map.md): set up, and nothing set up

    private val privacyConfigured: PrivacyMap by lazy {
        val settings = dev.locus.core.model.AppSettings(
            providers = listOf(anthropic, openRouter, ollama, ProviderConfig("phone", "On this phone", ApiFormat.ON_DEVICE, "", "gemma-4-e2b")),
            defaultProviderId = "anthropic",
            helperProviderId = "openrouter",
            fallbackModels = listOf(ModelRef("openrouter", "deepseek/deepseek-chat-v3.1")),
            reviewerMode = ReviewerMode.REVIEW_ASKS,
            modelCatalog = true,
            network = network,
            sshHosts = populated.sshHosts,
            customAgents = listOf(dev.locus.core.model.CustomAgent("custom-1", "Aider", "aider --acp")),
            telegramRemote = dev.locus.core.model.TelegramRemoteSettings(approvals = true),
        )
        val connectors = listOf(
            dev.locus.core.agent.home.Connector(id = "ha", kind = "mcp", name = "Home Assistant", description = "", baseUrl = "https://ha.okafor.home:8123/api/mcp"),
            dev.locus.core.agent.home.Connector(id = "fs", kind = "mcp", name = "Filesystem", description = "", local = dev.locus.core.agent.home.Connector.Local("npx -y @modelcontextprotocol/server-filesystem /workspace")),
        )
        val keyed = setOf("firecrawl", "brave", "github", "vercel", "telegram", "ntfy", "email")
        privacyMap(
            settings,
            { it.id in keyed },
            PrivacyExtras(connectors = connectors, emailHosts = listOf("imap.fastmail.com", "smtp.fastmail.com")),
            UpdateInfo(UpdateAvailability.Available, enabled = true, checkedAt = 0, installedVersion = "0.2.0"),
            now,
        )
    }

    private val privacyEmpty: PrivacyMap by lazy {
        privacyMap(dev.locus.core.model.AppSettings(), { false }, PrivacyExtras(), UpdateInfo(UpdateAvailability.Available, enabled = false, checkedAt = 0, installedVersion = "0.2.0"), now)
    }

    @Test fun privacy() = snap("settings-privacy", heightDp = 4100) { PrivacySettings(privacyConfigured, onBack = {}) }

    /** A backup provider's row when 2 projects and 1 chat turned backups off and 1 project keeps them to one provider (#850). */
    private val backupScopesRow: ModelDestination by lazy {
        val settings = dev.locus.core.model.AppSettings(
            providers = listOf(anthropic, openRouter), defaultProviderId = "anthropic",
            fallbackModels = listOf(ModelRef("openrouter", "deepseek/deepseek-chat-v3.1")),
            projectBackupUse = mapOf("garden" to dev.locus.core.model.BackupUse.NONE, "taxes" to dev.locus.core.model.BackupUse.NONE, "site" to dev.locus.core.model.BackupUse.SAME_PROVIDER),
            chatBackupUse = mapOf("c1" to dev.locus.core.model.BackupUse.NONE),
        )
        privacyMap(settings, { false }, PrivacyExtras(), null, now).providers.first { it.fallback }
    }

    @Test fun privacyBackupScopes() = snap("settings-privacy-backup-scopes", heightDp = 420) {
        androidx.compose.material3.Surface(color = androidx.compose.material3.MaterialTheme.colorScheme.background) {
            dev.locus.core.designsystem.JoinedList { piece { ProviderDestinationRow(backupScopesRow, onClick = {}) } }
        }
    }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "+es")
    fun privacyBackupScopesSpanish() = snap("settings-privacy-backup-scopes-es", heightDp = 420) {
        androidx.compose.material3.Surface(color = androidx.compose.material3.MaterialTheme.colorScheme.background) {
            dev.locus.core.designsystem.JoinedList { piece { ProviderDestinationRow(backupScopesRow, onClick = {}) } }
        }
    }
    @Test fun privacyEmpty() = snap("settings-privacy-empty", heightDp = 3100) { PrivacySettings(privacyEmpty, onBack = {}) }
    @Test fun privacyLoading() = snap("settings-privacy-loading", variants = listOf(dev.locus.core.screenshot.Variant.Light360)) { PrivacySettings(null, onBack = {}) }

    // ---- Lock Locus (docs/design/app-lock.md): off, on with Lock after, no screen lock, and suspended

    private fun lockSection(state: AppLockSectionState) = @androidx.compose.runtime.Composable {
        SettingsPageScaffold("About and privacy", onBack = {}) { appLockSection(state, AppLockSectionActions()) }
    }

    @Test fun lockOff() = snap("settings-lock-off", heightDp = 700, content = lockSection(AppLockSectionState()))

    @Test fun lockOn() = snap("settings-lock-on", heightDp = 900, content = lockSection(AppLockSectionState(enabled = true, lockAfterMinutes = 5, lockedChats = 2)))

    @Test fun lockNoScreenLock() = snap("settings-lock-no-screen-lock", heightDp = 900, content = lockSection(AppLockSectionState(available = false)))

    @Test fun lockSuspended() = snap("settings-lock-suspended", heightDp = 900, content = lockSection(AppLockSectionState(available = false, enabled = true, lockedChats = 1)))

    @Test
    fun lockTurningOffLockedOut() = snap(
        "settings-lock-locked-out",
        heightDp = 900,
        content = lockSection(AppLockSectionState(enabled = true, outcome = dev.locus.core.model.DeviceAuthOutcome.LOCKOUT_PERMANENT)),
    )

    private val release = Release(
        tag = "v0.2.0",
        name = "Locus 0.2.0",
        body = "## What's new\n\n- **Projects**: group chats, files and memory per project.\n- Voice mode can be interrupted by speaking.\n- Faster Linux start-up.\n\n## Fixes\n\n- Backups no longer stall on large workspaces.",
        htmlUrl = "https://github.com/locus-app/locus/releases/tag/v0.2.0",
        publishedAt = "2026-10-28T09:12:00Z",
        assets = listOf(ReleaseAsset("locus-0.2.0-arm64-v8a.apk", "https://github.com/locus-app/locus/releases/download/v0.2.0/locus-0.2.0-arm64-v8a.apk", size = 61_400_000)),
    )

    private val info = UpdateInfo(UpdateAvailability.Available, enabled = true, checkedAt = now - 2 * hour, installedVersion = "0.1.4")

    private fun updates(ui: UpdatesUiState) = @androidx.compose.runtime.Composable {
        SettingsPageScaffold("About and privacy", onBack = {}) {
            val store = ui.store
            if (store != null) storeUpdatesSection(store, StoreUpdateActions()) else updatesSection(ui, UpdateActions())
        }
    }

    @Test fun updatesUpToDate() = snap("settings-updates-up-to-date", heightDp = 500, content = updates(UpdatesUiState(info, UpdateState.UpToDate("0.1.4"))))
    @Test fun updatesChecking() = snap("settings-updates-checking", heightDp = 500, content = updates(UpdatesUiState(info, UpdateState.Checking)))
    @Test fun updatesAvailable() = snap("settings-updates-available", heightDp = 1000, content = updates(UpdatesUiState(info, UpdateState.Available(release, skipped = false))))
    @Test fun updatesSkipped() = snap("settings-updates-skipped", heightDp = 600, content = updates(UpdatesUiState(info, UpdateState.Available(release, skipped = true))))
    @Test fun updatesDownloading() = snap("settings-updates-downloading", heightDp = 1000, content = updates(UpdatesUiState(info, UpdateState.Downloading(release, 22_000_000, 61_400_000))))
    @Test fun updatesReady() = snap("settings-updates-ready", heightDp = 1000, content = updates(UpdatesUiState(info, UpdateState.ReadyToInstall(release))))
    @Test fun updatesFailed() = snap("settings-updates-failed", heightDp = 700, content = updates(UpdatesUiState(info, UpdateState.Failed(UpdateProblem.ChecksumMismatch, release))))
    @Test fun updatesNoNetwork() = snap("settings-updates-no-network", heightDp = 700, content = updates(UpdatesUiState(info, UpdateState.Failed(UpdateProblem.NoNetwork, null))))

    /** Android's developer verification: blocked, no connection to check, and the older Android that can't tell a block from a cancel. */
    @Test fun updatesVerificationBlocked() = snap("settings-updates-verification-blocked", heightDp = 800, content = updates(UpdatesUiState(info, UpdateState.Failed(UpdateProblem.VerificationBlocked, release))))
    @Test fun updatesVerificationOffline() = snap("settings-updates-verification-offline", heightDp = 800, content = updates(UpdatesUiState(info, UpdateState.Failed(UpdateProblem.VerificationNoNetwork, release))))
    @Test fun updatesCancelledOrBlocked() = snap("settings-updates-cancelled-or-blocked", heightDp = 800, content = updates(UpdatesUiState(info, UpdateState.Failed(UpdateProblem.InstallCancelledOrBlocked, release))))
    @Test fun updatesFromStore() = snap("settings-updates-from-store", heightDp = 500, content = updates(UpdatesUiState(info.copy(availability = UpdateAvailability.FromStore("F-Droid"), enabled = false))))
    @Test fun updatesOff() = snap("settings-updates-off", heightDp = 500, content = updates(UpdatesUiState(info.copy(enabled = false, checkedAt = 0), UpdateState.Idle)))

    /** Beta versions on, and a newer pre-release found: the card says Beta before anything else. */
    @Test fun updatesBetaAvailable() = snap(
        "settings-updates-beta-available", heightDp = 1100,
        content = updates(UpdatesUiState(info.copy(beta = true), UpdateState.Available(release.copy(tag = "v0.2.0-beta.1", prerelease = true), skipped = false))),
    )

    /** Beta on, nothing newer: the switch is on under the daily check. */
    @Test fun updatesBetaUpToDate() = snap("settings-updates-beta-up-to-date", heightDp = 600, content = updates(UpdatesUiState(info.copy(beta = true), UpdateState.UpToDate("0.1.4"))))

    // ---- The Play build's Updates section (installed from Google Play) and its app-wide notices

    private fun store(state: dev.locus.core.data.updates.StoreUpdateState, busy: Boolean = false, restart: dev.locus.core.data.updates.StoreRestart = dev.locus.core.data.updates.StoreRestart.None) =
        updates(UpdatesUiState(info, store = StoreUpdatesUi(state, busy, restart)))

    @Test fun storeUpdatesUpToDate() = snap("settings-store-updates-up-to-date", heightDp = 500, content = store(dev.locus.core.data.updates.StoreUpdateState.UpToDate))
    @Test fun storeUpdatesChecking() = snap("settings-store-updates-checking", heightDp = 500, content = store(dev.locus.core.data.updates.StoreUpdateState.Checking))
    @Test fun storeUpdatesAvailable() = snap("settings-store-updates-available", heightDp = 800, content = store(dev.locus.core.data.updates.StoreUpdateState.Available(versionCode = 110)))
    @Test fun storeUpdatesUrgentBusy() = snap(
        "settings-store-updates-urgent-busy", heightDp = 900,
        content = store(dev.locus.core.data.updates.StoreUpdateState.Available(versionCode = 110, priority = 5, immediateAllowed = true), busy = true),
    )
    @Test fun storeUpdatesDownloading() = snap("settings-store-updates-downloading", heightDp = 800, content = store(dev.locus.core.data.updates.StoreUpdateState.Downloading(12_300_000, 17_100_000)))
    @Test fun storeUpdatesReady() = snap("settings-store-updates-ready", heightDp = 800, content = store(dev.locus.core.data.updates.StoreUpdateState.Downloaded))
    @Test fun storeUpdatesReadyBusy() = snap("settings-store-updates-ready-busy", heightDp = 800, content = store(dev.locus.core.data.updates.StoreUpdateState.Downloaded, busy = true))
    @Test fun storeUpdatesWaitingForTask() = snap(
        "settings-store-updates-waiting", heightDp = 800,
        content = store(dev.locus.core.data.updates.StoreUpdateState.Downloaded, busy = true, restart = dev.locus.core.data.updates.StoreRestart.WaitingForTask),
    )
    @Test fun storeUpdatesInstalling() = snap("settings-store-updates-installing", heightDp = 700, content = store(dev.locus.core.data.updates.StoreUpdateState.Installing))
    @Test fun storeUpdatesStalled() = snap("settings-store-updates-stalled", heightDp = 800, content = store(dev.locus.core.data.updates.StoreUpdateState.Stalled))
    @Test fun storeUpdatesStalledBusy() = snap("settings-store-updates-stalled-busy", heightDp = 800, content = store(dev.locus.core.data.updates.StoreUpdateState.Stalled, busy = true))
    @Test fun storeUpdatesFullScreenOnly() = snap(
        "settings-store-updates-full-screen-only", heightDp = 800,
        content = store(dev.locus.core.data.updates.StoreUpdateState.Available(versionCode = 110, flexibleAllowed = false, immediateAllowed = true)),
    )
    @Test fun storeUpdatesFullScreenOnlyBusy() = snap(
        "settings-store-updates-full-screen-only-busy", heightDp = 800,
        content = store(dev.locus.core.data.updates.StoreUpdateState.Available(versionCode = 110, flexibleAllowed = false, immediateAllowed = true), busy = true),
    )
    @Test fun storeUpdatesNotOwned() = snap(
        "settings-store-updates-not-owned", heightDp = 800,
        content = store(dev.locus.core.data.updates.StoreUpdateState.Failed(dev.locus.core.data.updates.StoreUpdateProblem.NotOwned)),
    )
    @Test fun storeUpdateReadySheet() = snap("settings-store-update-ready-sheet") { StoreUpdateReadySheet(busy = false, onRestart = {}, onNotNow = {}) }
    @Test fun storeUpdateReadySheetBusy() = snap("settings-store-update-ready-sheet-busy") { StoreUpdateReadySheet(busy = true, onRestart = {}, onNotNow = {}) }
    @Test fun storeUpdateRestartingSheet() = snap("settings-store-update-restarting-sheet") { StoreUpdateRestartingSheet(onRestartNow = {}, onNotNow = {}) }

    // ---- Sheets

    @Test fun helperPromptDefault() = snap("settings-helper-prompt-sheet") { HelperPromptSheet(HelperPrompt.SUGGESTIONS, saved = null, onSave = {}, onDismiss = {}) }

    @Test
    fun helperPromptCustom() = snap("settings-helper-prompt-sheet-custom") {
        HelperPromptSheet(HelperPrompt.TITLE, saved = "Write a 3–6 word title for this chat. No quotes.\n\n{chat}", onSave = {}, onDismiss = {})
    }

    @Test
    fun helperPromptInvalid() = snap("settings-helper-prompt-sheet-invalid") {
        HelperPromptSheet(HelperPrompt.COMPACTION, saved = "Summarise the conversation in five bullet points.", onSave = {}, onDismiss = {})
    }

    @Test
    fun providerNetworkSheet() = snap("settings-provider-network-sheet", heightDp = 1200) {
        ProviderNetworkSheet(
            providerId = "openrouter",
            providerName = "OpenRouter",
            signsIn = false,
            draft = NetworkDraft(openRouter.network.copy(certificateIds = listOf("corp-root"))),
            defaults = network,
            savedSecrets = SavedNetworkSecrets(headers = mapOf("openrouter" to setOf("http-referer"))),
            onDismiss = {},
        )
    }

    // Extra request fields (#898): the list, and adding some.

    private val fieldVariants = listOf(Variant.Light360, Variant.Dark411, Variant.Font200)

    private fun fieldsSheet(names: List<String>, format: ApiFormat = ApiFormat.OPENAI_CHAT): @androidx.compose.runtime.Composable () -> Unit = {
        ProviderFieldsSheet(
            "openrouter", "OpenRouter", format, NetworkDraft(ProviderNetwork(fieldNames = names)).apply { if (names.size > 1) addFields(mapOf("metadata" to "{}")) },
            SavedNetworkSecrets(fields = mapOf("openrouter" to setOf("provider"))), onDismiss = {},
        )
    }

    @Test fun requestFieldsEmpty() = snap("settings-request-fields-empty", heightDp = 700, variants = fieldVariants, content = fieldsSheet(emptyList()))
    @Test fun requestFields() = snap("settings-request-fields", heightDp = 1300, variants = fieldVariants, content = fieldsSheet(listOf("provider", "service_tier", "cache_control")))

    private fun addFields(name: String, text: String) = snapAfter(name, if (text.isEmpty()) emptyList() else listOf(Step.Type(text)), heightDp = 1100, variants = fieldVariants) {
        PrivateComposable("dev.locus.feature.settings.ProviderFieldsEditorKt", "AddFieldsSheet", ApiFormat.OPENAI_CHAT, listOf("provider"), { _: Map<String, String> -> }, {})
    }

    @Test fun addFieldsEmpty() = addFields("settings-request-fields-add", "")
    @Test fun addFieldsFilled() = addFields("settings-request-fields-add-filled", """{"provider": {"order": ["deepinfra"], "allow_fallbacks": false}, "user": "{chat_id}"}""")
    @Test fun addFieldsOwned() = addFields("settings-request-fields-add-owned", """{"max_tokens": 2000}""")
    @Test fun addFieldsBroken() = addFields("settings-request-fields-add-broken", """{"user": """)

    @Test
    fun providerNetworkSheetCustomProxy() = snap("settings-provider-network-sheet-custom-proxy", heightDp = 1700) {
        ProviderNetworkSheet(
            providerId = "ollama",
            providerName = "Ollama on the desktop",
            signsIn = false,
            draft = NetworkDraft(ProviderNetwork(headerNames = listOf("Authorization"), proxyMode = ProxyMode.CUSTOM, proxy = ProxyConfig(ProxyType.SOCKS5, "10.8.0.1", 1080), http1Only = true)),
            defaults = NetworkDefaults(),
            savedSecrets = SavedNetworkSecrets(),
            onDismiss = {},
        )
    }

    @Test
    fun providerNetworkSheetPasswordNeeded() = snap("settings-provider-network-sheet-password-needed", heightDp = 1700) {
        ProviderNetworkSheet(
            providerId = "ollama",
            providerName = "Ollama on the desktop",
            signsIn = false,
            draft = NetworkDraft(ProviderNetwork(proxyMode = ProxyMode.CUSTOM, proxy = ProxyConfig(ProxyType.SOCKS5, "10.8.0.1", 1080, hasCredentials = true))),
            defaults = NetworkDefaults(),
            savedSecrets = SavedNetworkSecrets(),
            onDismiss = {},
        )
    }

    @Test
    fun chatGptSignedIn() = snap("settings-chatgpt-signed-in", heightDp = 300) {
        // As the provider editor lays it out: in a column, on the screen's background.
        OnScreen { ChatGptAccountSection("chatgpt", signedIn = true, email = "maya.okafor@fastmail.com", actions = ChatGptActions.None) }
    }

    @Test
    fun chatGptSignedOut() = snap("settings-chatgpt-signed-out", heightDp = 300) {
        OnScreen { ChatGptAccountSection("chatgpt", signedIn = false, email = null, actions = ChatGptActions.None) }
    }

    /** The Google Play build: a ChatGPT provider saved before keeps working, with a note that new ones aren't offered. */
    @Test
    fun chatGptNotOffered() = snap("settings-chatgpt-not-offered", heightDp = 500) {
        OnScreen { ChatGptAccountSection("chatgpt", signedIn = true, email = "maya.okafor@fastmail.com", actions = ChatGptActions({ _, _ -> null }, { _, _ -> }, {}, planOffered = false)) }
    }

    /** Signed out in the Play build (a restored backup, after Sign out): no Continue with ChatGPT, only the pointer to an API key. */
    @Test
    fun chatGptNotOfferedSignedOut() = snap("settings-chatgpt-not-offered-signed-out", heightDp = 400) {
        OnScreen { ChatGptAccountSection("chatgpt", signedIn = false, email = null, actions = ChatGptActions({ _, _ -> null }, { _, _ -> }, {}, planOffered = false)) }
    }

    // ---- Every sheet and state not reached above

    /** A date that renders the same on every run (2026-10-20 12:40 UTC). */
    private val FIXED = 1_792_500_000_000L

    /** Certificates for the sheets, which show the expiry as a date: one far ahead, one past. */
    private val corpRoot = certificate.copy(notAfter = 2_028_000_000_000L)
    private val sheetNetwork = NetworkDefaults(
        proxy = network.proxy,
        certificates = listOf(
            corpRoot,
            certificate.copy(id = "lab", subject = "homelab.internal", allProviders = true, sha256 = "9C:41:0E:7A:B2:68:D3:15:F0:4A:27:E9:5B:C8:13:6D:A0:F7:32:8E:41:D9:06:BB:7C:54:E2:19:A8:3F:60:D1", notAfter = 1_760_000_000_000L),
        ),
    )

    private fun networkPage(state: NetworkUiState) = @androidx.compose.runtime.Composable {
        NetworkSettings(state, onBack = {}, onImport = {}, onDismissMessage = {}, onSetProxy = { _, _, _ -> }, onSetTrustedByAll = { _, _ -> }, onRemove = {})
    }

    private val sheetNetworkState = NetworkUiState(
        defaults = sheetNetwork,
        saved = SavedNetworkSecrets(proxies = mapOf(SavedNetworkSecrets.DEFAULT_SCOPE to setOf(network.proxy!!.address))),
        usedBy = mapOf("corp-root" to listOf("OpenRouter", "Ollama on the desktop")),
    )

    @Test fun networkProxySheet() = snapAfter("settings-network-proxy-sheet", listOf(Step.Tap("proxy.northwind.lan:3128")), heightDp = 1000, content = networkPage(sheetNetworkState))
    @Test fun networkProxySheetNone() = snapAfter("settings-network-proxy-sheet-none", listOf(Step.Tap("No proxy")), heightDp = 600, content = networkPage(NetworkUiState()))
    @Test fun networkCertificate() = snapAfter("settings-network-certificate-sheet", listOf(Step.Tap("Northwind Corp Root CA 2024")), heightDp = 1000, content = networkPage(sheetNetworkState))
    @Test fun networkCertificateAll() = snapAfter("settings-network-certificate-sheet-all-providers", listOf(Step.Tap("homelab.internal")), heightDp = 900, content = networkPage(sheetNetworkState))

    @Test
    fun networkCertificateConfirmAll() = snapAfter(
        "settings-network-certificate-confirm-all",
        listOf(Step.Tap("Northwind Corp Root CA 2024"), Step.Tap("Trust for every provider")),
        heightDp = 900, content = networkPage(sheetNetworkState),
    )

    @Test
    fun networkCertificateRemove() = snapAfter(
        "settings-network-certificate-confirm-remove",
        listOf(Step.Tap("Northwind Corp Root CA 2024"), Step.Tap("Remove certificate")),
        heightDp = 900, content = networkPage(sheetNetworkState),
    )

    // Backup: the password sheet and each step of the restore sheet.

    private val backupFile = "dev.locus.feature.settings.BackupSettingsKt"

    @Test
    fun backupPassword() = snap("settings-backup-password-sheet", heightDp = 800) {
        PrivateComposable(backupFile, "NewPasswordSheet", false, androidx.compose.runtime.remember { BackupPasswordFields() }, {}, { _: String -> }, null)
    }

    @Test
    fun backupPasswordShort() = snapAfter("settings-backup-password-sheet-short", listOf(Step.Type("basil")), heightDp = 800) {
        PrivateComposable(backupFile, "NewPasswordSheet", true, androidx.compose.runtime.remember { BackupPasswordFields() }, {}, { _: String -> }, null)
    }

    @Test
    fun backupPasswordMismatch() = snapAfter(
        "settings-backup-password-sheet-mismatch",
        listOf(Step.Type("tram twenty eight lisbon"), Step.Type("tram twenty eight lisboa", index = 1)),
        heightDp = 800,
    ) {
        PrivateComposable(backupFile, "NewPasswordSheet", true, androidx.compose.runtime.remember { BackupPasswordFields() }, {}, { _: String -> }, null)
    }

    private val backupUri = android.net.Uri.parse("content://com.android.providers.downloads.documents/document/msf%3A1000004521")

    private fun restore(step: RestoreStep, runActive: Boolean = false) = @androidx.compose.runtime.Composable {
        PrivateComposable(backupFile, "RestoreSheet", step, runActive, androidx.compose.runtime.remember { BackupPasswordFields() }, { _: String -> }, {}, {}, {}, { _: Boolean -> })
    }

    private val manifest = dev.locus.core.backup.BackupManifest(
        appVersion = "0.1.4", appVersionCode = 104, schemaVersion = 17, createdAt = FIXED,
        sections = listOf(
            dev.locus.core.backup.BackupSection(dev.locus.core.backup.BackupArchive.DATABASE, 1, 48_300_000),
            dev.locus.core.backup.BackupSection(dev.locus.core.backup.BackupArchive.SETTINGS, 1, 18_400),
            dev.locus.core.backup.BackupSection(dev.locus.core.backup.BackupArchive.AGENT_HOME, 214, 3_120_000),
            dev.locus.core.backup.BackupSection(dev.locus.core.backup.BackupArchive.WORKSPACE, 1_806, 1_240_000_000),
            dev.locus.core.backup.BackupSection(dev.locus.core.backup.BackupArchive.VAULT, 7, 6_200),
        ),
        contentVersion = 2, projects = 3,
    )

    @Test fun restorePassword() = snap("settings-restore-password", heightDp = 600, content = restore(RestoreStep.Password(backupUri)))
    @Test fun restoreWrongPassword() = snap("settings-restore-wrong-password", heightDp = 600, content = restore(RestoreStep.Password(backupUri, UiText.Res(R.string.settings_backup_error_wrong_password))))
    @Test fun restoreNotABackup() = snap("settings-restore-not-a-backup", heightDp = 500, content = restore(RestoreStep.Password(backupUri, UiText.Res(R.string.settings_backup_error_not_a_backup), unreadable = true)))
    @Test fun restoreVerifying() = snap("settings-restore-verifying", heightDp = 500, content = restore(RestoreStep.Verifying(BackupProgress(UiText.Res(R.string.settings_backup_progress_checking), 402_000_000, 1_291_700_000))))
    @Test fun restorePreview() = snap("settings-restore-preview", heightDp = 1100, content = restore(RestoreStep.Preview(manifest)))
    @Test fun restorePreviewRunActive() = snap("settings-restore-preview-run-active", heightDp = 1200, content = restore(RestoreStep.Preview(manifest.copy(sections = manifest.sections.take(3))), runActive = true))

    // What the backup allows without asking: a few kinds, all of them with the switch on, and what this version can't restore.

    private val somePermissions = restore(
        RestoreStep.Preview(manifest.copy(permissions = BackupPermissions(mapOf(PermissionKind.TOOLS to 4, PermissionKind.APPROVALS to 12, PermissionKind.TASKS to 1)))),
    )
    private val allPermissions = restore(
        RestoreStep.Preview(manifest.copy(sections = manifest.sections.dropLast(1), permissions = BackupPermissions(PermissionKind.entries.associateWith { it.ordinal + 1 }, unknown = true), proxySignInsLeftOut = true), withPermissions = true),
    )

    @Test fun restorePreviewPermissions() = snap("settings-restore-preview-permissions", heightDp = 1500, content = somePermissions)
    @Test fun restorePreviewPermissionsAll() = snap("settings-restore-preview-permissions-all", heightDp = 2600, content = allPermissions)

    /** The card alone, which at 200% is below the sheet's fold. */
    @Test
    fun restorePermissionsCard() = snap("settings-restore-permissions-card", heightDp = 2800, variants = listOf(Variant.Font200)) {
        OnScreen { BackupPermissionsCard(BackupPermissions(mapOf(PermissionKind.TOOLS to 4, PermissionKind.LOCAL_CONNECTORS to 2, PermissionKind.PROXY to 1, PermissionKind.CERTIFICATES to 1), unknown = true), on = false, onChange = {}) }
    }

    @Test
    @Config(qualifiers = "+ar")
    fun restorePreviewPermissionsArabic() = snap("settings-restore-preview-permissions-arabic", heightDp = 2600, content = allPermissions)

    @Test
    @Config(qualifiers = "+ar")
    fun networkPasswordNeededArabic() = snapAfter(
        "settings-network-password-needed-arabic", listOf(Step.Tap("يلزم إدخال كلمة المرور مجددًا لهذا العنوان")), heightDp = 1100, content = networkPage(NetworkUiState(defaults = network)),
    )

    @Test
    fun restorePreviewSettingsUnreadable() = snap(
        "settings-restore-preview-settings-unreadable", heightDp = 1200,
        content = restore(RestoreStep.Preview(manifest.copy(permissions = BackupPermissions(settingsUnreadable = true)))),
    )

    /** The unlock before a backup didn't work: under the row it was asked from. */
    @Test
    fun backupUnlockFailed() = snap("settings-backup-unlock-failed", heightDp = 1000) {
        BackupSettings(
            BackupUiState(), onBack = {}, onIncludeWorkspace = {}, onIncludeVault = {}, onBackUp = {}, onCancelBackup = {}, onDismissResult = {}, onRestore = {},
            autoBackup = AutoBackupUiState(),
            unlockProblem = BackupUnlockProblem(BackupUnlockPlace.Manual, dev.locus.core.ui.lockMessage(dev.locus.core.model.DeviceAuthOutcome.LOCKOUT)!!),
        )
    }

    @Test
    fun restorePreviewNoSpace() = snap(
        "settings-restore-preview-no-space", heightDp = 1200,
        content = restore(
            RestoreStep.Preview(
                manifest,
                UiText.Res(R.string.settings_backup_error_no_space),
                noSpace = SpaceNeeded(neededBytes = 1_420_000_000, freeBytes = 610_000_000),
            ),
        ),
    )

    @Test fun restoring() = snap("settings-restoring", heightDp = 400, content = restore(RestoreStep.Restoring))

    // A provider's network: adding a header, with what the name check says.

    private fun addHeader(name: String, steps: List<Step>) = snapAfter(name, steps, heightDp = 600) {
        PrivateComposable("dev.locus.feature.settings.ProviderNetworkEditorKt", "AddHeaderSheet", setOf("http-referer", "x-title"), { _: String, _: String -> }, {})
    }

    @Test fun addHeaderEmpty() = addHeader("settings-add-header-sheet", emptyList())
    @Test fun addHeaderFilled() = addHeader("settings-add-header-sheet-filled", listOf(Step.Type("X-Org-Id"), Step.Type("org-northwind-prod", index = 1)))
    @Test fun addHeaderCredential() = addHeader("settings-add-header-sheet-credential", listOf(Step.Type("Authorization")))
    @Test fun addHeaderForbidden() = addHeader("settings-add-header-sheet-forbidden", listOf(Step.Type("Host")))
    @Test fun addHeaderDuplicate() = addHeader("settings-add-header-sheet-duplicate", listOf(Step.Type("X-Title")))

    // Integrations: the key sheet with and without a saved key, its MCP card, removing a key, Telegram.

    @Test fun integrationKey() = snapAfter("settings-integration-key-sheet", listOf(Step.Tap("Tavily")), heightDp = 1000) { SettingsScreenHost(populated, SettingsDestination.Integrations) }
    @Test fun integrationKeySaved() = snapAfter("settings-integration-key-sheet-saved", listOf(Step.Tap("Brave Search")), heightDp = 1000) { SettingsScreenHost(populated, SettingsDestination.Integrations) }
    @Test fun integrationKeyMcp() = snapAfter("settings-integration-key-sheet-mcp", listOf(Step.Tap("GitHub")), heightDp = 1200) { SettingsScreenHost(populated, SettingsDestination.Integrations) }

    @Test
    fun integrationKeyRemove() = snapAfter("settings-integration-key-remove", listOf(Step.Tap("Brave Search"), Step.Tap("Remove key")), heightDp = 1000) {
        SettingsScreenHost(populated, SettingsDestination.Integrations)
    }

    @Test fun telegram() = snapAfter("settings-telegram-sheet", listOf(Step.Tap("Telegram")), heightDp = 1200) { SettingsScreenHost(populated, SettingsDestination.Integrations) }

    // Helper model & extras: the helper sheet.

    @Test fun helperSheet() = snapAfter("settings-helper-sheet", listOf(Step.Tap("Helper model")), heightDp = 1200) { SettingsScreenHost(populated, SettingsDestination.Extras) }
    @Test fun helperSheetSame() = snapAfter("settings-helper-sheet-same-as-chat", listOf(Step.Tap("Helper model")), heightDp = 1000) { SettingsScreenHost(fresh.copy(providers = populated.providers, helperAutomatic = false), SettingsDestination.Extras) }

    /** The default: Automatic, a cheaper model of each chat's provider. */
    @Test fun helperSheetAutomatic() = snapAfter("settings-helper-sheet-automatic", listOf(Step.Tap("Helper model")), heightDp = 1100) { SettingsScreenHost(fresh.copy(providers = populated.providers), SettingsDestination.Extras) }
    @Test fun helperPromptFromPage() = snapAfter("settings-extras-prompt-sheet", listOf(Step.Tap("Chat title")), heightDp = 1800) { SettingsScreenHost(populated, SettingsDestination.Extras) }

    // Models: adding a provider, editing one (API key, ChatGPT sign-in).

    @Test fun modelsAdd() = snapAfter("settings-models-add-provider", listOf(Step.Tap("Add a model provider")), heightDp = 1200) { SettingsScreenHost(populated, SettingsDestination.Models) }
    @Test fun modelsEditAnthropic() = snapAfter("settings-models-edit-provider", listOf(Step.Tap("Anthropic")), heightDp = 1600) { SettingsScreenHost(populated, SettingsDestination.Models) }
    /** Fast mode on a model that has it, and on one that hasn't. */
    @Test fun modelsFastMode() = snapAfter("settings-models-fast", listOf(Step.Tap("Anthropic")), heightDp = 1900, variants = fieldVariants) {
        val row = populated.providers.first()
        SettingsScreenHost(populated.copy(providers = listOf(row.copy(config = row.config.copy(model = "claude-opus-5-5", fast = true))) + populated.providers.drop(1)), SettingsDestination.Models)
    }
    @Test fun modelsNoFastMode() = snapAfter("settings-models-fast-none", listOf(Step.Tap("Anthropic")), heightDp = 1900, variants = listOf(Variant.Light360)) { SettingsScreenHost(populated, SettingsDestination.Models) }
    @Test fun modelsLongestReplyTooSmall() = snapAfter(
        "settings-models-longest-reply-small", listOf(Step.Tap("OpenRouter"), Step.Type("500", index = 6)), heightDp = 1800, variants = listOf(Variant.Light360),
    ) { SettingsScreenHost(populated, SettingsDestination.Models) }

    @Test fun modelsEditOpenRouter() = snapAfter("settings-models-edit-openrouter", listOf(Step.Tap("OpenRouter")), heightDp = 1800, variants = fieldVariants) { SettingsScreenHost(populated, SettingsDestination.Models) }

    /** An address on another server than the provider's, plain http on the internet: the note, and Load models. */
    @Test fun modelsEditAddress() = snapAfter(
        "settings-models-edit-address", listOf(Step.Tap("OpenRouter"), Step.Type("http://models.example.com/v1", index = 1)), heightDp = 1800, variants = fieldVariants,
    ) { SettingsScreenHost(populated, SettingsDestination.Models) }

    /** Remove on a provider with no key says nothing about a key (#553). */
    @Test fun modelsRemoveKeyless() = snapAfter("settings-models-remove-keyless", listOf(Step.Tap("Ollama on the desktop"), Step.Tap("Remove provider")), heightDp = 1600) {
        SettingsScreenHost(populated, SettingsDestination.Models)
    }

    /** Remove on the only provider says chats stay but can't be answered until another is added (#553). */
    @Test fun modelsRemoveLast() = snapAfter("settings-models-remove-last", listOf(Step.Tap("Anthropic"), Step.Tap("Remove provider")), heightDp = 1600) {
        SettingsScreenHost(populated.copy(providers = populated.providers.take(1)), SettingsDestination.Models)
    }

    @Test fun modelsEditChatGpt() = snapAfter("settings-models-edit-chatgpt", listOf(Step.Tap("ChatGPT")), heightDp = 1400) { SettingsScreenHost(populated, SettingsDestination.Models) }

    // SSH machines: adding and editing one.

    @Test fun sshAdd() = snapAfter("settings-ssh-add", listOf(Step.Tap("Add a machine")), heightDp = 1100) { SettingsScreenHost(populated, SettingsDestination.Ssh) }
    /** A machine from a backup whose login is this phone's: its host key is checked before the login is used. */
    private val sshUnconfirmed get() = populated.copy(sshHosts = populated.sshHosts.map { it.copy(fingerprint = "") })

    @Test fun sshKeyUnconfirmed() = snap("settings-ssh-key-unconfirmed") { SettingsScreenHost(sshUnconfirmed, SettingsDestination.Ssh) }
    @Test
    @Config(qualifiers = "+ar")
    fun sshKeyUnconfirmedArabic() = snap("settings-ssh-key-unconfirmed-arabic") { SettingsScreenHost(sshUnconfirmed, SettingsDestination.Ssh) }
    @Test fun sshKeyUnconfirmedEdit() = snapAfter("settings-ssh-key-unconfirmed-edit", listOf(Step.Tap("homelab")), heightDp = 1100) { SettingsScreenHost(sshUnconfirmed, SettingsDestination.Ssh) }
    @Test fun sshEdit() = snapAfter("settings-ssh-edit", listOf(Step.Tap("homelab")), heightDp = 1100) { SettingsScreenHost(populated, SettingsDestination.Ssh) }

    // ChatGPT sign-in: waiting for the browser, a failed sign-in, the first-sign-in note, signing out.

    private fun chatGpt(name: String, steps: List<Step>, signedIn: Boolean, actions: ChatGptActions, height: Int = 500) = snapAfter(name, steps, heightDp = height) {
        OnScreen { ChatGptAccountSection("chatgpt", signedIn = signedIn, email = if (signedIn) "maya.okafor@fastmail.com" else null, actions = actions) }
    }

    private val waiting = ChatGptActions({ _, _ -> kotlinx.coroutines.Job() }, { _, _ -> }, {})

    @Test fun chatGptWaiting() = chatGpt("settings-chatgpt-signing-in", listOf(Step.Tap("Continue with ChatGPT")), signedIn = false, actions = waiting)

    @Test
    fun chatGptFailed() = chatGpt(
        "settings-chatgpt-sign-in-failed", listOf(Step.Tap("Continue with ChatGPT")), signedIn = false,
        actions = ChatGptActions({ _, done -> done(Result.failure(dev.locus.core.agent.auth.ChatGptAuthException("Couldn't reach OpenAI's sign-in service. Check the connection and try again."))); null }, { _, _ -> }, {}),
    )

    @Test
    fun chatGptWelcome() = chatGpt(
        "settings-chatgpt-welcome", listOf(Step.Tap("Continue with ChatGPT")), signedIn = false, height = 700,
        actions = ChatGptActions({ _, done -> done(Result.success(true)); null }, { _, _ -> }, {}),
    )

    @Test fun chatGptSignOut() = chatGpt("settings-chatgpt-sign-out-confirm", listOf(Step.Tap("Sign out")), signedIn = true, actions = ChatGptActions.None, height = 700)

    @Test
    fun chatGptSignOutUnconfirmed() = chatGpt(
        "settings-chatgpt-sign-out-unconfirmed", listOf(Step.Tap("Sign out"), Step.Tap("Sign out", index = 1)), signedIn = true,
        actions = ChatGptActions({ _, _ -> null }, { _, done -> done(false) }, {}),
    )

    // Diagnostics: an entry opened, and Clear's confirmation.

    @Test fun diagnosticsExpanded() = snapAfter("settings-diagnostics-expanded", listOf(Step.Tap("Crash in ChatViewModel")), heightDp = 1600) { DiagnosticsSettings(diagnostics, onBack = {}, onShare = {}, onClear = {}) }
    @Test fun diagnosticsClear() = snapAfter("settings-diagnostics-clear-confirm", listOf(Step.Tap("Clear")), heightDp = 2400) { DiagnosticsSettings(diagnostics, onBack = {}, onShare = {}, onClear = {}) }

    // Voice: interrupt by speaking off, and each kind of recognizer the phone can have.

    @Test
    fun voiceOnDevice() {
        org.robolectric.shadows.ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
        snap("settings-voice-on-device", heightDp = 1500) { VoiceSettingsPage(VoiceSettings(listenInAppLanguage = true), onBack = {}, onChange = {}) }
    }

    @Test
    fun voiceSystemRecognizer() {
        org.robolectric.shadows.ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(false)
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val service = android.content.ComponentName("com.google.android.tts", "com.google.android.apps.speech.tts.googletts.service.GoogleTTSRecognitionService")
        val pm = org.robolectric.Shadows.shadowOf(context.packageManager)
        pm.addServiceIfNotPresent(service)
        pm.addIntentFilterForService(service, android.content.IntentFilter(android.speech.RecognitionService.SERVICE_INTERFACE))
        snap("settings-voice-system-recognizer", heightDp = 1800) {
            VoiceSettingsPage(VoiceSettings(speechRate = 0.8f, interruptByVoice = false, spokenStatus = false), onBack = {}, onChange = {})
        }
    }

    /** An app chosen to listen, and one that is gone. */
    @Test
    fun voiceApp() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val pm = org.robolectric.Shadows.shadowOf(context.packageManager)
        fun app(name: String, label: String) = android.content.pm.ServiceInfo().apply {
            packageName = name
            this.name = "$name.Listener"
            exported = true
            applicationInfo = android.content.pm.ApplicationInfo().apply { packageName = name; nonLocalizedLabel = label }
        }
        listOf(app("com.example.dictation", "Offline dictation"), app("com.example.speech", "Speech Services")).forEach {
            pm.installPackage(android.content.pm.PackageInfo().apply { packageName = it.packageName; applicationInfo = it.applicationInfo })
            pm.addOrUpdateService(it)
            pm.addIntentFilterForService(android.content.ComponentName(it.packageName, it.name), android.content.IntentFilter(android.speech.RecognitionService.SERVICE_INTERFACE))
        }
        snap("settings-voice-app", heightDp = 2600) { VoiceSettingsPage(VoiceSettings(recognizer = "com.example.dictation/.Listener"), onBack = {}, onChange = {}) }
        snap("settings-voice-app-gone", heightDp = 2600) { VoiceSettingsPage(VoiceSettings(recognizer = "com.example.gone/.Listener"), onBack = {}, onChange = {}) }
    }

    @Test
    fun voiceNoRecognizer() {
        org.robolectric.shadows.ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(false)
        snap("settings-voice-no-recognizer", heightDp = 1000) {
            VoiceSettingsPage(VoiceSettings(autoListen = false, interruptByVoice = false), onBack = {}, onChange = {})
        }
    }

    // The user's own voice (docs/design/voice-mode.md, "Your own voice"): set up, nothing to choose from, playing, refused.

    private val speechProviders = listOf(
        dev.locus.core.model.ProviderConfig("s", "Speech at home", dev.locus.core.model.ApiFormat.OPENAI_CHAT, "http://192.168.1.10:8880/v1", "kokoro", requiresKey = false),
        dev.locus.core.model.ProviderConfig("r", "OpenRouter", dev.locus.core.model.ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "x"),
    )
    private val ownVoice = dev.locus.core.model.OwnVoice(on = true, providerId = "s", model = "kokoro", voice = "af_bella")

    private fun snapOwnVoice(name: String, own: dev.locus.core.model.OwnVoice = ownVoice, ui: OwnVoiceUi) = snap(name, heightDp = 3000) {
        VoiceSettingsPage(VoiceSettings(own = own), onBack = {}, onChange = {}, own = ui)
    }

    @Test fun ownVoicePlayed() = snapOwnVoice("settings-voice-own", ui = OwnVoiceUi(speechProviders, VoiceSample.Played))
    @Test fun ownVoicePlaying() = snapOwnVoice("settings-voice-own-playing", ui = OwnVoiceUi(speechProviders, VoiceSample.Playing))
    @Test fun ownVoiceEmpty() = snapOwnVoice("settings-voice-own-empty", dev.locus.core.model.OwnVoice(on = true), OwnVoiceUi())
    @Test fun ownVoiceFailed() = snapOwnVoice(
        "settings-voice-own-failed",
        ui = OwnVoiceUi(speechProviders, VoiceSample.Failed(dev.locus.core.llm.SpeechProblem.REFUSED, "Speech at home: voice af_bela not found")),
    )

    // Import chats from ChatGPT or Claude (docs/design/import-chats.md): the page's entry and outcome, then each step of the sheet.

    private fun backupWithImport(importState: ImportChatsUiState) = @androidx.compose.runtime.Composable {
        BackupSettings(
            BackupUiState(estimate = BackupEstimate(48_300_000, 0)), onBack = {}, onIncludeWorkspace = {}, onIncludeVault = {}, onBackUp = {},
            onCancelBackup = {}, onDismissResult = {}, onRestore = {}, importState = importState,
        )
    }

    @Test fun importEntry() = snap("settings-backup-import", heightDp = 1300, content = backupWithImport(ImportChatsUiState()))

    @Test fun importDone() = snap(
        "settings-backup-import-done", heightDp = 1300,
        content = backupWithImport(ImportChatsUiState(outcome = ImportOutcome(dev.locus.core.data.chatimport.ImportResult(1_281, 3, 0), cancelled = false))),
    )

    @Test fun importCancelled() = snap(
        "settings-backup-import-cancelled", heightDp = 1300,
        content = backupWithImport(ImportChatsUiState(outcome = ImportOutcome(dev.locus.core.data.chatimport.ImportResult(412, 0, 0), cancelled = true))),
    )

    /** The import's own page, from onboarding's Done step and Home's card (#324): how to get the export, then the import. */
    @Test fun importPage() = snap("settings-import-page", heightDp = 1400) { ImportChatsPage(ImportChatsUiState(), onBack = {}, onImport = {}) }

    private fun importSheet(step: ImportStep) = @androidx.compose.runtime.Composable {
        ImportChatsSheet(step, onChoose = {}, onImport = {}, onCancel = {}, onClose = {}, onChooseAnother = {})
    }

    private val importScan: dev.locus.core.data.chatimport.ImportScan = run {
        val zone = java.time.ZoneOffset.UTC
        val chats = (0 until 1_284).map { i ->
            val at = java.time.LocalDate.of(2019 + i % 8, 1 + i % 12, 1 + i % 27).atStartOfDay(zone).toInstant().toEpochMilli()
            dev.locus.core.data.chatimport.ScanChat("imported-chatgpt-$i", dev.locus.core.model.ChatImportSource.CHATGPT, at, at, notImported = if (i % 30 == 0) 1 else 0, unknownParts = 0)
        } + (0 until 37).map { i ->
            val at = java.time.LocalDate.of(2025, 1 + i % 12, 3).atStartOfDay(zone).toInstant().toEpochMilli()
            dev.locus.core.data.chatimport.ScanChat("imported-claude-$i", dev.locus.core.model.ChatImportSource.CLAUDE, at, at, notImported = 0, unknownParts = 0)
        }
        dev.locus.core.data.chatimport.ImportScan(chats, unreadable = 3, empty = 2, truncated = false, existing = mapOf("imported-chatgpt-5" to Long.MAX_VALUE, "imported-chatgpt-6" to Long.MAX_VALUE))
    }

    private fun preview(years: Set<Int>?): ImportStep.Preview {
        val utc = java.time.ZoneOffset.UTC
        val plan = if (years == null) importScan.plan() else importScan.plan { ImportSummary.yearOf(it.createdAt, utc) in years }
        return ImportStep.Preview(importScan, ImportSummary.of(importScan, utc), years, plan)
    }

    @Test fun importReading() = snap("settings-import-reading", heightDp = 600, content = importSheet(ImportStep.Reading(dev.locus.core.data.chatimport.ImportProgress(48_000_000, 212_000_000, 312))))

    @Test fun importPreview() = snap("settings-import-preview", heightDp = 1100, content = importSheet(preview(null)))

    @Test fun importPreviewYears() = snap("settings-import-preview-years", heightDp = 1200, content = importSheet(preview(setOf(2024, 2025, 2026))))

    @Test fun importNothingNew() = snap(
        "settings-import-nothing-new", heightDp = 900,
        content = importSheet(
            dev.locus.core.data.chatimport.ImportScan(importScan.chats.take(4), 0, 0, truncated = true, existing = importScan.chats.take(4).associate { it.id to Long.MAX_VALUE }).let { scan ->
                ImportStep.Preview(scan, ImportSummary.of(scan, java.time.ZoneOffset.UTC), null, scan.plan())
            },
        ),
    )

    @Test fun importNotAnExport() = snap("settings-import-not-export", heightDp = 600, content = importSheet(ImportStep.Failed(dev.locus.core.data.chatimport.ExportProblem.NotAnExport)))

    @Test fun importNoChats() = snap("settings-import-no-chats", heightDp = 600, content = importSheet(ImportStep.Failed(dev.locus.core.data.chatimport.ExportProblem.NoConversations)))

    @Test fun importImporting() = snap("settings-import-importing", heightDp = 600, content = importSheet(ImportStep.Importing(dev.locus.core.data.chatimport.ImportProgress(98_000_000, 212_000_000, 412), 1_282)))
}


/** SettingsScreen opened on [page] with no-op callbacks. */
@androidx.compose.runtime.Composable
private fun SettingsScreenHost(state: SettingsUiState, page: SettingsDestination?, pickerModels: PickerModelsState = PickerModelsState()) = SettingsScreen(
    state = state,
    pickerModels = pickerModels,
    onBack = {},
    initialPage = page,
    onOpenConnectors = {},
    onSaveProvider = { _, _, _, _, _ -> },
    onDeleteProvider = {},
    onSetDefault = {},
    onSetPolicy = { _, _ -> },
    onSaveInstructions = {},
    onProbe = { _, _, _ -> },
    onSaveSsh = { _, _, _, _, _ -> },
    onDeleteSsh = {},
    onModelAction = { _, _ -> },
    onSetIntegrationKey = { _, _, _ -> },
)
