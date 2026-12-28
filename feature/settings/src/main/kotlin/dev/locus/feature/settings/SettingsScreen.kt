package dev.locus.feature.settings

import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.locus.core.designsystem.PageMotion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.agent.integrations.Integration
import dev.locus.core.data.network.NetworkSecretEdits
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.HelperPrompt
import dev.locus.core.model.SettingsDestination
import dev.locus.core.model.SshHost
import dev.locus.core.model.ToolPolicy
import dev.locus.core.ui.TelegramActions

/**
 * Settings: a hub of grouped rows, each opening a focused sub-screen. Sub-navigation lives here
 * (not in the app's back stack) so system back returns to the hub before leaving Settings, unless a
 * "Settings → X" link opened the page directly (`initialPage`): then back returns to the link's screen.
 */
@Composable
fun SettingsRoute(
    onBack: () -> Unit,
    /** The page to open on, from a "Settings → X" link; null opens the hub. Back from it calls [onBack]. */
    initialPage: SettingsDestination? = null,
    onOpenConnectors: () -> Unit,
    /** Opens Library → Connectors on an MCP template (by id), for "Use the official MCP server". */
    onUseMcpTemplate: (String) -> Unit = {},
    onOpenAgentSetup: () -> Unit = {},
    onRunSetup: () -> Unit = {},
    /** Opens the Linux health screen (Self-test and Storage link to it). */
    onOpenLinux: () -> Unit = {},
    /** Opens the On-device models screen (its own route). */
    onOpenOnDeviceModels: () -> Unit = {},
    /** Opens Activity, the log of every action (About links to it). */
    onOpenActivity: () -> Unit = {},
    /** Opens Coding agents (the privacy map links to it). */
    onOpenAgents: () -> Unit = {},
    /** Opens Library → Memory's "Suggest memories from imported chats" (from an import's outcome). */
    onSuggestMemories: () -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel(),
    /** Settings → Models → a provider → Test connection. */
    connectionTestModel: ConnectionTestViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val feedback = dev.locus.core.designsystem.Locus.feedback
    val resources = androidx.compose.ui.platform.LocalResources.current
    androidx.compose.runtime.LaunchedEffect(viewModel) {
        viewModel.providerChecks.collect { (name, check) ->
            feedback.show(check.message(resources, name), check.tone)
        }
    }
    androidx.compose.runtime.LaunchedEffect(viewModel) {
        viewModel.failedRemovals.collect { feedback.show(it.asString(resources), dev.locus.core.designsystem.Tone.Critical) }
    }
    val requestedDraft by viewModel.requestedDraft.collectAsStateWithLifecycle()
    val pickerModels by viewModel.pickerModels.collectAsStateWithLifecycle()
    val connectionTests by connectionTestModel.state.collectAsStateWithLifecycle()
    SettingsScreen(
        state = state,
        pickerModels = pickerModels,
        pickerActions = viewModel.pickerActions,
        connectionTests = connectionTests,
        connectionTestActions = connectionTestModel.actions,
        openDraft = requestedDraft,
        onDraftOpened = viewModel::draftOpened,
        onApproveDraft = { approval, done -> viewModel.approveDraft(approval, done) },
        onDiscardDraft = { viewModel.discardDraft(it) },
        initialPage = initialPage,
        onBack = onBack,
        onOpenConnectors = onOpenConnectors,
        onUseMcpTemplate = onUseMcpTemplate,
        onSetUseMcp = viewModel::setUseMcp,
        onCheckMcp = { viewModel.checkMcpServers() },
        onOpenAgentSetup = onOpenAgentSetup,
        onRunSetup = onRunSetup,
        onOpenLinux = onOpenLinux,
        onOpenActivity = onOpenActivity,
        onOpenAgents = onOpenAgents,
        onSuggestMemories = onSuggestMemories,
        // Saved, then checked with no paid request; how it went shows once the provider answers (#553).
        onSaveProvider = { config, key, network, backups, done -> viewModel.saveProvider(config, key, network, backups, check = true, onDone = done) },
        onSetFallbacks = { viewModel.setFallbackModels(it) },
        onSwitchRetiring = { viewModel.switchRetiredModel(it) },
        onDeleteProvider = viewModel::deleteProvider,
        onUseModelEffort = { viewModel.useModelDefaultEffort(it) },
        onKeepEffort = { viewModel.keepProviderEffort(it) },
        onSetDefault = viewModel::setDefault,
        onSetPolicy = viewModel::setPolicy,
        onSaveInstructions = viewModel::saveInstructions,
        onSetTaskBudget = { viewModel.setTaskBudget(it) },
        onSetReflect = { viewModel.setReflectAfterTasks(it) },
        onSetHelperReports = { viewModel.setSubagentReportsContinue(it) },
        onSetColdClearing = { viewModel.setClearColdToolResults(it) },
        onSetMemoryApproval = { viewModel.setMemoryApproval(it) },
        onSetAiDisclosure = { viewModel.setAiDisclosure(it) },
        onSetHelperTimeout = { viewModel.setHelperTimeoutMinutes(it) },
        onSetScheduledSteps = { viewModel.setScheduledMaxSteps(it) },
        onSetAgentAway = { viewModel.setAgentAwayHours(it) },
        onSetHelper = viewModel::setHelperModel,
        onSetAutoTitle = { viewModel.setAutoTitle(it) },
        onSetModelCatalog = { viewModel.setModelCatalog(it) },
        onSetSuggest = { viewModel.setSuggestFollowUps(it) },
        onSetPrompt = { prompt, text -> viewModel.setHelperPrompt(prompt, text) },
        onSetReviewerMode = { viewModel.setReviewerMode(it) },
        onSetReviewerOutward = { viewModel.setReviewerApprovesOutward(it) },
        onRevokeRemembered = { viewModel.revokeRemembered(it) },
        onRestoreRemembered = { viewModel.restoreRemembered(it) },
        onProbe = viewModel::probeFingerprint,
        onSaveSsh = viewModel::saveSshHost,
        onDeleteSsh = viewModel::deleteSshHost,
        onSetIntegrationKey = viewModel::setIntegrationKey,
        onListModels = viewModel::listModels,
        chatGpt = ChatGptActions(viewModel::signInChatGpt, viewModel::signOutChatGpt, { viewModel.discardChatGpt(it) }, planOffered = viewModel.store.chatGptPlanOffered),
        privacyUrl = viewModel.store.privacyUrl,
        telegram = viewModel.telegramActions,
        email = viewModel.emailActions,
        reachMe = viewModel.reachMeActions,
        onOpenOnDeviceModels = onOpenOnDeviceModels,
        onModelAction = { id, action ->
            when (action) {
                "download" -> viewModel.downloadModel(id)
                "cancel" -> viewModel.cancelModel(id)
                "anynetwork" -> viewModel.downloadModelOverAnyNetwork(id)
                "unload" -> viewModel.unloadModel()
                "benchmark" -> viewModel.benchmarkModel(id)
                "delete" -> viewModel.deleteModel(id)
            }
        },
    )
}

