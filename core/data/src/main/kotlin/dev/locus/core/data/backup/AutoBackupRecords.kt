package dev.locus.core.data.backup

import dev.locus.core.model.AutoBackupSettings

/**
 * The most names kept per folder. A name stays recorded while it's missing from a listing (a synced folder may
 * list a file late), so a file the user deleted by hand would stay recorded for ever. The cap keeps the settings
 * file small; it is ten times the largest number to keep, so a name still needed for retention is never dropped.
 * A name that does drop off only means Locus leaves that file alone.
 */
const val MAX_RECORDED_PER_FOLDER = 100

/** The automatic backups this install made in [uri] (or was told to count). */
fun AutoBackupSettings.recordedIn(uri: String): Set<String> = recorded[uri].orEmpty().toSet()

/** [names] added to [uri]'s record: only automatic backup names, the newest [MAX_RECORDED_PER_FOLDER] kept. */
fun AutoBackupSettings.withRecorded(uri: String, names: Collection<String>): AutoBackupSettings {
    val all = (recorded[uri].orEmpty() + names).filter(AUTO_BACKUP_NAME::matches).distinct().sortedDescending()
    return copy(recorded = recorded + (uri to all.take(MAX_RECORDED_PER_FOLDER).sorted()))
}

/** [name] dropped from [uri]'s record, once its file is deleted. */
fun AutoBackupSettings.withoutRecorded(uri: String, name: String): AutoBackupSettings {
    val left = recorded[uri].orEmpty() - name
    return copy(recorded = if (left.isEmpty()) recorded - uri else recorded + (uri to left))
}

/**
 * Which of [listed] to delete after [written] was made: only names this install recorded in the folder count
 * ([recorded]), so a second phone backing up to the same folder never loses its backups to this one's number to
 * keep. [written] is never chosen and counts among the kept ([retentionVictims]).
 */
fun ownRetentionVictims(listed: List<String>, recorded: Set<String>, keep: Int, written: String): List<String> =
    retentionVictims(listed.filter { it in recorded || it == written }, keep, written)

/**
 * The automatic backups in [listed] this install has no record of in [uri]: older ones (from before records, or
 * from another phone). The file being written is never one of them.
 */
fun AutoBackupSettings.unrecordedIn(uri: String, listed: List<String>): List<String> {
    val mine = recordedIn(uri)
    return listed.filter { AUTO_BACKUP_NAME.matches(it) && it !in mine && it != writing }.distinct().sorted()
}
