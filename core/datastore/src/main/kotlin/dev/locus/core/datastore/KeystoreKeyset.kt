package dev.locus.core.datastore

import android.content.Context
import android.content.SharedPreferences
import com.google.crypto.tink.Aead
import com.google.crypto.tink.InsecureSecretKeyAccess
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import com.google.crypto.tink.subtle.Hex
import java.security.GeneralSecurityException

/**
 * The stored keyset is a plain, unencrypted Tink keyset (Tink's fallback when the Keystore didn't work,
 * possibly written by an older version). Never used: the key is treated as lost ([KeyFailure.PERMANENT]).
 */
internal class CleartextKeysetException(keysetName: String) :
    GeneralSecurityException("The keyset \"$keysetName\" is stored unencrypted; it isn't used")

/**
 * Tink couldn't use the Android Keystore for the keyset and would have kept it unencrypted. Refused,
 * and nothing unencrypted is kept; tried again later ([KeyFailure.UNKNOWN]).
 */
internal class KeystoreUnavailableException(keysetName: String) :
    GeneralSecurityException("The Android Keystore couldn't wrap the keyset \"$keysetName\"")

/** What [openKeystoreKeyset] needs from Tink's AndroidKeysetManager (a final class). */
internal interface KeysetManager {
    /** Whether Tink wrapped the keyset with the Keystore key (AndroidKeysetManager.isUsingKeystore). */
    val usingKeystore: Boolean

    fun aead(): Aead
}

/** Builds the manager for the keyset stored under `keysetName`, wrapped by the Keystore key `alias`. */
internal fun interface KeysetManagerFactory {
    fun build(keysetName: String, alias: String): KeysetManager
}

/**
 * Opens a Keystore-wrapped Tink keyset, refusing Tink's unencrypted fallback. tink-java 1.24.0's
 * AndroidKeysetManager, when the Keystore key can't be made or used, writes a new keyset unencrypted
 * and reads a stored unencrypted one; neither is accepted here:
 * - A stored entry that parses as a plain keyset throws [CleartextKeysetException], before Tink runs. It
 *   is checked on the stored value because Tink can report the Keystore in use while it has fallen back
 *   to reading the keyset unencrypted. The entry is left as it is.
 * - A manager that isn't using the Keystore throws [KeystoreUnavailableException]; if the entry wasn't
 *   there before, the unencrypted keyset Tink just wrote is removed.
 */
internal fun openKeystoreKeyset(prefs: KeysetPrefs, keysetName: String, alias: String, managers: KeysetManagerFactory): Aead {
    val stored = prefs.get(keysetName)
    if (stored != null && isCleartextKeyset(stored)) throw CleartextKeysetException(keysetName)
    val manager = managers.build(keysetName, alias)
    if (!manager.usingKeystore) {
        if (stored == null) prefs.edit(mapOf(keysetName to null))
        throw KeystoreUnavailableException(keysetName)
    }
    return manager.aead()
}

/** Whether [stored] (SharedPrefKeysetWriter's hex) is a keyset Tink can read without a key. */
internal fun isCleartextKeyset(stored: String): Boolean = runCatching {
    TinkProtoKeysetFormat.parseKeyset(Hex.decode(stored), InsecureSecretKeyAccess.get())
}.isSuccess

/** [KeysetPrefs] over a SharedPreferences file; every edit is one commit. */
internal fun keysetPrefs(prefs: SharedPreferences): KeysetPrefs = object : KeysetPrefs {
    override fun get(name: String): String? = prefs.getString(name, null)
    override fun edit(changes: Map<String, String?>): Boolean = prefs.edit().apply {
        changes.forEach { (name, value) -> if (value == null) remove(name) else putString(name, value) }
    }.commit()
}

/** Tink's AndroidKeysetManager over the keysets in the SharedPreferences file [prefsName] (AES-256-GCM). */
internal class AndroidKeysetManagers(private val context: Context, private val prefsName: String) : KeysetManagerFactory {
    override fun build(keysetName: String, alias: String): KeysetManager {
        val manager = AndroidKeysetManager.Builder()
            .withSharedPref(context, keysetName, prefsName)
            .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
            .withMasterKeyUri("android-keystore://$alias")
            .build()
        return object : KeysetManager {
            override val usingKeystore: Boolean = manager.isUsingKeystore
            override fun aead(): Aead = manager.keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        }
    }
}
