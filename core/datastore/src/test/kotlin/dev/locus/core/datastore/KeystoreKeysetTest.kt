package dev.locus.core.datastore

import com.google.crypto.tink.Aead
import com.google.crypto.tink.InsecureSecretKeyAccess
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.subtle.Hex
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Tink's unencrypted fallback is never accepted, and nothing unencrypted is kept because of it. */
class KeystoreKeysetTest {
    init {
        AeadConfig.register()
    }

    private val prefs = mutableMapOf<String, String>()
    private val keysetPrefs = object : KeysetPrefs {
        override fun get(name: String) = prefs[name]
        override fun edit(changes: Map<String, String?>): Boolean {
            changes.forEach { (k, v) -> if (v == null) prefs.remove(k) else prefs[k] = v }
            return true
        }
    }

    private fun newHandle(): KeysetHandle = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))

    private fun aeadOf(handle: KeysetHandle): Aead = handle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)

    private fun cleartext(handle: KeysetHandle): String =
        Hex.encode(TinkProtoKeysetFormat.serializeKeyset(handle, InsecureSecretKeyAccess.get()))

    private fun encrypted(handle: KeysetHandle, master: Aead): String =
        Hex.encode(TinkProtoKeysetFormat.serializeEncryptedKeyset(handle, master, ByteArray(0)))

    /** Stands in for AndroidKeysetManager.Builder: like Tink, writes [writes] when no keyset is stored. */
    private inner class Managers(val usingKeystore: Boolean, val aead: Aead, val writes: String? = null) : KeysetManagerFactory {
        var builds = 0
        var aeadCalls = 0

        override fun build(keysetName: String, alias: String): KeysetManager {
            builds++
            if (prefs[keysetName] == null && writes != null) prefs[keysetName] = writes
            return object : KeysetManager {
                override val usingKeystore = this@Managers.usingKeystore
                override fun aead(): Aead = aead.also { aeadCalls++ }
            }
        }
    }

    @Test
    fun `a Keystore that isn't used is refused, and the keyset Tink just wrote unencrypted is removed`() {
        val handle = newHandle()
        prefs["other"] = "kept"
        val managers = Managers(usingKeystore = false, aead = aeadOf(handle), writes = cleartext(handle))
        assertFailsWith<KeystoreUnavailableException> { openKeystoreKeyset(keysetPrefs, NAME, ALIAS, managers) }
        assertEquals(1, managers.builds)
        assertEquals(0, managers.aeadCalls)
        assertFalse(NAME in prefs)
        assertEquals(mapOf("other" to "kept"), prefs)
    }

    @Test
    fun `a Keystore that isn't used leaves a stored encrypted keyset alone`() {
        val stored = encrypted(newHandle(), aeadOf(newHandle()))
        prefs[NAME] = stored
        val managers = Managers(usingKeystore = false, aead = aeadOf(newHandle()))
        assertFailsWith<KeystoreUnavailableException> { openKeystoreKeyset(keysetPrefs, NAME, ALIAS, managers) }
        assertEquals(stored, prefs[NAME])
    }

    @Test
    fun `a keyset stored unencrypted is refused as lost, before Tink runs, and left as it is`() {
        val stored = cleartext(newHandle())
        prefs[NAME] = stored
        // Tink can report the Keystore in use even while it reads the keyset unencrypted.
        val managers = Managers(usingKeystore = true, aead = aeadOf(newHandle()))
        val e = assertFailsWith<CleartextKeysetException> { openKeystoreKeyset(keysetPrefs, NAME, ALIAS, managers) }
        assertEquals(0, managers.builds)
        assertEquals(0, managers.aeadCalls)
        assertEquals(stored, prefs[NAME])
        assertEquals(KeyFailure.PERMANENT, classifyKeyFailure(e))
    }

    @Test
    fun `an encrypted keyset under the Keystore opens`() {
        val handle = newHandle()
        prefs[NAME] = encrypted(handle, aeadOf(newHandle()))
        assertFalse(isCleartextKeyset(prefs.getValue(NAME)))
        val managers = Managers(usingKeystore = true, aead = aeadOf(handle))
        val aead = openKeystoreKeyset(keysetPrefs, NAME, ALIAS, managers)
        val ad = "ad".encodeToByteArray()
        assertContentEquals("secret".encodeToByteArray(), aeadOf(handle).decrypt(aead.encrypt("secret".encodeToByteArray(), ad), ad))
        assertEquals(1, managers.builds)
    }

    @Test
    fun `a new keyset under the Keystore is kept`() {
        val handle = newHandle()
        val written = encrypted(handle, aeadOf(newHandle()))
        openKeystoreKeyset(keysetPrefs, NAME, ALIAS, Managers(usingKeystore = true, aead = aeadOf(handle), writes = written))
        assertEquals(written, prefs[NAME])
    }

    @Test
    fun `only a readable plain keyset counts as unencrypted`() {
        assertTrue(isCleartextKeyset(cleartext(newHandle())))
        assertFalse(isCleartextKeyset("not hex"))
        assertFalse(isCleartextKeyset(""))
        assertFalse(isCleartextKeyset("00ff"))
    }

    @Test
    fun `the refusals are classified`() {
        assertEquals(KeyFailure.PERMANENT, classifyKeyFailure(CleartextKeysetException(NAME)))
        assertEquals(KeyFailure.UNKNOWN, classifyKeyFailure(KeystoreUnavailableException(NAME)))
    }

    private companion object {
        const val NAME = "keyset"
        const val ALIAS = "alias"
    }
}
