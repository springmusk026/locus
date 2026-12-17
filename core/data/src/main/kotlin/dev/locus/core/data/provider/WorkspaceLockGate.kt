package dev.locus.core.data.provider

/**
 * Whether Lock Locus refuses a call to the workspace's documents provider (#541; docs/design/app-lock.md,
 * "The workspace in other apps"). While [locked], only Locus itself ([own]) and an app holding a grant
 * on the very document it names ([granted]: Open with, Share, one file picked while Locus was open) get
 * through. The system's document UI (the Files app, every app's file picker: [browsing], it holds
 * `MANAGE_DOCUMENTS`) is refused whatever it holds, and an app with a grant on the whole workspace (a
 * tree) has none on the document's own URI, so it gets nothing either. [locked] is asked only when it matters.
 */
internal object WorkspaceLockGate {
    /** How long a call waits for the lock's settings in a fresh process before counting as locked. */
    const val LOAD_MS = 2_000L

    const val MESSAGE = "Locus is locked. Open Locus and unlock it to see the workspace."

    fun refuses(own: Boolean, browsing: Boolean, granted: Boolean, locked: () -> Boolean): Boolean =
        !own && (browsing || !granted) && locked()
}
