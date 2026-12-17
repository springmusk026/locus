package dev.locus.feature.workspace.linux

import dev.locus.core.data.linux.LinuxPackage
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
}
