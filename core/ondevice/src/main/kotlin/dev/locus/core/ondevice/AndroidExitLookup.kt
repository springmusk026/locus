// ApplicationExitInfo's REASON_* constants are inlined ints; they are only read on API 30+.
@file:android.annotation.SuppressLint("InlinedApi")

package dev.locus.core.ondevice

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build

/**
 * [ExitLookup] from Android's exit history (`ActivityManager.getHistoricalProcessExitReasons`, API 30+),
 * by process id. Below Android 11, or with no record for that process, the cause is [ExitCause.UNKNOWN].
 */
class AndroidExitLookup(private val context: Context) : ExitLookup {
    override fun cause(pid: Int, since: Long): ExitCause =
        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) recorded(pid, since) else null) ?: ExitCause.UNKNOWN

    /** The cause from that process's exit record, or null when there is none at or after [since]. */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun recorded(pid: Int, since: Long): ExitCause? = runCatching {
        context.getSystemService(ActivityManager::class.java)?.getHistoricalProcessExitReasons(context.packageName, pid, 1)?.firstOrNull()
    }.getOrNull()?.takeIf { it.timestamp >= since }?.let { exitCause(it.reason, it.status) }
}

/**
 * What an exit record says about the engine. A native crash is the engine's (the step in the marker was
 * running native code); a bare SIGKILL could be the kernel's out-of-memory killer or a vendor's task
 * killer, so it is unknown; the user, an update, a Java
 * crash, an ANR (the engine runs off the main thread) or a plain SIGTERM aren't the engine.
 */
internal fun exitCause(reason: Int, status: Int): ExitCause = when (reason) {
    ApplicationExitInfo.REASON_CRASH_NATIVE -> ExitCause.NATIVE_CRASH
    ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> ExitCause.MEMORY
    ApplicationExitInfo.REASON_SIGNALED -> when (status) {
        // The kernel's out-of-memory killer, or an OEM task killer: Android can't tell them apart.
        SIGKILL -> ExitCause.UNKNOWN
        in CRASH_SIGNALS -> ExitCause.NATIVE_CRASH
        else -> ExitCause.NOT_THE_ENGINE
    }
    else -> ExitCause.NOT_THE_ENGINE
}

private const val SIGKILL = 9

/** SIGILL, SIGTRAP, SIGABRT, SIGBUS, SIGFPE, SIGSEGV: what a crash in native code dies of. */
private val CRASH_SIGNALS = setOf(4, 5, 6, 7, 8, 11)
