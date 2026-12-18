package dev.locus.core.datastore

import dev.locus.core.model.IntegrityKeyUnavailableException
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The integrity key is replaced only when it's really gone (#535): a Keystore that fails for a moment keeps the key,
 * so the seals it made, and the permissions, connectors and endpoints they protect, still check out afterwards.
 */
class KeystoreHmacKeyTest {
    /** A Keystore holding one key per alias; [failReads] and [failMacs] make its next calls throw. */
    private class FakeKeystore : HmacKeystore {
        val keys = mutableMapOf<String, SecretKey>()
        var failReads = mutableListOf<Exception>()
        var failMacs = mutableListOf<Exception>()
        var deleted = 0
        var generated = 0
        var pauses = 0
        private var next: Byte = 1

        override fun get(alias: String): SecretKey? {
            failReads.removeFirstOrNull()?.let { throw it }
            return keys[alias]
        }
        override fun contains(alias: String) = alias in keys
        override fun delete(alias: String) {
            deleted++
            keys.remove(alias)
        }
        override fun generate(alias: String): SecretKey {
            generated++
            return SecretKeySpec(ByteArray(32) { next }, "HmacSHA256").also { next++; keys[alias] = it }
        }
        override fun mac(key: SecretKey, data: ByteArray): ByteArray {
            failMacs.removeFirstOrNull()?.let { throw it }
            return Mac.getInstance("HmacSHA256").apply { init(key) }.doFinal(data)
        }
        override fun pause() {
            pauses++
        }
    }

    private val data = "seal me".toByteArray()

    @Test
    fun `a Keystore that fails for a moment keeps the key and reports it as unavailable`() {
        val store = FakeKeystore()
        val sealed = KeystoreHmacKey("k", store).mac(data)
        assertEquals(1, store.generated)

        // A new process: keystore2 is busy for longer than one retry.
        val key = KeystoreHmacKey("k", store)
        store.failReads += List(4) { ProviderException("Keystore operation failed") }
        assertFailsWith<IntegrityKeyUnavailableException> { key.mac(data) }
        assertEquals(0, store.deleted)
        assertEquals(1, store.generated)
        assertTrue(store.pauses > 0)

        // Once it answers, the same key: what it sealed still checks out.
        store.failReads.clear()
        assertContentEquals(sealed, key.mac(data))
        assertFalse(key.createdThisRun())
    }

    @Test
    fun `a key that keeps failing without saying why is replaced in the end`() {
        // Below Android 13 a corrupted entry fails with an UnrecoverableKeyException that doesn't say it's permanent.
        // Before #535 such a key was replaced once; kept for good, it left permissions restricted and connectors,
        // skills and helpers unused in every later start.
        val store = FakeKeystore()
        val sealed = KeystoreHmacKey("k", store).mac(data)
        var now = 0L
        val key = KeystoreHmacKey("k", store) { now }
        store.failReads += List(100) { java.security.UnrecoverableKeyException("Failed to obtain information about key") }
        // For a while it's only unavailable: a busy Keystore must not cost the key.
        repeat(3) { assertFailsWith<IntegrityKeyUnavailableException> { key.mac(data) } }
        assertEquals(0, store.deleted)
        now += 61_000
        val replaced = key.mac(data)
        assertEquals(1, store.deleted)
        assertFalse(sealed.contentEquals(replaced))
        assertFalse(key.createdThisRun())
    }

    @Test
    fun `an answer in between starts the count again`() {
        val store = FakeKeystore()
        var now = 0L
        val key = KeystoreHmacKey("k", store) { now }
        key.mac(data)
        store.failMacs += List(4) { java.security.UnrecoverableKeyException("busy") }
        repeat(2) { assertFailsWith<IntegrityKeyUnavailableException> { key.mac(data) } }
        key.mac(data)
        now += 120_000
        store.failMacs += List(2) { java.security.UnrecoverableKeyException("busy") }
        assertFailsWith<IntegrityKeyUnavailableException> { key.mac(data) }
        assertEquals(0, store.deleted)
    }

    @Test
    fun `a failure using a loaded key that isn't permanent keeps it too`() {
        val store = FakeKeystore()
        val key = KeystoreHmacKey("k", store)
        val sealed = key.mac(data)
        store.failMacs += List(2) { InvalidKeyException("Keystore operation failed", ProviderException("System error")) }
        assertFailsWith<IntegrityKeyUnavailableException> { key.mac(data) }
        // keystore2 busy in Mac.init or doFinal, unwrapped.
        store.failMacs += List(2) { ProviderException("Keystore operation failed") }
        assertFailsWith<IntegrityKeyUnavailableException> { key.mac(data) }
        assertEquals(0, store.deleted)
        assertContentEquals(sealed, key.mac(data))
    }

    @Test
    fun `one failed try is retried after a pause`() {
        val store = FakeKeystore()
        val sealed = KeystoreHmacKey("k", store).mac(data)
        val key = KeystoreHmacKey("k", store)
        store.failReads += ProviderException("busy")
        assertContentEquals(sealed, key.mac(data))
        assertEquals(1, store.pauses)
    }

    @Test
    fun `a key that's gone for good is replaced, and that isn't a first use`() {
        val store = FakeKeystore()
        val sealed = KeystoreHmacKey("k", store).mac(data)
        val key = KeystoreHmacKey("k", store)
        // The keyset can't be decrypted under the Keystore key any more: permanent.
        store.failReads += GeneralSecurityException("unwrap failed", AEADBadTagException("tag mismatch"))
        val now = key.mac(data)
        assertEquals(1, store.deleted)
        assertEquals(2, store.generated)
        assertFalse(sealed.contentEquals(now))
        assertFalse(key.createdThisRun())
    }

    @Test
    fun `a missing key is made, and is a first use`() {
        val store = FakeKeystore()
        val key = KeystoreHmacKey("k", store)
        key.mac(data)
        assertTrue(key.createdThisRun())
        assertEquals(0, store.deleted)
    }
}
