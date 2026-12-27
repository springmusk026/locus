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
    }.getOrNull()?.takeIf { it.timestamp >= since }?.let { exitCause(it.reason, it.status, it.description) }
}

/**
 * What an exit record says about the engine. A native crash is the engine's (the step in the marker was
 * running native code); a kill for memory, including Android 17's Memory Limiter ([isMemoryLimiterExit]),
 * isn't the backend's fault but is told; a bare SIGKILL could be the kernel's out-of-memory killer or a
 * vendor's task killer, so it is unknown; the user, an update, a Java crash, an ANR (the engine runs off
 * the main thread), a plain SIGTERM or any other reason aren't the engine. [description] is
 * `ApplicationExitInfo.getDescription()`, which may be null.
 */
internal fun exitCause(reason: Int, status: Int, description: String? = null): ExitCause = when {
    isMemoryLimiterExit(reason, description) -> ExitCause.MEMORY
    else -> when (reason) {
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
}

/**
 * Whether an exit record is Android 17's Memory Limiter, which kills an app over its per-app memory limit
 * (after swapping its pages to zRAM). From Android 17 QPR2 (API 37.2) the reason is
 * `REASON_MEMORY_LIMITER` (17); on Android 17.0 and QPR1 (API 37.0, 37.1) it is `REASON_OTHER` with
 * "MemoryLimiter:AnonSwap" in the description, whose format Android doesn't promise to keep, so only the
 * "MemoryLimiter" token is matched. [REASON_ANOMALY] isn't documented as memory.
 * Sources, read 2026-12-20:
 * - https://developer.android.com/reference/android/app/ApplicationExitInfo
 * - https://developer.android.com/about/versions/17/behavior-changes-all ("App memory limits")
 * - https://android-developers.googleblog.com/2026/08/app-broader-memory-limits.html
 */
fun isMemoryLimiterExit(reason: Int, description: String?): Boolean =
    reason == REASON_MEMORY_LIMITER ||
        (reason == ApplicationExitInfo.REASON_OTHER && description?.contains(MEMORY_LIMITER_TOKEN) == true)

/** `ApplicationExitInfo.REASON_MEMORY_LIMITER`, added in API 37.2: compileSdk 37 doesn't have the constant yet. */
const val REASON_MEMORY_LIMITER = 17

/**
 * `ApplicationExitInfo.REASON_ANOMALY`, added in API 37.2 (compileSdk 37 doesn't have the constant yet): "Application
 * process violated a system resource anomaly rule and was terminated." Android doesn't say which resources or rules, so
 * Diagnostics shows it as it is, and [exitCause] doesn't count it as the engine's fault.
 * https://developer.android.com/reference/android/app/ApplicationExitInfo#REASON_ANOMALY, read 2026-12-27.
 */
const val REASON_ANOMALY = 18

private const val MEMORY_LIMITER_TOKEN = "MemoryLimiter"

private const val SIGKILL = 9

/** SIGILL, SIGTRAP, SIGABRT, SIGBUS, SIGFPE, SIGSEGV: what a crash in native code dies of. */
private val CRASH_SIGNALS = setOf(4, 5, 6, 7, 8, 11)
