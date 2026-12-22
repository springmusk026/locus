package dev.locus.feature.chat

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The review's cases for [SpeechSecrets]: what must go, and ordinary speech that must still be said. All values made up. */
class SpeechSecretsReviewTest {

    private fun clean(text: String) = SpeechSecrets.clean(text)

    @Test
    fun `a password joined by a colon, slash, equals or underscore, after a one-letter flag, or before @host goes`() {
        assertEquals("curl -u admin:a secret link", SpeechPaths.forSpeech(clean("curl -u admin:Tr0ub4dor9 https://api.x"), "link"))
        assertEquals("mysql -uroot -pa secret prod", clean("mysql -uroot -pTr0ub4dor9 prod"))
        assertEquals("ssh db.internal", clean("ssh admin:Tr0ub4dor9@db.internal"))
        assertEquals("ssh db.internal", clean("ssh admin:pw@db.internal"))
        assertEquals("x=a secret", clean("x=Tr0ub4dor9"))
        assertEquals("dir/a secret/x", clean("dir/Tr0ub4dor9/x"))
    }

    @Test
    fun `an address's user and password are dropped, so it's said as one link`() {
        assertEquals("postgresql://db.internal/prod", clean("postgresql://admin:Tr0ub4dor9@db.internal/prod"))
        assertEquals("link", SpeechPaths.forSpeech(clean("https://admin:pw@db.example.com/prod"), "link"))
    }

    @Test
    fun `bare clave, PIN码 and a code of digits are taken out in prose`() {
        assertEquals("La clave del wifi es a secret", clean("La clave del wifi es casa2024"))
        assertEquals("你的PIN码是a secret", clean("你的PIN码是482913"))
        assertEquals("Your code is a secret", clean("Your code is 482913"))
        for (kept in listOf("The exit code is 1", "La clave es usar Docker.", "The reset pin is GPIO0", "the pin is 12")) assertEquals(kept, clean(kept))
    }

    @Test
    fun `ordinary coding speech is still said`() {
        val kept = listOf(
            "git reset HEAD~1", "install react@18", "fixed in PR#4521", "ssh deploy@web01", "4K@60Hz", "name~1", "name@18", "issue#4521",
            "name^2", "user@host01", "Your token budget is 200k", "Token usage was 128k", "The reset pin is GPIO0", "the token window is 8k",
            "?author=alice", "?keyboard=us", "a?author=alice&page=2",
        )
        for (text in kept) assertEquals(text, clean(text), text)
        assertFalse("ssw0rd" in clean("P@ssw0rd!"))
    }

    @Test
    fun `query names are whole words`() {
        assertEquals("x?access_token=a secret", clean("x?access_token=abcdef"))
        assertEquals("x?X-Amz-Signature=a secret", clean("x?X-Amz-Signature=deadbeef"))
        assertEquals("x?apiKey=a secret", clean("x?apiKey=abc"))
    }

    @Test
    fun `a word, a symbol and a number is a password, also after a user name`() {
        for (secret in listOf("Admin@123", "Welcome@2024", "Summer!2024", "qwerty!123", "dragon\$99x", "abc\$123def", "Secret#42x")) {
            assertEquals("use a secret now", clean("use $secret now"), secret)
        }
        assertFalse("123" in clean("curl -u admin:Admin@123 https://api.example"))
        assertFalse("123" in clean("ssh admin:Admin@123@db.internal"))
    }

    @Test
    fun `digits then letters, and a long or mixed PIN, are values after their name`() {
        val texts = mapOf(
            "The password is 1234abcd" to "1234abcd", "La clave del wifi es 2024casa" to "2024casa", "the token is 123456qwerty" to "123456qwerty",
            "Your PIN is A1B2C3" to "A1B2C3", "the PIN is 12345678901" to "12345678901",
        )
        for ((text, secret) in texts) assertFalse(secret in clean(text), text)
    }

    @Test
    fun `other codes, digests and mail links are said`() {
        val kept = listOf("The zip code is 94103", "The error code is 10054", "the postal code is 10001", "pull nginx:1.25@sha256:0a1b", "mailto:bob@example.com")
        for (text in kept) assertEquals(text, clean(text), text)
    }

    @Test
    fun `query names written as one word are found`() {
        for (name in listOf("jsessionid", "sessionid", "accesstoken", "apitoken", "secretkey")) assertEquals("x?$name=a secret", clean("x?$name=abcdef"), name)
    }
}
