package dev.locus.core.data.backup

import dev.locus.core.agent.home.StagedConnectors
import dev.locus.core.data.mcp.McpPinning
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
        items = BackupPermissions.of(settings ?: AppSettings(), tasks = tasksOn.size, localConnectors = connectors.local.size),
        unknown = read?.unknown == true,
        settingsUnreadable = hasSettings && read == null,
    )
    val signInsLeftOut = settings != read?.settings

    /** The ids of the connectors [apply] left as drafts because they run a command. */
    var heldConnectors: Set<String> = emptySet()
        private set

    /**
     * Writes the staged settings, tasks and connectors as they are to be restored: with the permissions only when [granted].
     * Settings that couldn't be read go, so this phone's ([current]) stay. Either way a connector without a record of its
     * approved tools gets an empty one, so none of its tools is used before the user has approved it, an address that is
     * new to this [phone] waits for the user ([RestoredAddresses]), and a connector names keys of its own
     * ([RestoredConnectorKeys]). A local server this phone has just the same goes on as it is here, unless the backup
     * brings the workspace it runs in. With that workspace, one that uses a key saved here waits for a review even when [granted].
     */
    fun apply(granted: Boolean, phone: ThisPhone = ThisPhone()) {
        val current = phone.settings
        connectors.release()
        val keys = RestoredConnectorKeys(phone, connectors::all)
        connectors.change(keys::rebind)
        val workspace = File(staged, BackupArchive.WORKSPACE).isDirectory
        val same = if (workspace) emptyList() else connectors.active().mapNotNull(keys::here)
        val here = same.map { it.id }.toSet()
        val restored = settings?.let { RestoredAddresses(phone).bind(if (granted) it else BackupPermissions.held(it, current).approvedHere(here, current)) }
            // This phone's records are about its own connectors, not about the backup's of the same name.
            ?: current.takeIf { connectors.servers.isNotEmpty() }?.run { copy(mcpToolPins = (connectors.servers - here).fold(mcpToolPins, McpPinning::forget)) }
        when {
            restored != null -> write(BackedUpSettings.json(restored.copy(mcpToolPins = restored.mcpToolPins.awaiting(connectors.servers))))
            hasSettings -> check(settingsFile.delete() || !settingsFile.exists()) { "Settings that can't be read couldn't be left out" }
        }
        if (granted) tasks.release(database, tasksOn) else tasks.hold(database)
        val kept = if (granted) connectors.active().filter { it.isLocalMcp && !(workspace && keys.usesSavedKey(it)) } else same
        connectors.hold(kept, keys::rebind)
        heldConnectors = connectors.local - kept.map { it.id }.toSet()
    }

    /** With the tools of [servers] approved as this phone, which has just the same servers, has them. */
    private fun AppSettings.approvedHere(servers: Set<String>, current: AppSettings): AppSettings {
        val mine = current.mcpToolPins
        val pins = mcpToolPins.copy(
            servers = mcpToolPins.servers - servers + mine.servers.filterKeys { it in servers },
            restored = mcpToolPins.restored - servers + (mine.restored intersect servers),
            skills = mcpToolPins.skills - servers + mine.skills.filterKeys { it in servers },
        )
        return copy(mcpToolPins = pins)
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
