package dev.locus.core.data.backup

import dev.locus.core.model.AppSettings
import java.io.File
import java.io.FileOutputStream

/**
 * The permissions in a staged backup: [summary] for the preview, read before anything is asked, and [apply] once the
 * user has confirmed (docs/design/backup.md, "Permissions in a backup"). What the backup said is kept from the first
 * look, so a restore that failed can be tried again with the other choice.
 */
internal class RestoredPermissions(private val staged: File, private val tasks: RestoredTasks = RestoredTasks()) {
    private val settingsFile = File(staged, BackupArchive.SETTINGS_ENTRY)
    private val database = File(staged, BackupArchive.DATABASE_ENTRY)
    private val hasSettings = settingsFile.isFile
    private val settings = if (hasSettings) BackedUpSettings.read(settingsFile.readText()) else null
    private val tasksOn = tasks.on(database)

    val summary = BackupPermissions(
        items = BackupPermissions.of(settings?.settings ?: AppSettings(), tasks = tasksOn.size),
        unknown = settings?.unknown == true,
        settingsUnreadable = hasSettings && settings == null,
    )

    /**
     * Writes the staged settings and tasks as they are to be restored: with the permissions only when [granted]. Settings
     * that couldn't be read go, so this phone's stay. [change] is made to the settings either way.
     */
    fun apply(granted: Boolean, change: (AppSettings) -> AppSettings = { it }) {
        when {
            settings != null -> write(settings.json { change(if (granted) it else BackupPermissions.held(it)) })
            hasSettings -> check(settingsFile.delete() || !settingsFile.exists()) { "Settings that can't be read couldn't be left out" }
        }
        if (granted) tasks.release(database, tasksOn) else tasks.hold(database)
    }

    private fun write(text: String) {
        val tmp = File(settingsFile.path + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(text.encodeToByteArray())
            out.fd.sync()
        }
        check(tmp.renameTo(settingsFile)) { "Could not write the restored settings" }
    }
}
