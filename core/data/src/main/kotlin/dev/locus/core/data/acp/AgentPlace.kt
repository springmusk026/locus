package dev.locus.core.data.acp

import dev.locus.core.model.AppSettings

/**
 * Where a new chat with an agent runs (docs/design/external-agents.md, "Where an agent runs"): on the phone ([hostId]
 * null), or on an SSH machine in [folder]; null there: the folder the chat's project is linked to.
 */
data class AgentPlace(val hostId: String? = null, val folder: String? = null) {
    /** The folder a session starts in here for [projectId], whose folder on the phone is [phoneFolder] (blank: the whole workspace). Throws as [machineFolder]. */
    internal fun sessionFolder(s: AppSettings, projectId: String?, phoneFolder: String?): String =
        if (hostId == null) ExternalWhere.Phone(phoneFolder.orEmpty()).cwd else machineFolder(s, projectId, hostId, folder)

    companion object {
        val PHONE = AgentPlace()
        private const val MAX_PATH = 4_096

        /**
         * [path] as a session's folder on a machine: absolute, without a trailing slash, `.`, `..` or control characters;
         * null when it isn't one, or is the whole disk.
         */
        fun cleanFolder(path: String): String? {
            val parts = path.split('/').filter { it.isNotEmpty() }
            val valid = path.startsWith('/') && path.length <= MAX_PATH && path.none { it.isISOControl() } &&
                parts.isNotEmpty() && parts.none { it == "." || it == ".." }
            return if (valid) parts.joinToString("/", prefix = "/") else null
        }

        /**
         * The folder an agent works in on machine [hostId]: [folder] when one was picked, else [projectId]'s there.
         * Throws [AgentRefusedException] when there's none, or the machine is gone from Settings.
         */
        internal fun machineFolder(s: AppSettings, projectId: String?, hostId: String, folder: String?): String {
            val known = folder == null || s.sshHosts.any { it.id == hostId }
            val found = when {
                folder == null -> projectId?.let { s.projectRemotes[it] }?.takeIf { it.hostId == hostId }?.folder
                known -> cleanFolder(folder)
                else -> null
            }
            return found ?: throw AgentRefusedException(
                when {
                    folder == null -> "The project isn't linked to that machine."
                    known -> "That isn't a folder an agent can work in."
                    else -> "That machine isn't in Settings → SSH machines any more."
                },
            )
        }
    }
}
