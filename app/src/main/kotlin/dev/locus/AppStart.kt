package dev.locus

import android.app.Application
import android.util.Log
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.data.attention.AttentionNotifier
import dev.locus.core.data.attention.RunFinishedWatch
import dev.locus.core.data.backup.AutoBackups
import dev.locus.core.data.backup.BackupManager
import dev.locus.core.data.device.Reminders
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.diagnostics.DiagnosticsRepository
import dev.locus.core.data.export.ShareCopies
import dev.locus.core.data.integrations.TelegramRemoteHub
import dev.locus.core.data.integrity.PolicyIntegrity
import dev.locus.core.data.linux.LinuxAutostart
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.mcp.ConnectorImages
import dev.locus.core.data.network.NetworkSettingsRepository
import dev.locus.core.data.provider.WorkspaceDocumentsProvider
import dev.locus.core.data.repository.ChatDeleter
import dev.locus.core.data.repository.TemporaryChats
import dev.locus.core.data.shortcuts.ChatShortcuts
import dev.locus.core.data.tasks.FollowUpPlans
import dev.locus.core.data.tasks.RunRetention
import dev.locus.core.data.tasks.TaskRepository
import dev.locus.core.data.updates.Updates
import dev.locus.core.model.runCatchingCancellable
import dev.locus.feature.chat.CameraCapture
import dev.locus.feature.chat.StagedChatDeletes
import dev.locus.widget.LocusWidgetUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * What Locus starts with its process, once the Hilt graph exists (docs/design/app-start.md, "What starts when"). The
 * main thread does [onMain] only, so the first screen isn't kept waiting while the agent's whole graph is built; the
 * rest starts right behind it on a background thread ([PromptStarts]), at once, so a process started for a notification's
 * button, a scheduled task or a widget has it as soon as one with a screen; and what nobody waits for ([LaterStarts])
 * leaves the phone to the first screen.
 */
class AppStart @Inject constructor(
    @param:ApplicationScope private val scope: CoroutineScope,
    private val appLock: AppLock,
    private val startTheme: StartTheme,
    private val firstFrame: FirstFrame,
    private val prompt: PromptStarts,
    private val later: LaterStarts,
) {
    /**
     * In Application.onCreate, on the main thread. Lock Locus comes first: it follows the app in and out of the
     * foreground (an observer only the main thread may add), and the first screen has to know whether it's locked.
     */
    fun onMain(app: Application) {
        appLock.start()
        // The workspace in the Files app and other apps' pickers follows the lock too.
        WorkspaceDocumentsProvider.followLock(app, appLock, scope)
        startTheme.start()
    }

    /** [onMain], then the rest off the main thread. [rescheduleTasks]: [LocusStartup.beforeProviders]' answer. */
    fun start(app: Application, rescheduleTasks: Boolean) {
        onMain(app)
        scope.launch(Dispatchers.IO) {
            prompt.start(rescheduleTasks)
            firstFrame.awaitIfComing()
            later.start()
        }
        // A moment later, so a chat screen Android restores after the process was killed registers first and keeps its
        // temporary chat.
        scope.launch(Dispatchers.IO) {
            delay(SWEEP_DELAY_MS)
            later.sweep(app, rescheduleTasks)
        }
    }

    private companion object {
        const val SWEEP_DELAY_MS = 10_000L
    }
}

/**
 * What must be running as soon as the process is, with or without a screen: the checks, and everything that notifies,
 * answers or follows a run. One after the other in this order, on one background thread.
 */
