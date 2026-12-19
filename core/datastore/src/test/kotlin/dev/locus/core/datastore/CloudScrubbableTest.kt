package dev.locus.core.datastore

import dev.locus.core.model.CloudSecrets
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the vault gives for scrubbing when a provider's secret is a cloud credential (#326). Fake values only. */
class CloudScrubbableTest {
    private val lines = listOf("MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQDfakefakefake01", "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789abcdefghijklmnopqrstuvwx==")
    private val pem = "-----BEGIN PRIVATE KEY-----\n${lines.joinToString("\n")}\n-----END PRIVATE KEY-----\n"
    private val serviceAccount = buildJsonObject {
        put("type", "service_account")
        put("project_id", "my-project-123")
        put("private_key_id", "0123456789abcdef0123456789abcdef01234567")
        put("private_key", pem)
        put("client_email", "locus@my-project-123.iam.gserviceaccount.com")
        put("client_id", "123456789012345678901")
        put("token_uri", "https://oauth2.googleapis.com/token")
        put("universe_domain", "googleapis.com")
    }.toString()

    @Test
    fun `a saved service-account key gives only its private key and key id`() {
        val values = SecretStore.scrubbable(mapOf(SecretStore.providerKey("v") to serviceAccount))
        for (public in listOf("googleapis.com", "service_account", "my-project-123", "locus@my-project-123.iam.gserviceaccount.com", "123456789012345678901")) {
            assertTrue(values.none { public in it }, "$public is scrubbable: $values")
        }
        assertTrue(pem.trim() in values)
        assertTrue(lines.joinToString("") in values)
        assertTrue(lines.all { it in values })
        assertTrue("0123456789abcdef0123456789abcdef01234567" in values)
    }

    @Test
    fun `saved AWS access keys give their three values, any other key itself`() {
        val keys = CloudSecrets.awsKeys("AKIAFAKEFAKEFAKEFAKE", "fakeSecretAccessKey0123456789", "fakeSessionToken0123456789")
        assertEquals(
            listOf("AKIAFAKEFAKEFAKEFAKE", "fakeSecretAccessKey0123456789", "fakeSessionToken0123456789", "ABSKfakebedrockkey0123456789"),
            SecretStore.scrubbable(mapOf(SecretStore.providerKey("b") to keys, SecretStore.providerKey("k") to "ABSKfakebedrockkey0123456789")).toList(),
        )
    }

    @Test
    fun `only a provider's key is read as a cloud credential, any other entry stays whole`() {
        val keys = CloudSecrets.awsKeys("AKIAFAKEFAKEFAKEFAKE", "fakeSecretAccessKey0123456789")
        val entries = mapOf(
            SecretStore.connectorSecret("gcp") to serviceAccount,
            SecretStore.providerHeader("p", "X-Creds") to keys,
            SecretStore.providerBackupKeys("p") to keys,
        )
        assertEquals(listOf(serviceAccount, keys, keys), SecretStore.scrubbable(entries).toList())
        // The provider's own key still gives only its parts.
        assertEquals(listOf("AKIAFAKEFAKEFAKEFAKE", "fakeSecretAccessKey0123456789"), SecretStore.scrubbable(mapOf(SecretStore.providerKey("p") to keys)).toList())
    }
}
