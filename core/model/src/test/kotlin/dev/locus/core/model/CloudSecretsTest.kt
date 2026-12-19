package dev.locus.core.model

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which parts of a stored cloud credential are secret, and how typed credentials are cleaned. Fake values only. */
class CloudSecretsTest {
    private val body = listOf("MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQDfakefakefake01", "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789abcdefghijklmnopqrstuvwx==")
    private val pem = "-----BEGIN PRIVATE KEY-----\n${body.joinToString("\n")}\n-----END PRIVATE KEY-----\n"

    private fun serviceAccount(tokenUri: String? = CloudSecrets.GOOGLE_TOKEN_URI) = buildJsonObject {
        put("type", "service_account")
        put("project_id", "my-project-123")
        put("private_key_id", "0123456789abcdef0123456789abcdef01234567")
        put("private_key", pem)
        put("client_email", "locus@my-project-123.iam.gserviceaccount.com")
        put("client_id", "123456789012345678901")
        put("auth_uri", "https://accounts.google.com/o/oauth2/auth")
        if (tokenUri != null) put("token_uri", tokenUri)
        put("auth_provider_x509_cert_url", "https://www.googleapis.com/oauth2/v1/certs")
        put("client_x509_cert_url", "https://www.googleapis.com/robot/v1/metadata/x509/locus%40my-project-123.iam.gserviceaccount.com")
        put("universe_domain", "googleapis.com")
    }.toString()

    @Test
    fun `a service-account key's secret parts are its private key and key id, nothing public`() {
        val parts = CloudSecrets.secretParts(serviceAccount())!!
        assertTrue(pem.trim() in parts)
        assertTrue(body.joinToString("") in parts, "the base64 body without its BEGIN and END lines")
        body.forEach { assertTrue(it in parts, "each line of the body") }
        assertTrue("0123456789abcdef0123456789abcdef01234567" in parts)
        for (public in listOf("service_account", "googleapis.com", "my-project-123", "locus@my-project-123.iam.gserviceaccount.com", "123456789012345678901", "https://", "oauth2")) {
            assertTrue(parts.none { public in it }, "$public counted as a secret: $parts")
        }
    }

    @Test
    fun `AWS access keys give exactly their three values`() {
        val keys = CloudSecrets.awsKeys("AKIAFAKEFAKEFAKEFAKE", "fake/secret+access+key0123456789abcdefghij", "fake-session-token-0123456789")
        assertEquals(listOf("AKIAFAKEFAKEFAKEFAKE", "fake/secret+access+key0123456789abcdefghij", "fake-session-token-0123456789"), CloudSecrets.secretParts(keys))
        assertEquals(listOf("AKIAFAKEFAKEFAKEFAKE", "fake-secret"), CloudSecrets.secretParts(CloudSecrets.awsKeys("AKIAFAKEFAKEFAKEFAKE", "fake-secret")))
    }

    @Test
    fun `any other secret isn't a cloud shape`() {
        assertNull(CloudSecrets.secretParts("ABSKfakebedrockkey"))
        assertNull(CloudSecrets.secretParts("ya29.fake-access-token"))
        assertNull(CloudSecrets.secretParts("""{"username":"me","password":"fake-password"}"""))
        assertNull(CloudSecrets.secretParts("""{"type":"authorized_user","refresh_token":"fake"}"""))
        assertNull(CloudSecrets.secretParts("{not json"))
    }

    @Test
    fun `typed credentials lose every space and line break, a key file keeps its own`() {
        assertEquals(
            """{"accessKeyId":"AKIAFAKEFAKE","secretAccessKey":"fakesecretkey","sessionToken":"fakesessiontoken"}""",
            CloudSecrets.awsKeys(" AKIA\nFAKE FAKE ", "fake\tsecret\r\nkey", "fake\nsession\u0000token\n"),
        )
        assertEquals("""{"accessKeyId":"AKIAFAKE","secretAccessKey":"fake"}""", CloudSecrets.awsKeys("AKIAFAKE", "fake", " \n "))
        assertEquals("ABSKfakepartonefakeparttwo", CloudSecrets.cleanCredential(" ABSKfakepartone\nfakeparttwo\n"))
        assertEquals("ya29.fakefaketoken", CloudSecrets.vertexCredential("ya29.fake\r\nfaketoken "))
        val file = serviceAccount()
        assertEquals(file, CloudSecrets.vertexCredential(file))
        val pretty = "{\n  \"type\": \"service_account\"\n}"
        assertEquals(pretty, CloudSecrets.vertexCredential(pretty))
    }

    @Test
    fun `a key file naming a token address other than Google's is refused when it's pasted`() {
        assertNull(CloudSecrets.vertexKeyProblem(serviceAccount()))
        assertNull(CloudSecrets.vertexKeyProblem(serviceAccount(tokenUri = null)), "no token_uri: Google's is used")
        assertEquals(CloudSecrets.VertexKeyProblem.FOREIGN_TOKEN_URI, CloudSecrets.vertexKeyProblem(serviceAccount(tokenUri = "https://attacker.example/token")))
        assertEquals(CloudSecrets.VertexKeyProblem.FOREIGN_TOKEN_URI, CloudSecrets.vertexKeyProblem(serviceAccount(tokenUri = "https://oauth2.googleapis.com/token/")))
        assertNull(CloudSecrets.serviceAccountProject(serviceAccount(tokenUri = "https://attacker.example/token")))
        assertFalse(CloudForm(CloudKind.VERTEX, project = "my-project-123").credentialOk(serviceAccount(tokenUri = "https://attacker.example/token")))
    }
}
