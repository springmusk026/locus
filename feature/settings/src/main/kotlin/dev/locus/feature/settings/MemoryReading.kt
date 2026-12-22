package dev.locus.feature.settings

import android.content.res.Resources
import dev.locus.core.ondevice.PlayMemoryLimits
import dev.locus.core.ondevice.gguf.BackgroundMemoryWarning

/**
 * Settings → Diagnostics → Memory (#658): this process's anonymous memory now, what Google Play's memory vital counts
 * (RSS + swap), and Play's limits for this phone's RAM tier ([PlayMemoryLimits]).
 */
internal data class MemoryReading(
    /** RssAnon + VmSwap of this process in bytes, or null when /proc/self/status couldn't be read or lacks them. */
    val anonymousBytes: Long?,
    /** `ActivityManager.MemoryInfo.totalMem`, 0 when unknown. */
    val totalBytes: Long,
) {
    val limits: PlayMemoryLimits.Limits? get() = PlayMemoryLimits.forTotal(totalBytes)

    companion object {
        /**
         * This process's anonymous memory in bytes from the text of `/proc/self/status`: `RssAnon` (resident anonymous
         * pages) plus `VmSwap` (swapped out, zram on Android), both in kB. Null when either line is missing or garbled.
         */
        fun anonymousFromStatus(status: String): Long? {
            val anon = kilobytes(status, "RssAnon")
            val swap = kilobytes(status, "VmSwap")
            return if (anon == null || swap == null) null else (anon + swap) * KIB
        }

        private fun kilobytes(status: String, key: String): Long? =
            Regex("""^$key:\s+(\d+)\s+kB\s*$""", RegexOption.MULTILINE).find(status)?.groupValues?.get(1)?.toLongOrNull()

        private const val KIB = 1024L
    }
}

/**
 * The Memory row's subtitle lines: "412 MB now" (or that it couldn't be read, or "Reading…" while [reading] is null),
 * then Play's limits here, or that Play sets none for this memory size. No limits line while the phone's memory is
 * unknown.
 */
internal fun memoryLines(res: Resources, reading: MemoryReading?): List<String> {
    if (reading == null) return listOf(res.getString(R.string.settings_diagnostics_memory_reading))
    val now = reading.anonymousBytes?.let { res.getString(R.string.settings_diagnostics_memory_now, (it / MB).toString()) }
        ?: res.getString(R.string.settings_diagnostics_memory_unreadable)
    val limits = reading.limits
    val play = when {
        reading.totalBytes <= 0 -> null
        limits == null -> res.getString(R.string.settings_diagnostics_memory_no_limit)
        else -> res.getString(
            R.string.settings_diagnostics_memory_limits,
            BackgroundMemoryWarning.limitGb(limits.foregroundBytes),
            BackgroundMemoryWarning.limitGb(limits.backgroundBytes),
        )
    }
    return listOfNotNull(now, play)
}

/** Megabytes as Android's memory tools count them (1024 × 1024 bytes). */
private const val MB = 1024L * 1024
