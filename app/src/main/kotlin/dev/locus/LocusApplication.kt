package dev.locus

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.StrictMode
import android.util.Log
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import dagger.hilt.android.HiltAndroidApp
import dev.locus.core.linux.ProcIsolation
import dev.locus.core.data.diagnostics.CrashRecorder
import javax.inject.Inject

@HiltAndroidApp
class LocusApplication : Application(), Configuration.Provider {
    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var start: AppStart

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
        // Lock Locus first, then everything else off the main thread (docs/design/app-start.md, "What starts when").
        start.start(this, rescheduleTasks)
    }

    // Scheduled-task workers get their dependencies from Hilt.
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()
}
