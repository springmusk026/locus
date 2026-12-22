package dev.locus.feature.chat

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What is never said aloud (docs/design/voice-mode.md, "What is never said"): tables of what [SpeechSecrets] takes out
 * and of what it must leave to be said. Every key here is made up; vendor-shaped ones are built by concatenation.
 */
class SpeechSecretsTest {

    private fun clean(text: String) = SpeechSecrets.clean(text)

    private fun gone(text: String, secret: String) {
        val said = clean(text)
        assertFalse(secret in said, "\"$secret\" is said in: $said")
        assertTrue(SpeechText.SECRET in said, "no \"${SpeechText.SECRET}\" in: $said")
    }

    @Test
    fun `a URL's user and password are taken out in any scheme, and key-like query values`() {
        for ((text, secret) in listOf(
            "postgresql://admin:Tr0ub4dor9@db.internal/prod" to "Tr0ub4dor9", "postgresql://admin:Tr0ub4dor9@db.internal/prod" to "admin",
            "Connect to mongodb+srv://app:hunter2@cluster0.example.net now" to "hunter2", "redis://:pass@word@cache:6379" to "word",
            "amqp://guest:guestpass@rabbit/" to "guestpass",
        )) assertFalse(secret in clean(text), text)
        gone("see ftp://files.example.com/a?token=abc&x=1", "abc")
        gone("example.com/hook?api_key=letmein&mode=a", "letmein")
        gone("s3.example.com/f?X-Amz-Signature=deadbeef", "deadbeef")
        // The user and password are dropped, so the address stays one word, said as "link".
        assertEquals("postgresql://db.internal/prod", clean("postgresql://admin:Tr0ub4dor9@db.internal/prod"))
        assertEquals("link", SpeechPaths.forSpeech(clean("postgresql://admin:Tr0ub4dor9@db.internal/prod"), "link"))
        // Not credentials: an address without a user, an email, git's own address form, an ordinary query.
        for (text in listOf("https://example.com/a?page=2&sort=asc", "me@example.com", "git@github.com:me/app.git", "https://example.com/@user")) {
            assertEquals(text, clean(text))
        }
    }

    @Test
    fun `SecretScrubber's patterns come first`() {
        val anthropic = "sk-" + "ant-" + "api03-" + "x".repeat(24)
        gone("Use $anthropic for the agent", anthropic)
        gone("export DB_PASSWORD=john.doe2024 && npm run deploy", "john.doe2024")
        gone("Authorization: Bearer abcdefgh12345678", "abcdefgh12345678")
    }

    @Test
    fun `words that look like a password or a key are taken out`() {
        for (secret in listOf("Tr0ub4dor9", "a8f3k2m9x1", "P@ssw0rd", "S3cr3tV4lu3", "xK9qP2wZ7mT4yR8vL3sB", "AbC9xYz2Qw8ErT5uIo3P", "xKqPwZmTyRvLsBnHdFgJ")) {
            gone("try $secret now", secret)
        }
        // At a sentence's end, in brackets, quoted, inside Chinese.
        assertEquals("The password was a secret!", clean("The password was P@ssw0rd!"))
        assertEquals("(a secret)", clean("(Tr0ub4dor9)"))
        assertEquals("请用a secret登录", clean("请用Tr0ub4dor9登录"))
        // A key inside a longer word: only the key goes.
        assertEquals("a secret.txt", clean("xK9qP2wZ7mT4yR8vL3sB.txt"))
        // Invisible and full-width characters don't hide one.
        gone("try Tr0ub\u200B4dor9 now", "4dor9")
        gone("try Ｔｒ０ｕｂ４ｄｏｒ９ now", "４ｄｏｒ９")
    }

