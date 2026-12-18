package dev.locus.core.datastore

import com.google.crypto.tink.Aead
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/**
 * The password automatic backups encrypt with, saved so the job runs without asking
 * (docs/design/backup.md, "Automatic backups"). Encrypted under its own Android Keystore key,
 * never in the vault (which a backup can carry) and never in a backup.
 */
interface AutoBackupPassword {
    /** Saves [password], replacing any saved one. The caller wipes [password]. */
    fun save(password: CharArray)

    /** The saved password; the caller wipes a [Loaded.Present] one after use. */
    fun load(): Loaded

    /** Forgets the saved password. */
    fun clear()

    sealed interface Loaded {
        class Present(val password: CharArray) : Loaded

        data object Missing : Loaded

        /** A password is saved but can't be decrypted any more (the Keystore key or keyset is gone or changed). */
        data object KeyLost : Loaded
    }
}

/** The key that wraps the saved password: the Keystore-backed keyset in the app, a plain Tink AEAD in tests. */
interface AutoBackupKey {
    /** Opens (or on first use makes) the key. Throws if the Keystore or keyset can't be used. */
    fun aead(): Aead

    /** Throws the keyset and its Keystore key away, so [aead] makes a new one. */
    fun reset()
}

/** [AutoBackupPassword] in [file], encrypted with [key] and [AD] as associated data. */
class StoredAutoBackupPassword(private val file: File, private val key: AutoBackupKey) : AutoBackupPassword {
    @Synchronized
    override fun save(password: CharArray) {
        val plain = utf8(password)
        try {
            // A keyset that no longer opens can't be used for a new password either: start a new one.
            val sealed = runCatching { key.aead().encrypt(plain, AD) }.getOrElse {
                key.reset()
                key.aead().encrypt(plain, AD)
            }
            write(sealed)
        } finally {
            plain.fill(0)
        }
    }

    /**
     * Any failure to open the key or decrypt (GeneralSecurityException, KeyStoreException, ProviderException,
     * IOException) or a plaintext that isn't UTF-8 is [AutoBackupPassword.Loaded.KeyLost], never a password.
     */
    @Synchronized
    override fun load(): AutoBackupPassword.Loaded {
        if (!file.isFile) return AutoBackupPassword.Loaded.Missing
        val plain = runCatching { key.aead().decrypt(file.readBytes(), AD) }.getOrNull()
        return plain?.let { bytes ->
            try {
                runCatching<AutoBackupPassword.Loaded> { AutoBackupPassword.Loaded.Present(chars(bytes)) }.getOrDefault(AutoBackupPassword.Loaded.KeyLost)
            } finally {
                bytes.fill(0)
            }
        } ?: AutoBackupPassword.Loaded.KeyLost
    }

    @Synchronized
    override fun clear() {
        file.delete()
        runCatching { key.reset() }
    }

    private fun write(bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw IOException("Couldn't save the backup password")
        }
    }

    companion object {
        /** In `noBackupFilesDir`: outside everything a backup collects. */
        const val FILE_NAME = "auto-backup-password.enc"
        val AD = "locus auto backup password v1".encodeToByteArray()

        private fun utf8(password: CharArray): ByteArray {
            val buffer = Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(password))
            val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
            if (buffer.hasArray()) buffer.array().fill(0)
            return bytes
        }

        private fun chars(bytes: ByteArray): CharArray {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val buffer = decoder.decode(ByteBuffer.wrap(bytes))
            val chars = CharArray(buffer.remaining()).also { buffer.get(it) }
            if (buffer.hasArray()) buffer.array().fill('\u0000')
            return chars
        }
    }
}
