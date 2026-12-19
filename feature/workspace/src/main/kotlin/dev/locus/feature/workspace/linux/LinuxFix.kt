package dev.locus.feature.workspace.linux

import dev.locus.core.data.linux.LinuxPackage
import dev.locus.core.data.linux.PackageReinstallRun
import dev.locus.core.data.linux.ReinstallFailure
import dev.locus.core.data.linux.ReinstallProblem
import dev.locus.core.model.FixRequest

/**
 * What the Linux card's failures say to "Fix with …" (docs/design/fix-with-agent.md): the texts the card shows,
 * already in the app's language. The draft is built and scrubbed from these when the user taps the action.
 */
internal object LinuxFix {
    /** Linux itself couldn't be installed: [reason] is what the card says. */
    fun setupFailed(what: String, reason: String) = FixRequest(FixRequest.Kind.LINUX_SETUP, what, log = reason)

    /**
     * The card's error after an operation: with packages that failed ([failed], each with apk's reason and last lines),
     * the `apk add` for them and their output; otherwise the error alone (an update, a repair).
     */
    fun operationFailed(what: String, error: String, failed: Map<LinuxPackage, String>): FixRequest =
        if (failed.isEmpty()) {
            FixRequest(FixRequest.Kind.LINUX_SETUP, what, log = error)
        } else {
            FixRequest(
                FixRequest.Kind.PACKAGES,
                what,
                command = "apk add --no-progress " + failed.keys.flatMap { it.apk }.joinToString(" "),
                log = (listOf(error) + failed.map { (p, detail) -> "${p.label}: $detail" }).joinToString("\n\n"),
            )
        }

    /**
     * The apk packages a reinstall ([run]) didn't put back, each with why: the ones that failed, or all
     * of them when apk update failed and none was tried (then without a reason of their own).
     */
    fun notBack(run: PackageReinstallRun): Map<String, String> = when {
        run.running -> emptyMap()
        run.failed.isNotEmpty() -> run.failed
        run.error != null -> run.names.filterNot { it in run.done }.associateWith { "" }
        else -> emptyMap()
    }

    /** apk packages that didn't come back ([failed], name to a journal reason): their `apk add`, and why each failed. */
    fun packagesFailed(what: String, error: String, failed: Map<String, String>): FixRequest = FixRequest(
        FixRequest.Kind.PACKAGES,
        what,
        command = "apk add --no-progress " + failed.keys.joinToString(" "),
        log = (listOf(error) + failed.mapNotNull { (name, reason) -> reason.takeIf { it.isNotEmpty() }?.let { "$name: ${why(ReinstallFailure.of(name, it))}" } }).joinToString("\n\n"),
    )

    /** The reason in apk's terms, for the agent (not shown in the app). */
    private fun why(f: ReinstallFailure): String = when (f.problem) {
        ReinstallProblem.Missing -> "no such package in this Alpine release"
        ReinstallProblem.TimedOut -> "timed out"
        ReinstallProblem.Locked -> "apk's database was locked by another apk command"
        ReinstallProblem.UnknownAgent, ReinstallProblem.Failed -> f.detail
    }
}
