package dev.locus.feature.settings

import android.content.res.Resources
import dev.locus.core.designsystem.joinSentences
import dev.locus.core.model.AppSettings
import dev.locus.core.model.BackupUse

/**
 * How many projects and chats narrow the backup models (docs/design/fallbacks.md, "Per project and chat"), as the
 * settings show it: for the privacy map's backup line and Settings → Models. [offProjects] and [offChats] use no
 * backup at all, so a backup provider really isn't used there. [sameProjects] and [sameChats] use one only for chats
 * already on its provider; which provider a project's chats are on isn't in the settings, so the map says that and
 * no more.
 */
data class BackupScopes(val offProjects: Int = 0, val offChats: Int = 0, val sameProjects: Int = 0, val sameChats: Int = 0) {
    val isEmpty: Boolean get() = offProjects + offChats + sameProjects + sameChats == 0

    companion object {
        fun of(settings: AppSettings): BackupScopes = BackupScopes(
            offProjects = settings.projectBackupUse.count { it.value == BackupUse.NONE },
            offChats = settings.chatBackupUse.count { it.value == BackupUse.NONE },
            sameProjects = settings.projectBackupUse.count { it.value == BackupUse.SAME_PROVIDER },
            sameChats = settings.chatBackupUse.count { it.value == BackupUse.SAME_PROVIDER },
        )
    }
}

/** "2 projects and 1 chat", "1 chat"; null for none of either. */
internal fun projectsAndChats(resources: Resources, projects: Int, chats: Int): String? {
    val parts = listOfNotNull(
        projects.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.settings_backup_scope_projects, it, it) },
        chats.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.settings_backup_scope_chats, it, it) },
    )
    return parts.reduceOrNull { a, b -> resources.getString(R.string.settings_backup_scope_and, a, b) }
}

/**
 * What a backup provider's row on the privacy map adds: "Backup, not in 2 projects and 1 chat", and "Backup in
 * 1 project only for chats on Anthropic". Empty when nothing narrows the list.
 */
internal fun backupScopeLines(resources: Resources, scopes: BackupScopes, provider: String): List<String> = listOfNotNull(
    projectsAndChats(resources, scopes.offProjects, scopes.offChats)?.let { resources.getString(R.string.settings_privacy_backup_not_in, it) },
    projectsAndChats(resources, scopes.sameProjects, scopes.sameChats)?.let { resources.getString(R.string.settings_privacy_backup_same_only, it, provider) },
)

/** Settings → Models' line under the backup models: that projects and chats can narrow them, and how many do. */
internal fun backupScopeNote(resources: Resources, scopes: BackupScopes): String {
    val count = projectsAndChats(resources, scopes.offProjects + scopes.sameProjects, scopes.offChats + scopes.sameChats)
    val first = resources.getString(R.string.settings_models_backup_scope)
    return count?.let { resources.joinSentences(listOf(first, resources.getString(R.string.settings_models_backup_scope_count, it))) } ?: first
}
