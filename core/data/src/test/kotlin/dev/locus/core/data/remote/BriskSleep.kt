package dev.locus.core.data.remote

import java.io.File

/**
 * A `sleep` for the machine a test's scripts run on that takes a fifth of the time, so a test of the real scripts doesn't
 * spend most of its time in their pauses. They count their limits in pauses, not by a clock, so what they do, and after
 * how many looks, is the same. Fractions of a second stay as they are (the scripts poll with them while something ends),
 * and so does [WHOLE_FROM] and above: that is a program which just runs on.
 */
internal object BriskSleep {
    private const val WHOLE_FROM = 20

    private val SCRIPT = $$"""
        #!/bin/sh
        case $1 in *[!0-9]*) exec /bin/sleep "$1" ;; esac
        [ "$1" -lt $$WHOLE_FROM ] || exec /bin/sleep "$1"
        exec /bin/sleep "$(($1 / 5)).$(($1 % 5 * 2))"
    """.trimIndent() + "\n"

    /** Puts it in [folder]; what goes before the usual folders in the PATH, with its `:`. */
    fun before(folder: File): String {
        folder.mkdirs()
        val sleep = File(folder, "sleep")
        if (!sleep.exists()) sleep.writeText(SCRIPT)
        sleep.setExecutable(true)
        return folder.path + ":"
    }
}
