package dev.locus.core.linux

import dev.locus.core.model.FileTrees
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.io.File

/**
 * [LinuxEnvironment]'s update and reinstall (docs/design/linux-setup.md, "Updates keep your home"): a
 * new image unpacked beside the system, swapped in by [SystemCarry] with the home kept, and an update
 * that stopped put back in order. The environment's own steps come in as functions: [stopAll] (what runs
 * in Linux), [fetch] and [unpack] (the checked download and the safe unpack), [configure] (the files Locus
 * manages in the system) and [initialStatus]. Callers hold the environment's install lock and run on IO.
 */
internal class SystemReplace(
    private val base: File,
    private val files: SystemFiles,
    private val status: MutableStateFlow<LinuxStatus>,
    private val stopAll: suspend () -> Unit,
    private val fetch: suspend (File) -> Unit,
    private val unpack: suspend (File, File) -> Unit,
    private val configure: () -> Unit,
    private val initialStatus: () -> LinuxStatus,
) {
    /** On start, before anything runs in Linux: [recover], then the trash emptied off the calling thread. */
    fun onStart() {
        runCatching { recover() }.onFailure { runCatching { android.util.Log.w("Locus/Linux", "Couldn't finish the last Linux update", it) } }
        files.emptyTrashLater()
    }

    /** Finishes an update that stopped ([SystemCarry.recover]): the swap, then the files Locus manages and the marker. */
    fun recover() {
        SystemCarry.recover(base) { finishSwap(it) }
    }

    /**
     * Before a fresh install of [release]: finishes an update left halfway, and says whether an install
     * is still needed. A system with a marker is there already (Ready); one with no marker but something in
     * its home is carried into the new image like an update, never unpacked over. False when it's done.
     */
    suspend fun needsFreshInstall(release: String): Boolean {
        if (base.isDirectory) recover()
        val rootfs = File(base, SystemCarry.CURRENT)
        return when {
            files.markers().isNotEmpty() && FileTrees.exists(rootfs) -> {
                status.value = LinuxStatus.Ready
                false
            }
            CarryFiles.hasUserData(rootfs) -> {
                replace(files.orphanJournal(files.installedVersion(release) ?: release, release), release)
                false
            }
            else -> true
        }
    }

    /**
     * [LinuxEnvironment.replaceSystem]: an earlier update that stopped is finished first, and one that
     * can't be is never written over.
     */
    suspend fun replaceChecked(plan: SystemCarry.Journal, release: String): SystemCarry.Journal {
        (status.value as? LinuxStatus.Unavailable)?.let { throw EngineStateException(it.reasonText, it.reason) }
        recover()
        if (files.swapUnderWay()) {
            throw EngineStateException(EngineText.Res(R.string.linux_error_update_unfinished), "Linux's last update stopped partway and couldn't be finished. Try again.")
        }
        return replace(plan, release)
    }

    private suspend fun replace(plan: SystemCarry.Journal, release: String): SystemCarry.Journal {
        val archive = File(base, "rootfs.tar.gz")
        val staged = File(base, SystemCarry.STAGED)
        var swapping = false
        var finished = false
        try {
            // Nothing new starts in the old system from here (the status isn't Ready); what runs in it stops.
            status.value = LinuxStatus.Installing("Downloading Alpine Linux $release", null, EngineText.Res(R.string.linux_status_downloading, release))
            stopAll()
            SystemCarry.Journal.write(base, plan.copy(step = SystemCarry.Step.PLANNED))
            fetch(archive)
            currentCoroutineContext().ensureActive()
            unpack(archive, staged)
            archive.delete()
            files.recordBaseWorld(staged)
            currentCoroutineContext().ensureActive()
            SystemCarry.Journal.write(base, plan.copy(step = SystemCarry.Step.SWAPPING))
            swapping = true
            // A few renames: not stopped halfway by a cancel.
            val swapped = withContext(NonCancellable) {
                SystemCarry.swap(base, plan).also { finishSwap(it); SystemCarry.Journal.write(base, it) }
            }
            status.value = LinuxStatus.Ready
            finished = true
            runCatching { SystemCarry.emptyTrash(base) }
            return swapped
        } finally {
            if (!finished) {
                archive.delete()
                // Before the swap the old system is untouched; after it started, the next start (or this) finishes it.
                if (!swapping) runCatching { SystemCarry.abandon(base) } else runCatching { recover() }
                status.value = initialStatus()
            }
        }
    }

    /** After a swap: Locus's own files in the new system, and its release's marker in place of the old one's. */
    private fun finishSwap(journal: SystemCarry.Journal) {
        configure()
        files.mark(journal.to)
    }
}
