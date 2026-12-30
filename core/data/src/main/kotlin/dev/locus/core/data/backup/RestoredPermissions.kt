package dev.locus.core.data.backup

import dev.locus.core.agent.home.StagedConnectors
import dev.locus.core.data.network.withoutProxySignIns
import dev.locus.core.model.AppSettings
import java.io.File
import java.io.FileOutputStream

/**
 * The permissions in a staged backup: [summary] for the preview, read before anything is asked, and [apply] once the
 * user has confirmed (docs/design/backup.md, "Permissions in a backup"). What the backup said is kept from the first
 * look, so a restore that failed can be tried again with the other choice.
 */
internal class RestoredPermissions(
    private val staged: File,
    /** This phone's own proxy passwords have their address; otherwise the backup's proxies come without a sign-in. */
    keepSignIns: Boolean = true,
    private val tasks: RestoredTasks = RestoredTasks(),
) {
    private val settingsFile = File(staged, BackupArchive.SETTINGS_ENTRY)
    private val database = File(staged, BackupArchive.DATABASE_ENTRY)
    private val connectors = StagedConnectors(File(staged, BackupArchive.AGENT_HOME))
    private val hasSettings = settingsFile.isFile
    private val read = if (hasSettings) BackedUpSettings.read(settingsFile.readText()) else null
    private val settings = read?.settings?.let { if (keepSignIns) it else it.withoutProxySignIns() }
    private val tasksOn = tasks.on(database)

    val summary = BackupPermissions(
        items = BackupPermissions.of(settings ?: AppSettings(), tasks = tasksOn.size, localConnectors = connectors.commands),
        unknown = read?.unknown == true,
        settingsUnreadable = hasSettings && read == null,
    )
    val signInsLeftOut = settings != read?.settings

    /**
     * Writes the staged settings, tasks and connectors as they are to be restored: with the permissions only when [granted].
     * Settings that couldn't be read go, so this phone's ([current]) stay. Either way a connector without a record of its
     * approved tools gets an empty one, so none of its tools is used before the user has approved it.
     */
    fun apply(granted: Boolean, current: AppSettings = AppSettings()) {
        val restored = settings?.let { if (granted) it else BackupPermissions.held(it) }
            // This phone's records are about its own connectors, not about the backup's of the same name.
            ?: current.takeIf { connectors.servers.isNotEmpty() }?.run { copy(mcpToolPins = mcpToolPins.copy(servers = mcpToolPins.servers - connectors.servers)) }
        when {
            restored != null -> write(BackedUpSettings.json(restored.copy(mcpToolPins = restored.mcpToolPins.awaiting(connectors.servers))))
            hasSettings -> check(settingsFile.delete() || !settingsFile.exists()) { "Settings that can't be read couldn't be left out" }
        }
        if (granted) {
            tasks.release(database, tasksOn)
            connectors.release()
        } else {
            tasks.hold(database)
            connectors.hold()
        }
    }

    private fun write(text: String) {
        settingsFile.parentFile?.mkdirs()
        val tmp = File(settingsFile.path + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(text.encodeToByteArray())
            out.fd.sync()
        }
        check(tmp.renameTo(settingsFile)) { "Could not write the restored settings" }
    }
}