class PromptStarts @Inject constructor(
    @param:ApplicationScope private val scope: CoroutineScope,
    private val appLock: AppLock,
    private val backup: dagger.Lazy<BackupManager>,
    private val integrity: dagger.Lazy<PolicyIntegrity>,
    private val diagnostics: dagger.Lazy<DiagnosticsRepository>,
    private val connectorImages: dagger.Lazy<ConnectorImages>,
    private val chatDeleter: dagger.Lazy<ChatDeleter>,
    private val stagedDeletes: dagger.Lazy<StagedChatDeletes>,
    private val attention: dagger.Lazy<AttentionNotifier>,
    private val finished: dagger.Lazy<RunFinishedWatch>,
    private val telegramRemote: dagger.Lazy<TelegramRemoteHub>,
    private val shareCopies: dagger.Lazy<ShareCopies>,
    private val widget: dagger.Lazy<LocusWidgetUpdater>,
    private val reminders: dagger.Lazy<Reminders>,
    private val followUps: dagger.Lazy<FollowUpPlans>,
) {
    suspend fun start(rescheduleTasks: Boolean) {
        // Copies shared to other apps (cache/exports): those older than an hour are swept now, and all of them go each
        // time Locus locks (#683). A younger copy stays: another app may be reading it (#713).
        step(diagnostics) { shareCopies.get().start(appLock, scope) }
        // The restored database's confirmation and the seals' check. The check is there to find and report a
        // change before the user meets it; what keeps an unsealed or changed setting from being used is that every
        // read checks its seal itself (SealedSettingsStore, AgentHome), whoever reads first.
        step(diagnostics) { LocusStartup.afterInjection(rescheduleTasks, backup, integrity, diagnostics, scope, connectorImages, chatDeleter) }
        // Approvals by Telegram button and remote mode, when the user turned them on (docs/design/telegram-remote.md).
        step(diagnostics) { telegramRemote.get().start() }
        // One notification per approval, question, budget pause and coding agent's ask, whatever runs (docs/design/needs-you.md).
        step(diagnostics) { attention.get().start() }
        // "Finished" and "failed" for coding agents' turns, agent installs and downloads that end in the background.
        step(diagnostics) { finished.get().start() }
        // Chat deletes still in their undo window when the last process died, whatever opens Locus (docs/design/chat-selection.md, "The undo window").
        step(diagnostics) { stagedDeletes.get() }
        // The home-screen widget follows the agent's status and the latest task result.
        step(diagnostics) { widget.get().start() }
        // Reminder alarms again, in case Android dropped them (a force stop clears alarms; docs/design/phone-integrations.md).
        step(diagnostics) { reminders.get().rescheduleAll() }
        // A follow-up stored as the process died, before its run was enqueued (docs/design/scheduled-runs.md, "Follow-ups").
        step(diagnostics) { followUps.get().rescheduleAll() }
    }
}

/** What nobody waits for: the launcher's shortcuts, Linux services, daily schedules, the memory index and sweeps. */
class LaterStarts @Inject constructor(
    private val diagnostics: dagger.Lazy<DiagnosticsRepository>,
    private val shortcuts: dagger.Lazy<ChatShortcuts>,
    private val updates: dagger.Lazy<Updates>,
    private val linuxAutostart: dagger.Lazy<LinuxAutostart>,
    private val agentHome: dagger.Lazy<AgentHome>,
    private val autoBackups: dagger.Lazy<AutoBackups>,
    private val temporaryChats: dagger.Lazy<TemporaryChats>,
    private val runRetention: dagger.Lazy<RunRetention>,
    private val tasks: dagger.Lazy<TaskRepository>,
    private val network: dagger.Lazy<NetworkSettingsRepository>,
) {
    suspend fun start() {
        // A proxy password saved before passwords had an address gets the one of the proxy set now (docs/design/network.md).
        step(diagnostics) { network.get().bindProxyPasswords() }
        // Pinned and recent chats as launcher and Direct Share shortcuts (docs/design/android-bridge.md).
        step(diagnostics) { shortcuts.get().start() }
        // Linux services the user set to start when Locus opens, once it's on screen (docs/design/linux-health.md).
        step(diagnostics) { linuxAutostart.get().start() }
        // The opt-in update check's daily schedule follows its setting; nothing is fetched here (docs/design/updates.md).
        step(diagnostics) { updates.get().start() }
        // Automatic backups' schedule follows their setting (docs/design/backup.md, "Automatic backups").
        step(diagnostics) { autoBackups.get().start() }
        // Memory search: open the index now, rebuilding it from the notes if it's missing or stale.
        step(diagnostics) { agentHome.get().openMemoryIndex() }
    }

    suspend fun sweep(app: Application, rescheduleTasks: Boolean) {
        // Temporary chats left from the last run are deleted (docs/design/temporary-chats.md).
        step(diagnostics) { temporaryChats.get().sweep() }
        // Camera photos a stopped process never attached (docs/design/android-bridge.md, "Composer").
        step(diagnostics) { CameraCapture.sweep(app) }
        // Each task's old run chats past its "Keep task run chats" go too (docs/design/scheduled-runs.md, "Run chats").
        step(diagnostics) { runRetention.get().pruneAll() }
        // Not after a restore: BackupManager sets every schedule up again then.
        if (rescheduleTasks) return
        // A task whose schedule has no work waiting gets it back (docs/design/scheduled-runs.md, "Between the answer
        // and WorkManager's record").
        step(diagnostics) { tasks.get().repairSchedules() }
        // Access tokens of tasks deleted while the vault was closed (docs/design/event-triggers.md).
        step(diagnostics) { tasks.get().forgetOrphanTokens() }
    }
}

/** One thing started: if it fails, that goes to Diagnostics and the ones after it still start. */
private inline fun step(diagnostics: dagger.Lazy<DiagnosticsRepository>, start: () -> Unit) {
    runCatchingCancellable(start).onFailure { e ->
        Log.w("Locus", "Something Locus starts with failed", e)
        runCatching { diagnostics.get().recordError(e) }
    }
}
