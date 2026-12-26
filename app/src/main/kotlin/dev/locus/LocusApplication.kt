package dev.locus

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.StrictMode
import android.util.Log
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import dagger.hilt.android.HiltAndroidApp
import dev.locus.core.data.backup.BackupManager
import dev.locus.core.data.integrity.PolicyIntegrity
import dev.locus.core.linux.ProcIsolation
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.diagnostics.CrashRecorder
import dev.locus.core.data.diagnostics.DiagnosticsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class LocusApplication : Application(), Configuration.Provider {
    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var backup: dagger.Lazy<BackupManager>
    @Inject lateinit var integrity: dagger.Lazy<PolicyIntegrity>
    @Inject lateinit var diagnostics: dagger.Lazy<DiagnosticsRepository>
    @Inject lateinit var connectorImages: dagger.Lazy<dev.locus.core.data.mcp.ConnectorImages>
    @Inject lateinit var chatDeleter: dagger.Lazy<dev.locus.core.data.repository.ChatDeleter>
    @Inject @ApplicationScope lateinit var scope: CoroutineScope
    @Inject lateinit var shortcuts: dagger.Lazy<dev.locus.core.data.shortcuts.ChatShortcuts>
    @Inject lateinit var telegramRemote: dagger.Lazy<dev.locus.core.data.integrations.TelegramRemoteHub>
    @Inject lateinit var widget: dagger.Lazy<dev.locus.widget.LocusWidgetUpdater>
    @Inject lateinit var agentHome: dagger.Lazy<dev.locus.core.agent.home.AgentHome>
    @Inject lateinit var updates: dagger.Lazy<dev.locus.core.data.updates.Updates>
    @Inject lateinit var autoBackups: dagger.Lazy<dev.locus.core.data.backup.AutoBackups>
    @Inject lateinit var linuxAutostart: dagger.Lazy<dev.locus.core.data.linux.LinuxAutostart>
    @Inject lateinit var temporaryChats: dagger.Lazy<dev.locus.core.data.repository.TemporaryChats>
    @Inject lateinit var runRetention: dagger.Lazy<dev.locus.core.data.tasks.RunRetention>
    @Inject lateinit var tasks: dagger.Lazy<dev.locus.core.data.tasks.TaskRepository>
    @Inject lateinit var reminders: dagger.Lazy<dev.locus.core.data.device.Reminders>
    @Inject lateinit var appLock: dev.locus.core.data.lock.AppLock
    @Inject lateinit var attention: dagger.Lazy<dev.locus.core.data.attention.AttentionNotifier>
    @Inject lateinit var finished: dagger.Lazy<dev.locus.core.data.attention.RunFinishedWatch>
    @Inject lateinit var shareCopies: dagger.Lazy<dev.locus.core.data.export.ShareCopies>
    @Inject lateinit var stagedDeletes: dagger.Lazy<dev.locus.feature.chat.StagedChatDeletes>

    private var rescheduleTasks = false

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // First, before any file is opened: Linux programs run as this app's uid, and without this
        // they could reach Locus's open files and memory through /proc/<pid> (docs/design/linux-isolation.md).
        if (!ProcIsolation.makeNotDumpable()) Log.w("Locus", "Couldn't make the process non-dumpable")
        // Workspace writes open with O_NOFOLLOW and check where the descriptor really is (/proc/self/fd),
        // so a folder a Linux program swaps for a link can't redirect them (docs/design/linux-isolation.md).
        dev.locus.core.model.NoFollowFiles.opener = dev.locus.core.linux.AndroidNoFollowOpener
        // Next, so a crash anywhere after this (a restore, Hilt, the first screen) is written to the
        // local diagnostics log before the process ends. Nothing is sent anywhere.
        CrashRecorder.install(base)
        // A confirmed restore is swapped in here, before any provider, Room or DataStore opens the files.
        rescheduleTasks = LocusStartup.beforeProviders(base)
    }

    override fun onCreate() {
        super.onCreate()
        // Debug builds log a share that hands out URI access without an explicit grant: Android 18 stops
        // granting it implicitly (docs/research/product-platform-2026.md, P3).
        if (BuildConfig.DEBUG && Build.VERSION.SDK_INT >= 37) {
            StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder(StrictMode.getVmPolicy()).detectImplicitUriPermissionGrant().penaltyLog().build())
        }
        // Debug builds log where an agent chat's opening time goes (steps and counts, no content): `adb logcat -s LocusAcp`.
        if (BuildConfig.DEBUG) dev.locus.core.data.acp.AcpTimings.sink = { line -> Log.d("LocusAcp", line) }
        LocusStartup.afterInjection(rescheduleTasks, backup, integrity, diagnostics, scope, connectorImages, chatDeleter)
        // Lock Locus follows the app in and out of the foreground (docs/design/app-lock.md). First, so the
        // first screen already knows whether it's locked.
        appLock.start()
        // The workspace in the Files app and other apps' pickers follows the lock too.
        dev.locus.core.data.provider.WorkspaceDocumentsProvider.followLock(this, appLock, scope)
        // Copies shared to other apps (cache/exports): those older than an hour are swept now, off the main thread, and all of
        // them go each time Locus locks (#683). A younger copy stays: another app may be reading it (#713).
        shareCopies.get().start(appLock, scope)
        // Pinned and recent chats as launcher and Direct Share shortcuts (docs/design/android-bridge.md).
        shortcuts.get().start()
        // One notification per approval, question, budget pause and coding agent's ask, whatever runs (docs/design/needs-you.md).
        attention.get().start()
        // "Finished" and "failed" for coding agents' turns, agent installs and downloads that end in the background.
        finished.get().start()
        // Approvals by Telegram button and remote mode, when the user turned them on (docs/design/telegram-remote.md).
        telegramRemote.get().start()
        // The home-screen widget follows the agent's status and the latest task result.
        widget.get().start()
        // Memory search: open the index now, rebuilding it from the notes if it's missing or stale.
        scope.launch(kotlinx.coroutines.Dispatchers.IO) { agentHome.get().openMemoryIndex() }
        // The opt-in update check's daily schedule follows its setting; nothing is fetched here (docs/design/updates.md).
        updates.get().start()
        // Automatic backups' schedule follows their setting (docs/design/backup.md, "Automatic backups").
        scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { autoBackups.get().start() } }
        // Chat deletes still in their undo window when the last process died, whatever opens Locus (docs/design/chat-selection.md, "The undo window").
        scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { stagedDeletes.get() } }
        // Linux services the user set to start when Locus opens, once it's on screen (docs/design/linux-health.md).
        linuxAutostart.get().start()
        // Reminder alarms again, in case Android dropped them (a force stop clears alarms; docs/design/phone-integrations.md).
        scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { reminders.get().rescheduleAll() } }
        // Temporary chats left from the last run are deleted (docs/design/temporary-chats.md). A moment
        // later, so a chat screen Android restores after the process was killed registers first and keeps its chat.
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            kotlinx.coroutines.delay(TEMPORARY_SWEEP_DELAY_MS)
            runCatching { temporaryChats.get().sweep() }
            // Camera photos a stopped process never attached (docs/design/android-bridge.md, "Composer").
            runCatching { dev.locus.feature.chat.CameraCapture.sweep(this@LocusApplication) }
            // Each task's old run chats past its "Keep task run chats" go too (docs/design/scheduled-runs.md, "Run chats").
            runCatching { runRetention.get().pruneAll() }
            // A task whose schedule has no work waiting gets it back (docs/design/scheduled-runs.md, "Between the answer
            // and WorkManager's record"). Not after a restore: BackupManager sets every schedule up again then.
            if (!rescheduleTasks) runCatching { tasks.get().repairSchedules() }
            // Access tokens of tasks deleted while the vault was closed (docs/design/event-triggers.md). Not right after a restore either.
            if (!rescheduleTasks) runCatching { tasks.get().forgetOrphanTokens() }
        }
    }

    private companion object {
        const val TEMPORARY_SWEEP_DELAY_MS = 10_000L
    }

    // Scheduled-task workers get their dependencies from Hilt.
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()
}
