package dev.locus.core.integrations

import dev.locus.core.agent.SecretScrubber
import dev.locus.core.agent.home.LearnedProfile
import dev.locus.core.integrations.publish.PublishPage
import dev.locus.core.model.CloudSecrets
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.util.Base64
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A saved Vertex service-account key or AWS access keys as vault values (#326): only their secret parts are scrubbed,
 * so a page loading Google Fonts can still be published and the project ID still shows. The vault's values are what
 * SecretStore.valuesForScrubbing gives for a provider's key: [CloudSecrets.secretParts] (core/agent can't see
 * core/datastore, so the parts are taken the same way here). The key here is random bytes, not a real key.
 */
class CloudSecretScrubbingTest {
    private val keyBytes = ByteArray(1_200).also { Random(326).nextBytes(it) }
    private val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(keyBytes)
    private val lines = body.lines()
    private val pem = "-----BEGIN PRIVATE KEY-----\n$body\n-----END PRIVATE KEY-----\n"

    private val serviceAccount = buildJsonObject {
        put("type", "service_account")
        put("project_id", "my-project-123")
        put("private_key_id", "0123456789abcdef0123456789abcdef01234567")
        put("private_key", pem)
        put("client_email", "locus@my-project-123.iam.gserviceaccount.com")
        put("client_id", "123456789012345678901")
        put("auth_uri", "https://accounts.google.com/o/oauth2/auth")
        put("token_uri", "https://oauth2.googleapis.com/token")
        put("auth_provider_x509_cert_url", "https://www.googleapis.com/oauth2/v1/certs")
        put("client_x509_cert_url", "https://www.googleapis.com/robot/v1/metadata/x509/locus%40my-project-123.iam.gserviceaccount.com")
        put("universe_domain", "googleapis.com")
    }.toString()

    private val page = """<link href="https://fonts.googleapis.com/css2?family=Inter" rel="stylesheet"><p>Built on my-project-123</p>"""
    private val vertexUrl = "https://aiplatform.googleapis.com/v1/projects/my-project-123/locations/global/publishers/anthropic/models/claude-opus-5-5:streamRawPredict"

    /** The vault as SecretStore.valuesForScrubbing gives it for a provider's key file. */
    private val vaults = listOf(CloudSecrets.secretParts(serviceAccount)!!)

    @Test
    fun `a page loading Google Fonts can be published and deployed after a service-account key is saved`() {
        for (vault in vaults) {
            assertFalse(PublishPage.leaksVaultValue(listOf(page), vault))
            val dir = Files.createTempDirectory("site").toFile()
            val file = dir.resolve("index.html").apply { writeText(page) }
            SiteSafety.checkContent(listOf(file), vault) { it.name }
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the project, client email and Google addresses are shown, the private key is not`() {
        for (vault in vaults) {
            val scrubber = SecretScrubber(vault)
            val text = "POST $vertexUrl as locus@my-project-123.iam.gserviceaccount.com (service_account, client 123456789012345678901)"
            assertEquals(text, scrubber.scrub(text))
            assertFalse(LearnedProfile.looksSecret("My Google Cloud project is my-project-123, fonts from fonts.googleapis.com", vault))

            val leaked = scrubber.scrub("key: ${body.replace("\n", "")} and a line: ${lines[3]} and the id 0123456789abcdef0123456789abcdef01234567")
            assertFalse(body.replace("\n", "") in leaked, leaked)
            assertFalse(lines[3] in leaked, leaked)
            assertFalse("0123456789abcdef0123456789abcdef01234567" in leaked, leaked)
            assertTrue(PublishPage.leaksVaultValue(listOf("<pre>${lines[5]}</pre>"), vault))
            assertTrue(LearnedProfile.looksSecret("remember ${lines[2]}", vault))
        }
    }

    @Test
    fun `AWS access keys count only their three values`() {
        val keys = CloudSecrets.awsKeys("AKIAFAKEFAKEFAKEFAKE", "fakeSecretAccessKey0123456789abcdefghijk", "fakeSessionToken0123456789")
        assertEquals(
            setOf("AKIAFAKEFAKEFAKEFAKE", "fakeSecretAccessKey0123456789abcdefghijk", "fakeSessionToken0123456789"),
            CloudSecrets.secretParts(keys)!!.flatMap(SecretScrubber::candidates).toSet(),
        )
    }

    @Test
    fun `any other vault value holding AWS JSON or a key file is scrubbed whole`() {
        // A connector secret, as SecretStore.valuesForScrubbing gives it: the value as stored, not split.
        val keys = CloudSecrets.awsKeys("AKIAFAKEFAKEFAKEFAKE", "fakeSecretAccessKey0123456789abcdefghijk")
        assertTrue(keys in SecretScrubber.candidates(keys))
        assertEquals(SecretScrubber.SECRET, SecretScrubber(listOf(keys)).scrub(keys))
        assertTrue(serviceAccount in SecretScrubber.candidates(serviceAccount))
        assertTrue("my-project-123" in SecretScrubber.candidates(serviceAccount), "every field of a whole value counts")
        assertTrue(PublishPage.leaksVaultValue(listOf("<p>$keys</p>"), listOf(keys)))
    }

    @Test
    fun `a saved PEM key's BEGIN and END words are no secret, its body is`() {
        val scrubber = SecretScrubber(listOf(pem))
        val text = "Paste a key that starts with -----BEGIN and ends with KEY-----"
        assertEquals(text, scrubber.scrub(text))
        assertFalse(lines[1] in scrubber.scrub("x ${lines[1]} y"))
        assertFalse(body.replace("\n", "") in scrubber.scrub(body.replace("\n", "")))
    }
}