    @Test
    fun `names, versions, dates, files, packages, times and prices are still said`() {
        val kept = listOf(
            "PostgreSQL16", "python3", "GPT-4o", "Qwen3-Coder", "Llama-3.1-8B-Instruct", "iPhone15", "SHA-256", "ISO-8601", "UTF-8",
            "H.264", "v2.10.3", "2026-12-22", "Qwen3-Coder-480B-A35B-Instruct", "x86_64", "AArch64", "ES2015", "OAuth2", "IPv6", "1080p",
            "MainActivity.kt", "report-2024-q3.pdf", "build.gradle.kts", "dev.locus.feature.chat", "@types/node", "kotlinx-coroutines-core",
            "com.google.android.material:material:1.12.0", "10:30", "14:05:59", "3pm", "1h30m", "\$4.99", "€10", "US\$1,299", "1920x1080",
            "v1beta1", "d278b5fd", "Base64EncodedStringV2", "SecretScrubberTimingTest", "AbstractSingletonProxyFactoryBean", "R2-D2", "AT&T",
            "me2@example.com", "hunter2", "B2B", "COVID19", "4x4", "0x1F", "sha256", "UUID", "123e4567-e89b-12d3-a456-426614174000",
            "Donaudampfschifffahrtsgesellschaft", "utf8mb4",
        )
        for (word in kept) assertEquals("Use $word today.", clean("Use $word today."), word)
    }

    @Test
    fun `a value after a credential's name in prose is taken out, in every language Locus ships in`() {
        assertEquals("the password is a secret", clean("the password is hunter2"))
        assertEquals("The password is a secret.", clean("The password is hunter2."))
        assertEquals("la contraseña es a secret", clean("la contraseña es hunter2"))
        assertEquals("a senha é a secret", clean("a senha é hunter2"))
        assertEquals("密码是 a secret", clean("密码是 hunter2"))
        assertEquals("contraseña: a secret", clean("contraseña: abc123"))
        assertEquals("数据库密码为a secret，请记住", clean("数据库密码为123456，请记住"))
        assertEquals("the PIN is a secret", clean("the PIN is 4096"))
        assertEquals("The database password is now a secret", clean("The database password is now hunter2"))
        assertEquals("La contraseña de la base de datos es a secret", clean("La contraseña de la base de datos es hunter2"))
        assertEquals("Mixed: the token 是 a secret", clean("Mixed: the token 是 abc123x"))
        assertEquals("The verification code is a secret.", clean("The verification code is 482913."))
        assertEquals("password is \"a secret\"", clean("password is \"swordfish\""))
    }

    @Test
    fun `ordinary sentences about passwords and tokens stay`() {
        val kept = listOf(
            "the password is wrong", "the token is expired", "la contraseña es incorrecta", "a senha é obrigatória", "密码是必填的",
            "max tokens is 4096", "The password is 12 characters long.", "The password length is 1024", "the token budget is 8000",
            "The key is to restart the server.", "La clave es usar Docker.", "The secret is out.", "The token limit for GPT-4o is 128000.",
            "Your password must be at least 8 characters.", "密码长度是 16", "A senha é a mesma.",
        )
        for (text in kept) assertEquals(text, clean(text), text)
    }

    @Test
    fun `cleaning again changes nothing, in every language's word`() {
        val text = "postgresql://admin:Tr0ub4dor9@db/x, the password is hunter2, token=abcdef123, P@ssw0rd! and 密码是 hunter2"
        for (label in listOf(SpeechText.SECRET, "un secreto", "um segredo", "一段机密内容")) {
            val once = SpeechSecrets.clean(text, label)
            assertEquals(once, SpeechSecrets.clean(once, label), label)
            assertFalse("hunter2" in once || "Tr0ub4dor9" in once || "P@ssw0rd" in once || "abcdef123" in once, once)
        }
    }

    @Test(timeout = 10_000)
    fun `a long reply is cleaned in linear time`() {
        val parts = listOf(
            "password ".repeat(20_000), "a".repeat(200_000), "postgresql://".repeat(5_000), "?k=".repeat(20_000),
            "the password for the for the for the ".repeat(5_000), "密码".repeat(20_000), "Tr0ub4dor9".repeat(20_000), "@".repeat(100_000),
        )
        for (p in parts) clean(p)
        val reply = "The build passed. Set the token in CI, then run `npm test`. ".repeat(2_000)
        assertEquals(reply, clean(reply))
    }
}
