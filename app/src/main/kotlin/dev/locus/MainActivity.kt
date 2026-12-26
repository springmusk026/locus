package dev.locus

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.diagnostics.StorageNotices
import dev.locus.core.designsystem.LocusFeedbackHost
import dev.locus.core.designsystem.ProvideLocusFeedback
import dev.locus.core.designsystem.asString
import dev.locus.core.model.SettingsDestination
import dev.locus.core.designsystem.R as DesignR
import dev.locus.core.designsystem.rememberLocusFeedbackState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.navigation3.runtime.NavKey
import dev.locus.core.designsystem.Spacing
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import dev.locus.core.designsystem.Tone
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import android.Manifest
import android.os.Build
import android.content.Intent
import android.content.IntentSender
import android.os.Bundle
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import kotlinx.coroutines.launch
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import dagger.hilt.android.AndroidEntryPoint
import dev.locus.core.designsystem.AppInFront
import dev.locus.core.designsystem.LocalAppInFront
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.ProvideSettingsLinks
import dev.locus.core.ui.ProvideUsageLinks
import dev.locus.core.designsystem.SettingsLinks
import dev.locus.core.designsystem.SettingsLinkIn
import androidx.compose.runtime.remember
import dev.locus.core.designsystem.PageMotion
import dev.locus.core.designsystem.ProvideSecureWindow
import dev.locus.core.designsystem.SecretContent
import dev.locus.core.data.lock.AppLock
import dev.locus.core.ui.AppLockGate
import dev.locus.core.terminal.TerminalSessions
import javax.inject.Inject
import dev.locus.feature.onboarding.OnboardingGateViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Below Android 10 only the app in front is resumed ([onTopResumedActivityChanged] is 10+).
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            lifecycle.addObserver(androidx.lifecycle.LifecycleEventObserver { _, event -> inFront.inFront = event.targetState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) })
        }
        setContent {
            androidx.compose.runtime.CompositionLocalProvider(LocalAppInFront provides inFront) {
                AppTheme(settings.appearance, edgeToEdge = true) {
                    ProvideSecureWindow(window) {
                        LockedRecents()
                        // Shares, notification taps, shortcuts, the tile and the widget all land here, so all of
                        // them go through the lock (docs/design/app-lock.md).
                        AppFeedback {
                            AppLockGate(appLock) {
                                LocusNavigation(launches.pending, appLock, fixWithAgent, paneKeys)
                                AgentInstallConsent()
                            }
                        }
                    }
                }
            }
        }
        // Only on a fresh start: after recreation (or the process dying) the back stack holds what this intent opened,
        // and [launches] what still waits for setup (#678).
        if (savedInstanceState == null) intent?.let { launches.pending.offer(LaunchActions.accepted(it)) }
    }

    /** Shares and notification taps that arrive while Locus is already open come through here. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent) // getIntent() is the latest intent, which handle() clears once consumed
        launches.pending.offer(LaunchActions.accepted(intent))
    }

    /**
     * The app-wide message host, so `Locus.feedback` never falls back to a Toast while Locus is in front.
     * Screens with a bottom bar (chat, workspace, terminal, tasks, browser) host their own over it, so
     * their messages sit above the bar; everything else shows here, above the navigation bar and keyboard.
     */
    @Composable
    private fun AppFeedback(content: @Composable () -> Unit) {
        val feedback = rememberLocusFeedbackState()
        ProvideLocusFeedback(feedback) {
            Box(Modifier.fillMaxSize()) {
                content()
                LocusFeedbackHost(
                    feedback,
                    Modifier.align(Alignment.BottomCenter)
                        .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)),
                )
            }
        }
    }

    /** The intents not handled yet, kept across recreation and process death (see [PendingIntents]). */
    private val launches: LaunchIntentsViewModel by viewModels()

    /** The launch intent's extras never seed a ViewModel's saved state: another app chooses them ([withoutLaunchExtras]). */
    override val defaultViewModelCreationExtras: androidx.lifecycle.viewmodel.CreationExtras
        get() = withoutLaunchExtras(super.defaultViewModelCreationExtras)

    @Inject lateinit var terminals: TerminalSessions

    @Inject lateinit var appLock: AppLock

    @Inject lateinit var settings: dev.locus.core.data.repository.SettingsRepository

    @Inject lateinit var externalAgents: dev.locus.core.data.acp.ExternalAgents

    /** "Fix with …" on failures in Linux and tooling (docs/design/fix-with-agent.md). */
    @Inject lateinit var fixWithAgent: dev.locus.core.data.fix.FixWithAgent

    /**
     * The Linux install notice before a coding agent's install (docs/design/linux-setup.md, "Consent"),
     * here so every place that offers Install (Agents, the model sheet, a chat's dock, `/` words) shows it.
     */
    @Composable
    private fun AgentInstallConsent() {
        val asking by externalAgents.installConsentAsking.collectAsState()
        val agentId = asking ?: return
        val name = dev.locus.core.data.acp.AgentCatalog.builtIn.firstOrNull { it.id == agentId }?.name ?: agentId
        dev.locus.core.designsystem.AgentInstallConsentSheet(
            agentName = name,
            onAccept = externalAgents::acceptInstallConsent,
            onDismiss = externalAgents::dismissInstallConsent,
        )
    }

    /**
     * Everything Locus starts for a result (the photo, contact and file pickers, Android 8 to 9's
     * credential screen) is a trip it expects back from: with Lock after "Now", coming back from it
     * doesn't lock Locus (docs/design/app-lock.md). The Activity Result API launches through here.
     */
    @Suppress("OVERRIDE_DEPRECATION")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        appLock.expectReturn()
        var started = false
        try {
            super.startActivityForResult(intent, requestCode, options)
            started = true
        } finally {
            // Nothing opened (no app for it, or not allowed): there is no trip to come back from.
            if (!started) appLock.returned()
        }
    }

    /**
     * The same for an [IntentSender] (`StartIntentSenderForResult`): Google Play's update screens in the
     * Play build come back through here, and without it returning from one locked Locus.
     */
    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun startIntentSenderForResult(
        intent: IntentSender,
        requestCode: Int,
        fillInIntent: Intent?,
        flagsMask: Int,
        flagsValues: Int,
        extraFlags: Int,
        options: Bundle?,
    ) {
        appLock.expectReturn()
        var started = false
        try {
            super.startIntentSenderForResult(intent, requestCode, fillInIntent, flagsMask, flagsValues, extraFlags, options)
            started = true
        } finally {
            if (!started) appLock.returned()
        }
    }

    /** The keyboard while home and a chat are side by side (docs/design/adaptive-layout.md, "Keyboard"). */
    private val paneKeys = PaneKeys()

    /** A key nothing on screen took: beside home, Esc stays in the app instead of turning into back, and Ctrl+K searches. */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean = paneKeys.unhandled(event) || super.onKeyDown(keyCode, event)

    /**
     * Whether Locus is the app in front (docs/design/adaptive-ready-tier3.md, T-Multi-Window_Resources): voice mode lets
     * go of the microphone while it isn't. Not until Android says so: an activity recreated (a resize, a fold) while
     * another app is in front never hears that it isn't.
     */
    private val inFront = AppInFront(inFront = false)

    /** Android 10+: in split screen and desktop windows Locus stays resumed while another app is in front. */
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        inFront.inFront = isTopResumedActivity
    }

    /** Back on screen: a trip that was expected is over (or never left, as a dialog-style picker). */
    override fun onResume() {
        super.onResume()
        appLock.returned()
        // The voice tile's "Needs microphone" line follows the permission voice mode may just have asked for.
        VoiceTile.refresh(this)
    }

    /**
     * With Lock Locus on, Recents shows no picture of Locus: Android 13+ takes no Recents screenshot
     * (`setRecentsScreenshotEnabled(false)`, which leaves the user's own screenshots alone); below 13
     * the only way is FLAG_SECURE on the whole window while the lock is on.
     */
    @Composable
    private fun LockedRecents() {
        val enabled = appLock.status.collectAsStateWithLifecycle().value?.enabled == true
        if (Build.VERSION.SDK_INT >= 33) {
            LaunchedEffect(enabled) { setRecentsScreenshotEnabled(!enabled) }
        } else if (enabled) {
            SecretContent()
        }
    }

    /** Closing the app (not a rotation or a trip to another app) stops the terminal sessions (docs/design/terminal.md). */
    override fun onDestroy() {
        if (isFinishing && !isChangingConfigurations) terminals.closeAll()
        super.onDestroy()
    }
}

