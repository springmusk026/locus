package dev.locus.core.data.provider

/**
 * Whether Lock Locus refuses a call to the workspace's documents provider (#541; docs/design/app-lock.md,
 * "The workspace in other apps"). Only browsing is refused: the system's document UI, which lists the
 * workspace in the Files app and in other apps' file pickers. An app that holds a grant for one file
 * (Open with, Share, a file picked while Locus was open) keeps it. [locked] is asked only for browsing.
 */
internal object WorkspaceLockGate {
    /** How long a call waits for the lock's settings in a fresh process before counting as locked. */
    const val LOAD_MS = 2_000L

    const val MESSAGE = "Locus is locked. Open Locus and unlock it to see the workspace."

    fun refuses(browsing: Boolean, locked: () -> Boolean): Boolean = browsing && locked()
}
