package dev.locus.core.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import dev.locus.core.model.AutoBackupSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import java.io.File

/**
 * Automatic backups' settings and last run ([AutoBackupSettings]), in their own DataStore file
 * ([FILE_NAME]). A backup only carries settings.json, so this file never travels with one.
 */
class AutoBackupStore(private val store: DataStore<AutoBackupSettings>) {
    val settings: Flow<AutoBackupSettings> get() = store.data

    suspend fun current(): AutoBackupSettings = store.data.first()

    suspend fun update(transform: (AutoBackupSettings) -> AutoBackupSettings): AutoBackupSettings = store.updateData(transform)

    companion object {
        const val FILE_NAME = "auto_backup.json"

        /** A store in [file]; an unreadable file starts over from the defaults (automatic backups off). */
        fun inFile(file: File, scope: CoroutineScope): AutoBackupStore = AutoBackupStore(
            DataStoreFactory.create(
                serializer = JsonSerializer(AutoBackupSettings.serializer(), AutoBackupSettings()),
                corruptionHandler = ReplaceFileCorruptionHandler { AutoBackupSettings() },
                scope = scope,
                produceFile = { file },
            ),
        )
    }
}
