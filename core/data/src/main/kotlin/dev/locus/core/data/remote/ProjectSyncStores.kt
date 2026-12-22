package dev.locus.core.data.remote

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The sync state files of one project in Locus's `remote-sync` folder ([RemoteExecution]): [main] for the machine
 * and folder the project is linked to, and [link] for a link in progress to another one. A link works on [link] so
 * that one cut off, or one that fails, leaves [main] as it was; it becomes [main] once the link succeeded.
 */
internal class ProjectSyncStores(dir: File, name: String) {
    val main = SyncStore(File(dir, "$name.json"))
    val link = SyncStore(File(dir, "$name.link.json"))

    /**
     * The store a sync of [hostId]'s [folder] works on, and its state: [main] if it is for that; else [link] if it is
     * (a link whose last step was cut off), which then becomes [main]; else [main], started afresh and saved, so a
     * journal written from it can be replayed.
     */
    fun open(hostId: String, folder: String): Pair<SyncStore, SyncState> {
        val state = main.load()
        if (state.isFor(hostId, folder)) return main to state
        if (link.load().isFor(hostId, folder)) promoteLink()
        val promoted = main.load()
        return main to if (promoted.isFor(hostId, folder)) promoted else main.save(SyncState(hostId, folder))
    }

    /** The store a link to [hostId]'s [folder] works on, and its state, as [open] but never touching [main] unless it is for that. */
    fun openForLink(hostId: String, folder: String): Pair<SyncStore, SyncState> {
        val state = main.load()
        if (state.isFor(hostId, folder)) return main to state
        val linking = link.load()
        return link to if (linking.isFor(hostId, folder)) linking else link.save(SyncState(hostId, folder))
    }

    /**
     * [link] becomes [main], with its journal if it has one. The old [main]'s journal is for another machine or
     * folder, so it could never be replayed onto the new state anyway.
     */
    fun promoteLink() {
        if (!link.file.isFile) return
        move(link.file, main.file)
        if (link.journalFile.isFile) move(link.journalFile, main.journalFile) else main.journalFile.delete()
        link.delete()
    }

    private fun move(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    fun delete() {
        main.delete()
        link.delete()
    }

    private fun SyncState.isFor(hostId: String, folder: String) = this.hostId == hostId && this.folder == folder
}
