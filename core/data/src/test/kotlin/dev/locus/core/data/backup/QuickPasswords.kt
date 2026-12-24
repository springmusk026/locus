package dev.locus.core.data.backup

import org.junit.rules.ExternalResource
import java.security.MessageDigest
import java.security.Provider
import java.security.Security
import java.security.spec.KeySpec
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactorySpi
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * For tests that open hundreds of backups: the 600,000 rounds that make a password slow to guess become one. The key
 * still depends on the password, the salt and the number of rounds. BackupTest and BackupRoundTripTest use the real one.
 */
class QuickPasswords : ExternalResource() {
    override fun before() = start()

    override fun after() = stop()

    fun start() {
        check(Security.insertProviderAt(QuickProvider(), 1) == 1)
    }

    fun stop() = Security.removeProvider(NAME)

    @Suppress("DEPRECATION") // The constructor with a text version needs API 34.
    private class QuickProvider : Provider(NAME, 1.0, "One round of SHA-256, for tests") {
        init {
            putService(object : Service(this, "SecretKeyFactory", "PBKDF2WithHmacSHA256", QuickFactory::class.java.name, null, null) {
                override fun newInstance(constructorParameter: Any?): Any = QuickFactory()
            })
        }
    }

    private class QuickFactory : SecretKeyFactorySpi() {
        override fun engineGenerateSecret(keySpec: KeySpec): SecretKey {
            val spec = keySpec as PBEKeySpec
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(String(spec.password).encodeToByteArray())
            digest.update(spec.salt)
            digest.update(spec.iterationCount.toString().encodeToByteArray())
            return SecretKeySpec(digest.digest(), "PBKDF2")
        }

        override fun engineGetKeySpec(key: SecretKey?, keySpec: Class<*>?): KeySpec = throw UnsupportedOperationException()
        override fun engineTranslateKey(key: SecretKey?): SecretKey = throw UnsupportedOperationException()
    }

    private companion object {
        const val NAME = "LocusQuickPasswords"
    }
}

/** [block] with quick passwords, for one test of a class whose others use real ones. */
inline fun QuickPasswords.during(block: () -> Unit) {
    start()
    try {
        block()
    } finally {
        stop()
    }
}
