package dev.locus.core.data.linux

import dev.locus.core.data.R
import dev.locus.core.data.mcp.LocalLaunch
import dev.locus.core.linux.CommandResult
import dev.locus.core.linux.EngineText
import dev.locus.core.linux.SystemCarry.Journal
import kotlinx.coroutines.CancellationException

/**
 * Installs apk packages again, for an update ([LinuxUpdater]) and for the packages screen's Missing
 * list ([LinuxSetup.reinstallPackages]): one `apk update`, then one `apk add` with every package (quick
 * when they're all there), and one by one when that fails, to say which didn't. Everything runs
 * through [LinuxOps.run], the command path every Linux command takes.
 */
internal class PackageInstaller(
    private val linux: LinuxOps,
    private val progress: (EngineText, Float?) -> Unit,
) {
    /** `apk update`: null when it worked, else why Alpine's servers couldn't be used (offline, timed out). */
    suspend fun refreshIndex(): EngineText? {
        progress(EngineText.Res(R.string.data_linux_phase_updating), null)
        val update = linux.run("apk update", timeoutMs = UPDATE_TIMEOUT_MS, maxChars = OUTPUT_CHARS)
        if (update.exitCode == 0) return null
        return EngineText.Res(
            when {
                update.timedOut -> R.string.data_linux_update_timed_out
                isLocked(update.output) -> R.string.data_linux_apk_locked
                else -> R.string.data_linux_update_unreachable
            },
        )
    }

    /**
     * Installs [packages], all at once and then one by one if that failed. [onResults] gets each
     * package's outcome as it's known (null: installed; else a [LinuxUpdateReport] reason): once for all
     * of them when the single `apk add` worked, otherwise once per package.
     */
    suspend fun install(packages: List<String>, onResults: (List<Pair<String, String?>>) -> Unit) {
        if (packages.isEmpty()) return
        progress(EngineText.Plural(R.plurals.data_linux_phase_reinstalling_packages, packages.size, packages.size), 0f)
        val all = linux.run(apkAdd(packages), timeoutMs = ALL_TIMEOUT_MS, maxChars = OUTPUT_CHARS)
        if (all.exitCode == 0) {
            onResults(packages.map { it to null })
            return
        }
        packages.forEachIndexed { i, p ->
            progress(EngineText.Res(R.string.data_linux_phase_reinstalling_package, p, i + 1, packages.size), i.toFloat() / packages.size)
            onResults(listOf(p to attempt(apkAdd(listOf(p)), PACKAGE_TIMEOUT_MS)))
        }
    }

    /** Runs [command]; null when it worked, else why it didn't (a [LinuxUpdateReport] reason). */
    suspend fun attempt(command: String, timeoutMs: Long): String? {
        val r = try {
            linux.run(command, timeoutMs = timeoutMs, maxChars = OUTPUT_CHARS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: java.io.IOException) {
            return e.message ?: e::class.simpleName.orEmpty()
        }
        return reason(r)
    }

    companion object {
        /** Why [r] failed, as a [LinuxUpdateReport] reason; null when it worked. */
        internal fun reason(r: CommandResult): String? = when {
            r.exitCode == 0 -> null
            r.timedOut -> LinuxUpdateReport.REASON_TIMED_OUT
            isLocked(r.output) -> LinuxUpdateReport.REASON_LOCKED
            "no such package" in r.output -> LinuxUpdateReport.REASON_MISSING
            else -> r.output.trim().lines().lastOrNull { it.isNotBlank() }?.trim()?.take(MAX_DETAIL) ?: "exit ${r.exitCode}"
        }

        /** Another apk held its database (a terminal's apk add, say): the package itself is fine. */
        internal fun isLocked(output: String) = "Unable to lock database" in output

        private fun apkAdd(names: List<String>) = "apk add --no-progress " + names.joinToString(" ") { LocalLaunch.shellQuote(it) }

        private const val UPDATE_TIMEOUT_MS = 5 * 60_000L
        private const val ALL_TIMEOUT_MS = 30 * 60_000L
        private const val PACKAGE_TIMEOUT_MS = 10 * 60_000L
        private const val OUTPUT_CHARS = 6_000
        private const val MAX_DETAIL = 200
    }
}

/**
 * The journal with [key] installed ([reason] null), or not and why. A lock error ([LinuxUpdateReport.REASON_LOCKED])
 * says nothing about the package, so the journal stays as it was and the package is still to install.
 */
internal fun Journal.record(key: String, reason: String?): Journal = when (reason) {
    null -> copy(done = (done + key).distinct(), failed = failed - key)
    LinuxUpdateReport.REASON_LOCKED -> this
    else -> copy(failed = failed + (key to reason))
}