/** The pages inside Settings. Every [SettingsDestination] is one of them, by the same name. */
internal enum class SettingsPage { Hub, Models, Extras, Agent, Permissions, Integrations, Ssh, Logins, Network, Battery, Voice, Automation, Phone, Backup, ImportChats, About, Privacy, Diagnostics, SelfTest, Storage, Appearance }

/**
 * The page a link to [destination] opens; the hub for none. On-device models is a screen of its own
 * (the app routes links to it there), so a Settings route that names it opens Models, its parent.
 */
internal fun settingsPageFor(destination: SettingsDestination?): SettingsPage = when (destination) {
    null -> SettingsPage.Hub
    SettingsDestination.OnDeviceModels -> SettingsPage.Models
    else -> SettingsPage.entries.firstOrNull { it.name == destination.name } ?: SettingsPage.Hub
}

/**
 * Where back goes from [page] when Settings opened on [start]: null leaves Settings. A page a link
 * opened goes back to the link's screen, not to a hub the user never saw; Diagnostics and the privacy
 * map go back to About, and Self-test and Storage to Diagnostics, where they're opened from. Used when
 * [SettingsTrail] has nothing before the page.
 */
internal fun settingsBack(page: SettingsPage, start: SettingsPage): SettingsPage? = when {
    page == SettingsPage.Hub || page == start -> null
    page == SettingsPage.Diagnostics || page == SettingsPage.Privacy -> SettingsPage.About
    page == SettingsPage.SelfTest || page == SettingsPage.Storage -> SettingsPage.Diagnostics
    page == SettingsPage.ImportChats -> SettingsPage.Backup
    else -> SettingsPage.Hub
}

