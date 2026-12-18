package dev.locus.core.datastore

import android.content.Context
import androidx.datastore.dataStoreFile
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import java.security.KeyStore
import javax.inject.Singleton

/**
 * The saved automatic-backup password's key: a Tink keyset in its own SharedPreferences file
 * ([PREFS]), wrapped by its own Android Keystore key ([ALIAS]). Nothing is shared with the vault's
 * keyset or Keystore key, so a vault reset leaves it alone and the other way round.
 */
internal class KeystoreAutoBackupKey(private val context: Context) : AutoBackupKey {
    override fun aead(): Aead = AndroidKeysetManager.Builder()
        .withSharedPref(context, KEYSET_NAME, PREFS)
        .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
        .withMasterKeyUri("android-keystore://$ALIAS")
        .build()
        .keysetHandle
        .getPrimitive(RegistryConfiguration.get(), Aead::class.java)

    override fun reset() {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEYSET_NAME).commit()
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS) }
    }

    override fun exists(): Boolean? = runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(ALIAS) }.getOrNull()

    companion object {
        const val PREFS = "locus_auto_backup_tink"
        const val KEYSET_NAME = "locus_auto_backup_keyset"
        const val ALIAS = "locus_auto_backup_key"
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal object AutoBackupStoreModule {
    @Provides
    @Singleton
    fun autoBackupPassword(@ApplicationContext context: Context): AutoBackupPassword {
        AeadConfig.register()
        return StoredAutoBackupPassword(File(context.noBackupFilesDir, StoredAutoBackupPassword.FILE_NAME), KeystoreAutoBackupKey(context))
    }

    @Provides
    @Singleton
    fun autoBackupStore(@ApplicationContext context: Context): AutoBackupStore =
        AutoBackupStore.inFile(context.dataStoreFile(AutoBackupStore.FILE_NAME), CoroutineScope(SupervisorJob() + Dispatchers.IO))
}