/**
 * The app's screens, with the waiting banner under them on the screens away from the chats (docs/design/needs-you.md):
 * home and the chats show it themselves, and screens with their own bottom controls (terminal, browser) don't. The
 * banner takes its own room, so it never covers a screen's last rows: while it shows the screen above it ends there
 * (the navigation bar is the banner's). It steps aside while the keyboard is open, so it never sits over a field.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun WithWaitingBanner(route: NavKey?, onOpen: (String) -> Unit, content: @Composable () -> Unit) {
    val waiting = dev.locus.feature.chat.appWaitingBannerState()
    val banner = waiting.takeIf { waitingBannerShown(route) && !WindowInsets.isImeVisible }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), horizontalAlignment = Alignment.CenterHorizontally) {
        // Each scene sets its own width: one screen at a readable width, home and a chat side by side (ListDetailScenes).
        Box(
            Modifier.weight(1f).fillMaxWidth()
                .then(if (banner != null) Modifier.consumeWindowInsets(WindowInsets.navigationBars) else Modifier), // design-exception: the banner below takes the navigation bar, so the screen above doesn't pad for it too
            contentAlignment = Alignment.TopCenter,
        ) { content() }
        dev.locus.feature.chat.AppWaitingBanner(
            banner, onOpen,
            Modifier.widthIn(max = Sizes.contentMax)
                .navigationBarsPadding() // design-exception: under the screens, outside any LocusScreen, so it keeps clear of the bar itself
                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
        )
    }
}

@Composable
private fun LocusNavigation(pending: PendingIntents, appLock: AppLock, fixWithAgent: dev.locus.core.data.fix.FixWithAgent, paneKeys: PaneKeys) {
    // Wait for settings, so a first run opens on onboarding without flashing home first.
    val gate: OnboardingGateViewModel = hiltViewModel()
    val needsOnboarding = gate.needsOnboarding.collectAsStateWithLifecycle().value
    if (needsOnboarding == null) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
        return
    }
    val backStack = rememberNavBackStack(if (needsOnboarding) OnboardingRoute else ConversationsRoute)
    val share: ShareViewModel = hiltViewModel()
    // The tile asks home's ask bar to take focus (docs/design/android-bridge.md).
    var askFocus by rememberSaveable { mutableIntStateOf(0) }
    val scenes = rememberAppScenes(paneKeys) // home and its chat side by side on a tablet (docs/design/adaptive-layout.md)
    HandleIntents(pending, backStack, share, twoPane = scenes.twoPane, focusAsk = { askFocus++ })
    // "Settings → Models" links anywhere open that page on top of the screen they're on (docs/design/design-system.md).
    val settingsLinks = remember(backStack) {
        SettingsLinks { page -> AppNavigation.openOnce(backStack, AppNavigation.settingsLink(page)) }
    }
    // "Fix with …" opens its new chat, whose draft is already its unsent text (docs/design/fix-with-agent.md).
    val fixLinks = rememberFixWithAgentLinks(fixWithAgent) { id -> backStack.add(ChatRoute(id)) }
    // Usage & limits from a chat, its messages about limits, and Settings (docs/design/usage-limits.md, "Ways in").
    val usageLinks = rememberUsageLinks { target -> AppNavigation.openOnce(backStack, target.route()) }
    ProvideSettingsLinks(settingsLinks) {
    ProvideUsageLinks(usageLinks) {
    dev.locus.core.designsystem.ProvideFixWithAgent(fixLinks) {
    NotificationPermissionOnFirstChat(inChat = backStack.lastOrNull() is ChatRoute)
    PhoneRequestHost()
    RestoreNotice()
    IntegrityNotice()
    StorageNotice()
    // The on-device engine took Locus down last time: said once, with what Locus did (GPU off for that model).
    dev.locus.feature.settings.ondevice.EngineStopNotice()
    SavedKeysReset()
    ShareFailures(share)
    // Never Play's own update prompt during setup.
    StoreUpdateHost(canPrompt = backStack.lastOrNull() !is OnboardingRoute)
    val activity = androidx.activity.compose.LocalActivity.current
    // Never empty the back stack (NavDisplay requires an entry); leaving home closes the app.
    val pop: () -> Unit = { AppNavigation.back(backStack) { activity?.finish() } }

    val layout = androidx.compose.ui.platform.LocalLayoutDirection.current
    WithWaitingBanner(backStack.lastOrNull(), onOpen = { id -> AppNavigation.openChat(backStack, id) }) {
        NavDisplay(
            modifier = Modifier.fillMaxSize(),
            backStack = backStack,
            onBack = pop,
            sceneStrategies = scenes.strategies,
            // The app's screens move as the pages inside them do (docs/design/design-system.md, "Page motion"),
            // and the back gesture peeks at the screen underneath before it commits. A change of layout alone doesn't move.
            transitionSpec = { pageMotionUnlessRelayout(initialState, targetState) { PageMotion.forward(layout) } },
            popTransitionSpec = { pageMotionUnlessRelayout(initialState, targetState) { PageMotion.back(layout) } },
            predictivePopTransitionSpec = { pageMotionUnlessRelayout(initialState, targetState) { PageMotion.back(layout) } },
            entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator(), rememberViewModelStoreNavEntryDecorator()),
            entryProvider = entryProvider {
                homeEntry(backStack, askFocus = { askFocus }, scenes = scenes)
                projectEntries(backStack, pop)
                chatEntries(backStack, pop, appLock)
                agentEntries(backStack, pop, appLock)
                settingsEntries(backStack, pop)
                workspaceEntries(backStack, pop, newChat = share::newChat)
                activityEntry(backStack, pop, appLock)
                setupEntries(backStack, pop)
            },
        )
    }
    } // ProvideFixWithAgent
    } // ProvideUsageLinks
    } // ProvideSettingsLinks
}

/** Whether the app-wide waiting banner shows over [route]: the lists and settings, not home, a chat or a screen with its own bottom controls. */
internal fun waitingBannerShown(route: NavKey?): Boolean = when (route) {
    is SettingsRoute, OnDeviceModelsRoute, is OnDeviceSearchRoute, is OnDeviceModelRoute, is WorkspaceRoute, is AgentsRoute,
    LinuxHealthRoute, LinuxPackagesRoute, is ActivityRoute, is LibraryRoute, TasksRoute, AnalyticsRoute, is UsageLimitsRoute, ProjectsRoute, is ProjectRoute,
    -> true
    else -> false
}

