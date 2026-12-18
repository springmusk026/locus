package dev.locus.core.datastore

import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyStoreException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AutoBackupPasswordTest {
    @get:Rule val tmp = TemporaryFolder()

    init {
        AeadConfig.register()
    }

    private fun newAead(): Aead = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM")).getPrimitive(RegistryConfiguration.get(), Aead::class.java)

    /** A plain Tink AEAD standing in for the Keystore-wrapped keyset; [broken] makes opening it fail as the Keystore can. */
    private class TestKey(var aead: Aead) : AutoBackupKey {
        var broken = false
        var resets = 0
        val fresh: () -> Aead = { KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM")).getPrimitive(RegistryConfiguration.get(), Aead::class.java) }

        override fun aead(): Aead {
            if (broken) throw KeyStoreException("the key is gone")
            return aead
        }

        var exists: Boolean? = true
        override fun exists(): Boolean? = exists

        override fun reset() {
            resets++
            broken = false
            exists = true
            aead = fresh()
        }
    }

    private val file get() = File(tmp.root, StoredAutoBackupPassword.FILE_NAME)

    @Test fun `a saved password comes back, and the file holds no plaintext`() {
        val store = StoredAutoBackupPassword(file, TestKey(newAead()))
        assertEquals(AutoBackupPassword.Loaded.Missing, store.load())
        store.save("correct horse battery staple ü".toCharArray())
        val loaded = assertIs<AutoBackupPassword.Loaded.Present>(store.load())
        assertContentEquals("correct horse battery staple ü".toCharArray(), loaded.password)
        assertFalse("correct horse" in file.readBytes().decodeToString())
    }

    @Test fun `bound to its associated data`() {
        val aead = newAead()
        StoredAutoBackupPassword(file, TestKey(aead)).save("correct horse battery staple".toCharArray())
        assertContentEquals("correct horse battery staple".encodeToByteArray(), aead.decrypt(file.readBytes(), "locus auto backup password v1".encodeToByteArray()))
    }

    @Test fun `another key is KeyLost, never Present`() {
        StoredAutoBackupPassword(file, TestKey(newAead())).save("correct horse battery staple".toCharArray())
        assertEquals(AutoBackupPassword.Loaded.KeyLost, StoredAutoBackupPassword(file, TestKey(newAead())).load())
    }

    @Test fun `a damaged file is KeyLost`() {
        val key = TestKey(newAead())
        val store = StoredAutoBackupPassword(file, key)
        store.save("correct horse battery staple".toCharArray())
        val bytes = file.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1).toByte()
        file.writeBytes(bytes)
        assertEquals(AutoBackupPassword.Loaded.KeyLost, store.load())
    }

    @Test fun `a Keystore key that won't open is KeyLost, and saving again makes a new key`() {
        val key = TestKey(newAead())
        val store = StoredAutoBackupPassword(file, key)
        store.save("correct horse battery staple".toCharArray())
        key.broken = true
        key.exists = false // The Keystore key is gone, not just slow to answer.
        assertEquals(AutoBackupPassword.Loaded.KeyLost, store.load())
        store.save("a new long password".toCharArray())
        assertEquals(1, key.resets)
        assertContentEquals("a new long password".toCharArray(), assertIs<AutoBackupPassword.Loaded.Present>(store.load()).password)
    }

    @Test fun `a key stored unencrypted is KeyLost, and saving again makes a new key`() {
        val key = TestKey(newAead())
        val store = StoredAutoBackupPassword(file, key)
        store.save("correct horse battery staple".toCharArray())
        // The real classifier: an unencrypted keyset is lost even while the Keystore key exists.
        val refused = object : AutoBackupKey by key {
            override fun aead(): Aead = if (key.resets == 0) throw CleartextKeysetException("keyset") else key.aead()
        }
        val lost = StoredAutoBackupPassword(file, refused)
        assertEquals(AutoBackupPassword.Loaded.KeyLost, lost.load())
        lost.save("a new long password".toCharArray())
        assertEquals(1, key.resets)
        assertContentEquals("a new long password".toCharArray(), assertIs<AutoBackupPassword.Loaded.Present>(lost.load()).password)
    }

    @Test fun `clear forgets it`() {
        val store = StoredAutoBackupPassword(file, TestKey(newAead()))
        store.save("correct horse battery staple".toCharArray())
        store.clear()
        assertTrue(!file.exists())
        assertEquals(AutoBackupPassword.Loaded.Missing, store.load())
    }

    @Test fun `a passing Keystore failure is Unavailable, not KeyLost, and the password is still there after`() {
        val key = TestKey(newAead())
        StoredAutoBackupPassword(file, key).save("correct horse battery staple".toCharArray())
        key.broken = true
        // As classifyKeyFailure says for a locked device or a transient KeyStoreException.
        val store = StoredAutoBackupPassword(file, key) { KeyFailure.TEMPORARY }
        assertEquals(AutoBackupPassword.Loaded.Unavailable, store.load())
        key.broken = false
        assertIs<AutoBackupPassword.Loaded.Present>(store.load())
    }

    @Test fun `an unknown failure is Unavailable while the key exists, KeyLost once it's gone, KeyLost when permanent`() {
        val key = TestKey(newAead())
        StoredAutoBackupPassword(file, key).save("correct horse battery staple".toCharArray())
        key.broken = true
        assertEquals(AutoBackupPassword.Loaded.Unavailable, StoredAutoBackupPassword(file, key) { KeyFailure.UNKNOWN }.load())
        key.exists = null
        assertEquals(AutoBackupPassword.Loaded.Unavailable, StoredAutoBackupPassword(file, key) { KeyFailure.UNKNOWN }.load())
        key.exists = false
        assertEquals(AutoBackupPassword.Loaded.KeyLost, StoredAutoBackupPassword(file, key) { KeyFailure.UNKNOWN }.load())
        key.exists = true
        assertEquals(AutoBackupPassword.Loaded.KeyLost, StoredAutoBackupPassword(file, key) { KeyFailure.PERMANENT }.load())
    }
}
