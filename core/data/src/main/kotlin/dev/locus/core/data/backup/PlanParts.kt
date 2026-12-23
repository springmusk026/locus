package dev.locus.core.data.backup

import dev.locus.core.agent.home.AtomicTemps

/** The settings and agent-home parts of [BackupArchive.plan], cleaned in a backup without keys (#847). */
internal object PlanParts {
    /** The settings file, as a cleaned copy in a backup without keys (#847). */
    fun settings(sources: BackupSources): BackupArchive.Item? {
        val file = sources.settingsFile?.takeIf { it.isFile } ?: return null
        val item = BackupArchive.Item(BackupArchive.SETTINGS_ENTRY, file, file.length())
        return sources.cleaning?.let { SettingsCopy.clean(item, it) } ?: item
    }

    /**
     * Agent-home's files. Without the vault, keys in connector files stay out too, and so does a connector file that can't
     * be cleaned (ConnectorAddresses); with cleaning, every other text file goes as a cleaned copy (HomeCopies). Without the
     * temporary files a write cut short left (AtomicTemps): never part of agent-home, and not scrubbed.
     */
    fun home(sources: BackupSources): List<BackupArchive.Item> {
        val all = BackupFiles.tree(sources.agentHome, BackupArchive.AGENT_HOME, skip = { AtomicTemps.isTemp(it.relativeTo(sources.agentHome).path) })
        val withoutKeys = if (sources.vault == null) all.mapNotNull { ConnectorAddresses.withoutKeys(it) } else all
        return sources.cleaning?.let { HomeCopies.clean(withoutKeys, it) } ?: withoutKeys
    }
}