/**
 * The pages opened inside Settings, oldest first, so back returns to the page a row was tapped on (the
 * privacy map's rows open other pages, and back from them comes back to the map).
 */
internal object SettingsTrail {
    /** [trail] with [page] opened. A page already on it cuts the trail back to it, so it never loops. */
    fun open(trail: List<SettingsPage>, page: SettingsPage): List<SettingsPage> {
        val at = trail.indexOf(page)
        return if (at >= 0) trail.subList(0, at + 1) else trail + page
    }

    /** The trail after back, or null when back leaves Settings. Settings opened on [start]. */
    fun back(trail: List<SettingsPage>, start: SettingsPage): List<SettingsPage>? =
        if (trail.size > 1) trail.dropLast(1) else settingsBack(trail.last(), start)?.let(::listOf)

    fun save(trail: List<SettingsPage>): String = trail.joinToString(",") { it.name }

    fun restore(saved: String): List<SettingsPage> = saved.split(',').mapNotNull { n -> SettingsPage.entries.firstOrNull { it.name == n } }
}

@Composable
internal fun SettingsScreen(
    state: SettingsUiState,
    /** The privacy policy About & privacy links to; empty leaves the row out (docs/research/google-play.md §6). */
    privacyUrl: String = "",
    onBack: () -> Unit,
    initialPage: SettingsDestination? = null,
    onOpenConnectors: () -> Unit,
    onUseMcpTemplate: (String) -> Unit = {},
    onSetUseMcp: (String, Boolean) -> Unit = { _, _ -> },
    onCheckMcp: () -> Unit = {},
    onSaveProvider: (ProviderConfig, String?, NetworkSecretEdits, String?, SaveResult) -> Unit,
    onSetFallbacks: (List<dev.locus.core.model.ModelRef>) -> Unit = {},
    /** A retirement warning's Switch, on Models, Helper model & extras and Permissions (docs/design/model-retirements.md). */
    onSwitchRetiring: (RetiringModel) -> Unit = {},
    onDeleteProvider: (String) -> Unit,
    onSetDefault: (String) -> Unit,
    onSetPolicy: (ToolRow, ToolPolicy) -> Unit,
    /** The effort offer (docs/design/cost.md#effort): move a provider to the model's default, or keep High. */
    onUseModelEffort: (String) -> Unit = {},
    onKeepEffort: (String) -> Unit = {},
    onSaveInstructions: (String) -> Unit,
    onSetTaskBudget: (dev.locus.core.model.TaskBudget) -> Unit = {},
    onSetReflect: (Boolean) -> Unit = {},
    onSetHelperReports: (Boolean) -> Unit = {},
    onSetColdClearing: (Boolean) -> Unit = {},
    onSetMemoryApproval: (dev.locus.core.model.MemoryApproval) -> Unit = {},
    onSetAiDisclosure: (dev.locus.core.model.AiDisclosure) -> Unit = {},
    onSetHelperTimeout: (Int) -> Unit = {},
    onSetScheduledSteps: (Int) -> Unit = {},
    onSetAgentAway: (Int) -> Unit = {},
    onSetHelper: (String?, String, Boolean) -> Unit = { _, _, _ -> },
    onSetAutoTitle: (Boolean) -> Unit = {},
    onSetModelCatalog: (Boolean) -> Unit = {},
    onSetSuggest: (Boolean) -> Unit = {},
    onSetPrompt: (HelperPrompt, String?) -> Unit = { _, _ -> },
    onSetReviewerMode: (ReviewerMode) -> Unit = {},
    onSetReviewerOutward: (Boolean) -> Unit = {},
    onRevokeRemembered: (String) -> Unit = {},
    onRestoreRemembered: (dev.locus.core.model.RememberedApproval) -> Unit = {},
    onProbe: (String, Int, (Result<String>) -> Unit) -> Unit,
    onSaveSsh: (SshHost, String?, String?, String?, SaveResult) -> Unit,
    onDeleteSsh: (String) -> Unit,
    onModelAction: (String, String) -> Unit,
    onSetIntegrationKey: (Integration, String?, SaveResult) -> Unit,
    onListModels: (ProviderConfig, String?, (Result<List<dev.locus.core.llm.RemoteModel>>) -> Unit) -> Unit = { _, _, _ -> },
    onOpenAgentSetup: () -> Unit = {},
    onRunSetup: () -> Unit = {},
    onOpenLinux: () -> Unit = {},
    onOpenActivity: () -> Unit = {},
    onOpenAgents: () -> Unit = {},
    onSuggestMemories: () -> Unit = {},
    chatGpt: ChatGptActions = ChatGptActions.None,
    telegram: TelegramActions = TelegramActions.None,
    email: dev.locus.core.ui.EmailActions = dev.locus.core.ui.EmailActions.None,
    reachMe: dev.locus.core.ui.ReachMeActions = dev.locus.core.ui.ReachMeActions.None,
    onOpenOnDeviceModels: () -> Unit = {},
    openDraft: String? = null,
    onDraftOpened: () -> Unit = {},
    onApproveDraft: (DraftApproval, SaveResult) -> Unit = { _, _ -> },
    onDiscardDraft: (String) -> Unit = {},
    pickerModels: PickerModelsState = PickerModelsState(),
    pickerActions: PickerModelsActions = PickerModelsActions.None,
    connectionTests: ConnectionTests = ConnectionTests(),
    connectionTestActions: ConnectionTestActions = ConnectionTestActions.None,
) {
    val start = settingsPageFor(initialPage)
    var saved by rememberSaveable { mutableStateOf(SettingsTrail.save(listOf(start))) }
    val trail = SettingsTrail.restore(saved).ifEmpty { listOf(start) }
    val page = trail.last()
    // Which way the pages move: back slides the page out towards the edge, opening brings the next in.
    var popping by remember { mutableStateOf(false) }
    val open = { to: SettingsPage ->
        popping = false
        saved = SettingsTrail.save(SettingsTrail.open(trail, to))
    }
    val back = { // a page's own back arrow
        val to = SettingsTrail.back(trail, start)
        if (to == null) onBack() else {
            popping = true
            saved = SettingsTrail.save(to)
        }
    }

    // Predictive back (docs/design/design-system.md, "Page motion"): the gesture seeks the transition to
    // the page underneath, so it peeks in under the finger; letting go goes there, cancelling settles back.
    // When back leaves Settings the handler is off and the app's own (Nav3) predictive pop takes it.
    val transition = remember { SeekableTransitionState(page) }
    LaunchedEffect(page) { transition.animateTo(page) }
    val scope = rememberCoroutineScope()
    val previous = SettingsTrail.back(trail, start)
    PredictiveBackHandler(enabled = previous != null) { progress ->
        val to = previous ?: return@PredictiveBackHandler
        popping = true
        try {
            progress.collect { transition.seekTo(it.progress, to.last()) }
            saved = SettingsTrail.save(to)
        } catch (e: CancellationException) {
            scope.launch { transition.animateTo(page) }
            throw e
        }
    }

    val layout = LocalLayoutDirection.current
    rememberTransition(transition, label = "settings-page").AnimatedContent(
        transitionSpec = { if (popping) PageMotion.back(layout) else PageMotion.forward(layout) },
    ) { current ->
        when (current) {
            SettingsPage.Hub -> SettingsHub(state, onBack = onBack, onOpen = open)
            SettingsPage.Models -> ModelsSettings(
                state, onBack = back,
                onSaveProvider = onSaveProvider, onDeleteProvider = onDeleteProvider, onSetDefault = onSetDefault,
                onUseModelEffort = onUseModelEffort, onKeepEffort = onKeepEffort,
                onModelAction = onModelAction, onListModels = onListModels, chatGpt = chatGpt,
                onSetModelCatalog = onSetModelCatalog,
                onSetFallbacks = onSetFallbacks,
                onOpenOnDeviceModels = onOpenOnDeviceModels,
                onApproveDraft = onApproveDraft,
                onDiscardDraft = onDiscardDraft,
                openDraft = openDraft,
                onDraftOpened = onDraftOpened,
                pickerModels = pickerModels,
                pickerActions = pickerActions,
                onOpenAgents = onOpenAgents,
                connectionTests = connectionTests,
                connectionTestActions = connectionTestActions,
                onSwitchRetiring = onSwitchRetiring,
            )
            SettingsPage.Extras -> ExtrasSettings(
                state, onBack = back,
                onSetHelper = onSetHelper, onSetAutoTitle = onSetAutoTitle, onSetSuggest = onSetSuggest, onSetReflect = onSetReflect,
                onSetPrompt = onSetPrompt, onListModels = onListModels, onSwitchRetiring = onSwitchRetiring,
            )
            SettingsPage.Agent -> AgentSettings(
                state, onBack = back, onSaveInstructions = onSaveInstructions, onOpenAgentSetup = onOpenAgentSetup, onSetTaskBudget = onSetTaskBudget,
                onSetHelperReports = onSetHelperReports, onSetHelperTimeout = onSetHelperTimeout, onSetColdClearing = onSetColdClearing,
                onSetMemoryApproval = onSetMemoryApproval, onSetAiDisclosure = onSetAiDisclosure, onSetScheduledSteps = onSetScheduledSteps,
            )
            SettingsPage.Permissions -> PermissionsSettings(
                state, onBack = back, onSetPolicy = onSetPolicy,
                onSetReviewerMode = onSetReviewerMode, onSetReviewerOutward = onSetReviewerOutward,
                onRevoke = onRevokeRemembered,
                onRestore = onRestoreRemembered,
                onSwitchRetiring = onSwitchRetiring,
            )
            SettingsPage.Integrations -> IntegrationsSettings(state, onBack = back, onSetIntegrationKey = onSetIntegrationKey, onOpenConnectors = onOpenConnectors, onUseMcpTemplate = onUseMcpTemplate, onSetUseMcp = onSetUseMcp, onCheckMcp = onCheckMcp, telegram = telegram, email = email, reachMe = reachMe)
            SettingsPage.Ssh -> SshSettings(state, onBack = back, onProbe = onProbe, onSaveSsh = onSaveSsh, onDeleteSsh = onDeleteSsh, onSetAgentAway = onSetAgentAway)
            SettingsPage.Logins -> SavedLoginsRoute(onBack = back)
            SettingsPage.Network -> NetworkRoute(onBack = back)
            SettingsPage.Battery -> BatteryRoute(onBack = back)
            SettingsPage.Voice -> VoiceRoute(onBack = back, onOpenModels = { open(SettingsPage.Models) })
            SettingsPage.Appearance -> AppearanceRoute(onBack = back)
            SettingsPage.Automation -> AutomationRoute(onBack = back)
            SettingsPage.Phone -> PhoneRoute(onBack = back)
            SettingsPage.Backup -> BackupRoute(onBack = back, onSuggestMemories = onSuggestMemories)
            SettingsPage.ImportChats -> ImportChatsRoute(onBack = back, onSuggestMemories = onSuggestMemories)
            SettingsPage.About -> {
                val (lock, lockActions) = rememberAppLockSection(hiltViewModel())
                AboutSettings(
                    onBack = back, onRunSetup = onRunSetup, onOpenDiagnostics = { open(SettingsPage.Diagnostics) }, onOpenActivity = onOpenActivity,
                    onOpenPrivacy = { open(SettingsPage.Privacy) }, lock = lock, lockActions = lockActions, privacyUrl = privacyUrl,
                )
            }
            SettingsPage.Privacy -> PrivacyRoute(
                onBack = back,
                navigation = PrivacyNavigation(page = open, connectors = onOpenConnectors, agents = onOpenAgents, activity = onOpenActivity),
            )
            SettingsPage.Diagnostics -> DiagnosticsRoute(
                onBack = back,
                onOpenSelfTest = { open(SettingsPage.SelfTest) },
                onOpenStorage = { open(SettingsPage.Storage) },
            )
            SettingsPage.SelfTest -> SelfTestRoute(
                onBack = back,
                onOpenStorage = { open(SettingsPage.Storage) },
                onOpenModels = { open(SettingsPage.Models) },
                onOpenLinux = onOpenLinux,
            )
            SettingsPage.Storage -> StorageRoute(
                onBack = back,
                // The on-device models screen itself, where they're deleted, not the providers page.
                onOpenModels = onOpenOnDeviceModels,
                onOpenLinux = onOpenLinux,
            )
        }
    }
}
