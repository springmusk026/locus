package dev.locus.core.data.backup

import android.content.Context
import android.net.Uri
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.locus.core.datastore.AutoBackupPassword
import dev.locus.core.datastore.AutoBackupStore
import javax.inject.Provider
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
internal object AutoBackupModule {
    @Provides
    @Singleton
    fun alerts(@ApplicationContext context: Context): AutoBackupAlerts = AutoBackupNotifier(context)

    @Provides
    @Singleton
    fun work(@ApplicationContext context: Context): AutoBackupWork = WorkManagerAutoBackupWork(context)

    @Provides
    fun runner(
        @ApplicationContext context: Context,
        store: AutoBackupStore,
        password: AutoBackupPassword,
        manager: Provider<BackupManager>,
        alerts: AutoBackupAlerts,
    ): AutoBackupRunner = AutoBackupRunner(
        store = store,
        password = password,
        // The manual backup's own code and format; base data only (no workspace, no saved keys).
        writer = { open, pw -> manager.get().backup(open, pw, BackupOptions()) { _, _ -> } },
        folders = { uri -> SafBackupFolder(context, Uri.parse(uri)) },
        busy = { manager.get().let { it.busy() || it.runActive() } },
        alerts = alerts,
    )

    @Provides
    @Singleton
    fun autoBackups(
        @ApplicationContext context: Context,
        store: AutoBackupStore,
        password: AutoBackupPassword,
        work: AutoBackupWork,
        alerts: AutoBackupAlerts,
    ): AutoBackups = AutoBackups(
        store = store,
        password = password,
        work = work,
        access = object : BackupFolderAccess {
            override fun take(uri: String): String? {
                val tree = Uri.parse(uri)
                if (!SafBackupFolder.takeAccess(context, tree)) return null
                return SafBackupFolder.displayName(context, tree) ?: tree.lastPathSegment?.substringAfterLast(':') ?: uri
            }

            override fun release(uri: String) = SafBackupFolder.releaseAccess(context, Uri.parse(uri))
        },
        alerts = alerts,
    )
}
