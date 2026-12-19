package dev.locus.core.data.linux

import dev.locus.core.linux.EngineText
import dev.locus.core.linux.SystemCarry
import dev.locus.core.linux.SystemCarry.Journal

/**
 * A package recorded as the user's own that isn't installed now (docs/design/linux-setup.md, "Updates
 * keep your home"), with why the last try failed, when one did.
 */
data class MissingPackage(val name: String, val failure: ReinstallFailure? = null)

/**
 * The packages screen's reinstall run: the [names] asked for, which came back ([done]) and which didn't
 * with why ([failed], [LinuxUpdateReport] reasons), and [error] when Alpine's servers couldn't be
 * reached (nothing was tried). [running] until it ends; the last run stays, so its reasons show after.
 */
data class PackageReinstallRun(
    val names: List<String>,
    val running: Boolean = true,
    val done: Set<String> = emptySet(),
    val failed: Map<String, String> = emptyMap(),
    val error: EngineText? = null,
) {
    /** Still waiting for its turn in this run. */
    fun busy(name: String): Boolean = running && name in names && name !in done && name !in failed
}

object MissingPackages {
    /**
     * Names recorded as the user's own that aren't installed now, in order: [world] (the user's entries
     * of the current `/etc/apk/world`, from `ApkWorld.added`), then the [journal]'s packages an update
     * hasn't put back (pending or failed). [installed] are the names and provides in apk's database
     * (`pkgconfig` is installed when pkgconf is), and [lastDone] what this session's reinstall put back.
     * A prefixed provide (`so:`, `cmd:`, `pc:`) counts only when the journal recorded it, never from
     * world alone; agents (`agent:` keys) aren't packages. The reason is the journal's, which every
     * run updates, else [lastFailed]'s (this session's last try, for packages no journal lists).
     */
    fun of(
        world: List<String>,
        journal: Journal?,
        installed: Set<String>,
        lastFailed: Map<String, String> = emptyMap(),
        lastDone: Set<String> = emptySet(),
    ): List<MissingPackage> {
        val update = journal?.takeIf(::isRecord)
        val recorded = update?.let { j -> j.pendingPackages + j.failed.keys.filterNot { it.startsWith(LinuxUpdateReport.AGENT_PREFIX) } }.orEmpty()
        val fromWorld = world.filterNot(::isProvide)
        return (fromWorld + recorded)
            .distinct()
            .filter { it !in installed && it !in lastDone }
            .map { name ->
                val reason = update?.failed?.get(name) ?: lastFailed[name]
                MissingPackage(name, reason?.let { ReinstallFailure.of(name, it) })
            }
    }

    /** A journal past the swap: its packages are the new system's to put back. */
    fun isRecord(journal: Journal): Boolean = journal.step == SystemCarry.Step.REINSTALLING || journal.step == SystemCarry.Step.DONE

    /** `so:libfoo.so.1`, `cmd:rg`, `pc:zlib`: what a package provides, not its name. */
    fun isProvide(name: String): Boolean = PROVIDE_PREFIXES.any { name.startsWith(it) }

    private val PROVIDE_PREFIXES = listOf("so:", "cmd:", "pc:")
}

/**
 * Installs missing packages again for [LinuxSetup.reinstallPackages], the same way an update does
 * ([PackageInstaller]), reporting each step to [onRun]. When an update's journal exists (or the one kept
 * after its summary was dismissed), each result for one of its packages goes into it too, so the Linux
 * card's summary and the Missing list agree. Runs under [LinuxSetup]'s lock, as every journal write does.
 */
internal class MissingReinstaller(
    private val linux: LinuxOps,
    progress: (EngineText, Float?) -> Unit,
    private val onRun: (PackageReinstallRun) -> Unit,
) {
    private val installer = PackageInstaller(linux, progress)

    suspend fun run(names: List<String>): PackageReinstallRun {
        var run = PackageReinstallRun(names)
        onRun(run)
        val unreachable = installer.refreshIndex()
        if (unreachable != null) {
            run = run.copy(running = false, error = unreachable)
            onRun(run)
            return run
        }
        installer.install(names) { results ->
            results.forEach { (name, reason) ->
                run = if (reason == null) run.copy(done = run.done + name, failed = run.failed - name) else run.copy(failed = run.failed + (name to reason))
            }
            onRun(run)
            record(results)
        }
        run = run.copy(running = false)
        onRun(run)
        return run
    }

    /**
     * Puts [results] into the update's journal (or the kept one), for the packages it lists; a live one
     * is done once nothing is left to try. apk's lock errors aren't the package's fault, so they aren't
     * recorded ([record]).
     */
    private fun record(results: List<Pair<String, String?>>) {
        val live = linux.updateJournal()?.takeIf(MissingPackages::isRecord)
        val journal = live ?: linux.keptUpdateJournal() ?: return
        var j = journal
        results.filter { (name, _) -> name in journal.packages }.forEach { (name, reason) -> j = j.record(name, reason) }
        if (j.step == SystemCarry.Step.REINSTALLING && j.pendingAgents.isEmpty() && j.pendingPackages.all { it in j.failed }) {
            j = j.copy(step = SystemCarry.Step.DONE)
        }
        if (j == journal) return
        if (live != null) linux.saveUpdateJournal(j) else linux.saveKeptUpdateJournal(j)
    }
}