/** A restore that didn't finish at startup, restored tasks that couldn't be scheduled, or restored connectors missing details, said once. */
@Composable
private fun RestoreNotice() {
    val notice: RestoreNoticeViewModel = hiltViewModel()
    val paragraphs = notice.message.collectAsStateWithLifecycle().value ?: return
    val title = stringResource(
        when {
            notice.restoreUnfinished -> R.string.app_restore_unfinished_title
            notice.tasksOff -> R.string.app_restore_tasks_off_title
            else -> R.string.app_restore_connectors_title
        },
    )
    val message = paragraphs.map { it.asString() }.joinToString("\n\n")
    LocusSheet(title = title, onDismiss = notice::dismiss, action = stringResource(DesignR.string.common_ok), onAction = notice::dismiss) {
        Text(message, style = LocusType.rowSupporting)
        SettingsLinkIn(message, destination = notice.destination, beforeOpen = notice::dismiss)
    }
}

/** Permissions or connectors changed outside Locus, and what Locus did about it. */
@Composable
private fun IntegrityNotice() {
    val notice: IntegrityNoticeViewModel = hiltViewModel()
    val paragraphs = notice.messages.collectAsStateWithLifecycle().value
    if (paragraphs.isEmpty()) return
    val destination = notice.destination.collectAsStateWithLifecycle().value
    val resources = LocalResources.current
    val message = paragraphs.joinToString("\n\n") { it.asString(resources) }
    LocusSheet(title = stringResource(R.string.app_integrity_title), onDismiss = notice::dismiss, action = stringResource(DesignR.string.common_ok), onAction = notice::dismiss) {
        Text(message, style = LocusType.rowSupporting)
        SettingsLinkIn(message, destination = destination, beforeOpen = notice::dismiss)
    }
}

