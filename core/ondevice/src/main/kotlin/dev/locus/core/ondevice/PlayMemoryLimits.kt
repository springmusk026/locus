package dev.locus.core.ondevice

/**
 * Google Play's memory limits for this phone (#658). From 2027-02-15 Play's core vital "Memory usage (Anonymous
 * RSS + Swap)" counts a bad-behaviour day when an app's daily P90 over a rolling 7 days, on Android 13 and later,
 * is above the limit for the phone's RAM tier and the app's process state. Anonymous memory is what isn't backed by
 * a file: the Java heap, the native heap, thread stacks and anonymous mmap. Clean file-backed mmap isn't counted by
 * Play's metric, and neither are `Bitmap.Config.HARDWARE` pixels (graphics memory). That is this metric only:
 * Android's own memory limits count resident file cache too (#772).
 *
 * The vitals put a process in a state by its `oom_score_adj`: 0–199 is foreground, 200–249 is "user-perceived
 * services" (where `AgentService`, a foreground service, runs screen-off), 250–699 and 800–899 are background.
 * Cached processes have no limit. The user-perceived and background limits are the same in every tier, so
 * [Limits.backgroundBytes] stands for both.
 *
 * Sources: developer.android.com/topic/performance/vitals,
 * developer.android.com/google/play/vitals/memory-usage, support.google.com/googleplay/android-developer/answer/18852573.
 */
object PlayMemoryLimits {
    /** A tier's limits in bytes, 1 GB being 1024 MB as Play counts it. */
    data class Limits(val foregroundBytes: Long, val backgroundBytes: Long)

    /** Bitmap memory limits (Android 16+): perceptible and background, and cached. Recorded here; nothing checks them. */
    const val BITMAP_BACKGROUND_BYTES = 200L * MIB
    const val BITMAP_CACHED_BYTES = 400L * MIB

    /** `ActivityManager.MemoryInfo.totalMem` from (inclusive) .. to (exclusive), in MB, and the tier's limits in GB. */
    private class Tier(val fromMb: Long, val toMb: Long, val foregroundGb: Double, val backgroundGb: Double)

    private val TIERS = listOf(
        Tier(3_200, 4_800, 2.00, 1.00),
        Tier(4_800, 6_800, 2.25, 1.25),
        Tier(6_800, 9_216, 2.25, 1.50),
        Tier(9_216, 14_336, 3.25, 1.75),
        Tier(14_336, 18_432, 4.25, 2.00),
    )

    /**
     * The limits for a phone whose `totalMem` is [totalBytes]; null outside the 4–16 GB tiers (below 3200 MB or from
     * 18432 MB, where Play sets none) and when the memory is unknown (0).
     */
    fun forTotal(totalBytes: Long): Limits? {
        val mb = totalBytes / MIB
        return TIERS.firstOrNull { totalBytes > 0 && mb >= it.fromMb && mb < it.toMb }?.let { Limits(gib(it.foregroundGb), gib(it.backgroundGb)) }
    }

    private fun gib(gb: Double): Long = (gb * GIB).toLong()
}

private const val MIB = 1024L * 1024
private const val GIB = 1024L * MIB
