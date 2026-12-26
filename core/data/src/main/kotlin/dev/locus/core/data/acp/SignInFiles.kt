package dev.locus.core.data.acp

import dev.locus.core.data.remote.SyncRules

/**
 * Key and sign-in files in Locus's Linux, which are never copied out of it for a chat to show ([AgentFileResolver]): what
 * a project sync leaves out as secret ([SyncRules]), and where the coding agents keep their sign-ins ([AgentCatalog]'s
 * credential checks).
 */
internal object SignInFiles {
    /** Whether [path] is one, by its name or a folder it's in. */
    fun matches(path: String): Boolean {
        val parts = path.split('/').filter { it.isNotEmpty() }
        val folders = parts.dropLast(1)
        val name = parts.lastOrNull().orEmpty()
        return SyncRules.isSecretName(name) || name.lowercase() in NAMES || folders.any { it in SyncRules.SECRET_DIRS } ||
            // Common names elsewhere, so only in the agent's own folder.
            folders.any { it in AGENT_FOLDERS } && AGENT_FILE.matches(name)
    }

    /** Whether a copy named [name], whose own path isn't known, may be one. */
    fun named(name: String): Boolean = SyncRules.isSecretName(name) || name.lowercase() in NAMES

    /** Codex's and OpenCode's `auth.json`, Antigravity's token file. */
    private val NAMES = setOf("auth.json", "antigravity-oauth-token")

    /** Copilot's `config.json`, and Kiro's database, which holds its sign-in. */
    private val AGENT_FOLDERS = setOf(".copilot", "kiro-cli")
    private val AGENT_FILE = Regex("config\\.json|data\\.sqlite3?.*")
}