/** Saved keys or settings that had to be reset because they couldn't be read; shown once. */
@Composable
private fun StorageNotice() {
    val notice: StorageNoticeViewModel = hiltViewModel()
    val notices = notice.notices.collectAsStateWithLifecycle().value
    if (notices.isEmpty()) return
    // The kind of notice is read from the English text the view model wrote; the title is only what's shown for it.
    val title = stringResource(
        when {
            notices.any { "couldn't unlock your saved keys" in it } -> R.string.app_storage_keys_locked_title
            notices.any { "saved keys" in it } -> R.string.app_storage_keys_restored_title
            else -> R.string.app_storage_reset_title
        },
    )
    // Known notices are said in the app's language; each of those names Diagnostics.
    val resources = LocalResources.current
    val message = notices.joinToString("\n\n") { StorageNotices.text(it).asString(resources) }
    val destination = if (notices.any(StorageNotices::isKnown)) SettingsDestination.Diagnostics else SettingsDestination.inText(notices.joinToString("\n\n"))
    LocusSheet(title = title, onDismiss = notice::dismiss, action = stringResource(DesignR.string.common_ok), onAction = notice::dismiss) {
        Text(message, style = LocusType.rowSupporting)
        SettingsLinkIn(message, destination = destination, beforeOpen = notice::dismiss)
    }
}

