package dev.locus.core.model

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KeyNamesTest {
    @Test
    fun `a credential is known by its name`() {
        for (name in listOf("Authorization", "token", "password", "api_key", "apiKey", "X-API-Key", "client_secret", "access_token", "auth", "session")) assertTrue(KeyNames.holdsSecret(name), name)
        for (name in listOf("key", "code", "max_tokens", "url", "author", "title")) assertFalse(KeyNames.holdsSecret(name), name)
    }
}
