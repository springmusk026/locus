package dev.locus.core.linux

import dev.locus.core.agent.CallMachine
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.tools.RemoteBackend
import dev.locus.core.agent.tools.RemoteTarget

/** The machine this call's project runs on, as [dev.locus.core.agent.Tool.sendsOffPhone] reports it; null on the phone or when that can't be told. */
internal suspend fun RemoteBackend?.offPhone(): String? = this?.let { runCatching { it.target() }.getOrNull()?.alias }

/** What this call's project runs on, as [dev.locus.core.agent.Tool.runsOn] reports it; null when the machine it is set to was removed. */
internal suspend fun RemoteBackend?.machine(): CallMachine? = try {
    this?.target()?.let { CallMachine.Remote(it.hostId, it.alias, it.folder) } ?: CallMachine.Phone
} catch (_: ToolException) {
    null
}

/**
 * The line a routed result carries after its status line, so the agent knows where it ran (the tool's
 * description talks about Linux on the phone, and stays the same for the cached prefix).
 */
internal fun remoteNote(target: RemoteTarget, sync: String): String =
    "[Ran on ${target.alias} in ${target.folder}, not on the phone: it's the user's own machine with its own tools (not Alpine; don't use apk). " +
        "The project's files were synced there first and changes come back after. $sync]"