/**
 * Saved keys whose Keystore key looks unusable: Locus asks before resetting, and keeps a copy.
 * "Not now" (or swiping the sheet away) leaves the vault closed and unchanged; features that need a
 * key say why instead.
 */
@Composable
private fun SavedKeysReset() {
    val vm: SavedKeysResetViewModel = hiltViewModel()
    if (!vm.ask.collectAsStateWithLifecycle().value) return
    val busy = vm.busy.collectAsStateWithLifecycle().value
    val error = vm.error.collectAsStateWithLifecycle().value
    LocusSheet(
        title = stringResource(R.string.app_keys_reset_title),
        onDismiss = vm::notNow,
        action = stringResource(R.string.app_keys_reset_action),
        actionEnabled = !busy,
        actionTone = Tone.Critical,
        onAction = vm::reset,
    ) {
        Text(stringResource(R.string.app_keys_reset_message), style = LocusType.rowSupporting)
        if (error != null) {
            val text = error.asString()
            Text(text, style = LocusType.rowSupporting, color = MaterialTheme.colorScheme.error)
            // The view model's one error names Diagnostics.
            SettingsLinkIn(text, destination = dev.locus.core.model.SettingsDestination.Diagnostics, beforeOpen = vm::notNow)
        }
        TextButton(onClick = vm::notNow, enabled = !busy) { Text(stringResource(DesignR.string.common_not_now)) }
    }
}

/**
 * Google Play's in-app updates in the Play build (docs/design/updates.md, "Play build"): starts Play's
 * screens, asks Play again whenever Locus comes back to the front, and says "Update ready" once.
 * Restart waits for a running agent task. Nothing in other builds.
 */
