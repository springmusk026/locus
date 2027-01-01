package dev.locus.core.data.restore

import dev.locus.core.agent.home.Connector

/**
 * The word a backup without keys and passwords writes in a connector file in place of what it left out (#709, #827),
 * so a restored connector shows where something has to be typed in again (docs/design/backup.md).
 */
object LeftOutOfBackup {
    const val MARKER = "REMOVED"

    /** Whether [local]'s command or an argument has something a backup left out. */
    fun inCommand(local: Connector.Local): Boolean = (listOf(local.command) + local.args).any { MARKER in it }
}