@Composable
private fun StoreUpdateHost(canPrompt: Boolean, vm: StoreUpdateNoticeViewModel = hiltViewModel()) {
    if (!vm.enabled) return
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { vm.onFlowResult(it.resultCode) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    androidx.compose.runtime.DisposableEffect(launcher) {
        val detach = vm.attach { sender, fillIn, flagsMask, flagsValues ->
            // Play answers on its own threads; the launcher belongs to the main one.
            scope.launch {
                runCatching {
                    launcher.launch(androidx.activity.result.IntentSenderRequest.Builder(sender).setFillInIntent(fillIn).setFlags(flagsValues, flagsMask).build())
                }.onFailure { vm.onFlowResult(android.app.Activity.RESULT_CANCELED) } // Play's screen never opened: as if closed.
            }
        }
        onDispose { detach() }
    }
    androidx.lifecycle.compose.LifecycleResumeEffect(canPrompt) {
        vm.onResume(canPrompt)
        onPauseOrDispose {}
    }
    when (val notice = vm.notice.collectAsStateWithLifecycle().value) {
        is StoreUpdateNotice.Ready -> dev.locus.feature.settings.StoreUpdateReadySheet(notice.busy, onRestart = vm::restart, onNotNow = vm::notNow)
        StoreUpdateNotice.Restarting -> dev.locus.feature.settings.StoreUpdateRestartingSheet(onRestartNow = vm::restartNow, onNotNow = vm::cancelRestart)
        null -> Unit
    }
}

/** Shared files that weren't imported, named with the reason, instead of silently dropped. */
@Composable
private fun ShareFailures(share: ShareViewModel) {
    val failures = share.failures.collectAsStateWithLifecycle().value
    if (failures.isEmpty()) return
    val title = pluralStringResource(R.plurals.app_share_failures_title, failures.size, failures.size)
    LocusSheet(title = title, onDismiss = share::dismissFailures, action = stringResource(DesignR.string.common_ok), onAction = share::dismissFailures) {
        val res = LocalResources.current
        Text(failures.joinToString("\n") { it.asString(res) }, style = LocusType.rowSupporting)
    }
}

/**
 * Approval requests arrive as notifications while the app is in the background, so ask for the
 * permission the first time the user opens a chat, when the reason is obvious.
 */
@Composable
private fun NotificationPermissionOnFirstChat(inChat: Boolean) {
    if (Build.VERSION.SDK_INT < 33) return
    var asked by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(inChat) {
        if (inChat && !asked) {
            asked = true
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

/**
 * Shows what the phone integration tools need from the screen (docs/design/android-bridge.md): the
 * calendar permission prompt, the contact picker and the Photo Picker. Requests arrive only while
 * Locus is in front ([dev.locus.core.data.device.PhoneRequests]); each is answered once.
 */
@Composable
private fun PhoneRequestHost() {
    val vm: PhoneRequestsViewModel = hiltViewModel()
    val requests = vm.requests
    androidx.compose.runtime.DisposableEffect(requests) {
        val detach = requests.attach()
        onDispose { detach() }
    }
    val current = requests.current.collectAsStateWithLifecycle().value
    var asked by rememberSaveable { mutableLongStateOf(-1L) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> requests.answer(asked, granted) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        requests.answer(asked, result.data?.data.takeIf { result.resultCode == android.app.Activity.RESULT_OK })
    }
    val one = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> requests.answer(asked, listOfNotNull(uri)) }
    val max = (current as? dev.locus.core.data.device.PhoneRequest.Photos)?.max?.coerceAtLeast(2) ?: 2
    val many = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(max)) { uris -> requests.answer(asked, uris) }
    // Several permissions after Locus's own rationale (the calendar write tools, docs/design/phone-integrations.md).
    val activity = androidx.activity.compose.LocalActivity.current
    var rationaleFor by remember { mutableStateOf<dev.locus.core.data.device.PhoneRequest.Permissions?>(null) }
    var blockedFor by remember { mutableStateOf<dev.locus.core.data.device.PhoneRequest.Permissions?>(null) }
    val several = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val request = current as? dev.locus.core.data.device.PhoneRequest.Permissions
        val granted = result.isNotEmpty() && result.values.all { it }
        // Denied without Android's prompt showing (denied twice before): say how to turn it on, then answer.
        val blocked = !granted && request != null && activity != null &&
            request.permissions.none { androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(activity, it) }
        if (blocked) blockedFor = request else requests.answer(asked, granted)
    }
    rationaleFor?.let { request ->
        dev.locus.feature.settings.CalendarRationaleSheet(
            title = request.rationale.title,
            message = request.rationale.message,
            onContinue = { rationaleFor = null; several.launch(request.permissions.toTypedArray()) },
            onDismiss = { rationaleFor = null; requests.answer(request.id, false) },
        )
    }
    blockedFor?.let { request ->
        val context = androidx.compose.ui.platform.LocalContext.current
        dev.locus.feature.settings.PermissionBlockedSheet(
            message = request.rationale.blockedHint,
            onAppInfo = { blockedFor = null; requests.answer(request.id, false); dev.locus.feature.settings.PhoneSystemPages.appInfo(context) },
            onDismiss = { blockedFor = null; requests.answer(request.id, false) },
        )
    }
    LaunchedEffect(current?.id) {
        val request = current ?: return@LaunchedEffect
        if (request.id == asked) return@LaunchedEffect
        asked = request.id
        val media = androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
        try {
            when (request) {
                is dev.locus.core.data.device.PhoneRequest.Permission -> permission.launch(request.permission)
                is dev.locus.core.data.device.PhoneRequest.Pick -> pick.launch(request.intent)
                is dev.locus.core.data.device.PhoneRequest.Photos -> if (request.max <= 1) one.launch(media) else many.launch(media)
                is dev.locus.core.data.device.PhoneRequest.Permissions -> rationaleFor = request
            }
        } catch (_: android.content.ActivityNotFoundException) {
            requests.answer(request.id, null)
        }
    }
}
