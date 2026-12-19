package dev.locus.core.llm

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URLDecoder
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Service-account tokens for Vertex AI (https://developers.google.com/identity/protocols/oauth2/service-account#httprest):
 * an RS256 JWT from a key generated here (never a real one), exchanged at Google's token endpoint (MockEngine).
 */
class GoogleServiceAccountTest {
    private val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val pem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(pair.private.encoded) + "\n-----END PRIVATE KEY-----\n"

    private fun keyFile(tokenUri: String = GoogleServiceAccount.TOKEN_URI, type: String = "service_account") = buildJsonObject {
        put("type", type)
        put("project_id", "my-project")
        put("private_key_id", "kid-1")
        put("private_key", pem)
        put("client_email", "locus@my-project.iam.gserviceaccount.com")
        put("token_uri", tokenUri)
    }.toString()

    @BeforeTest
    @AfterTest
    fun forget() = GoogleServiceAccount.clearCache()

    @Test
    fun `the assertion is an RS256 JWT with the documented claims, verifiable with the public key`() {
        val account = GoogleServiceAccount.parse(keyFile())
        assertEquals("my-project", account.projectId)
        val jwt = account.assertion(1_000_000)
        val (h, c, s) = jwt.split('.')
        val decode = { x: String -> LlmJson.parseToJsonElement(Base64.getUrlDecoder().decode(x).decodeToString()).jsonObject }
        assertEquals(JsonPrimitive("RS256"), decode(h)["alg"])
        assertEquals(JsonPrimitive("kid-1"), decode(h)["kid"])
        val claims = decode(c)
        assertEquals(JsonPrimitive("locus@my-project.iam.gserviceaccount.com"), claims["iss"])
        assertEquals(JsonPrimitive(GoogleServiceAccount.SCOPE), claims["scope"])
        assertEquals(JsonPrimitive(GoogleServiceAccount.TOKEN_URI), claims["aud"])
        assertEquals(1_000_000L, claims["iat"]!!.jsonPrimitive.long)
        assertEquals(1_003_600L, claims["exp"]!!.jsonPrimitive.long)
        assertTrue('=' !in jwt)
        val verifier = Signature.getInstance("SHA256withRSA").apply { initVerify(pair.public as RSAPublicKey); update("$h.$c".toByteArray()) }
        assertTrue(verifier.verify(Base64.getUrlDecoder().decode(s)))
    }

    @Test
    fun `tokens are minted once, reused, and refreshed shortly before they expire`() = runTest {
        val seen = mutableListOf<HttpRequestData>()
        var n = 0
        val http = HttpClient(
            MockEngine { r ->
                seen += r
                n++
                respond("""{"access_token":"tok-$n","expires_in":3599,"token_type":"Bearer"}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
            },
        )
        val account = GoogleServiceAccount.parse(keyFile())
        assertEquals("tok-1", GoogleServiceAccount.accessToken(http, account, nowSeconds = 1000))
        assertEquals("tok-1", GoogleServiceAccount.accessToken(http, account, nowSeconds = 1000 + 3000))
        // Under five minutes left: a new one.
        assertEquals("tok-2", GoogleServiceAccount.accessToken(http, account, nowSeconds = 1000 + 3599 - 200))
        assertEquals(2, seen.size)
        assertEquals(GoogleServiceAccount.TOKEN_URI, seen.first().url.toString())
        val form = URLDecoder.decode((seen.first().body as OutgoingContent.ByteArrayContent).bytes().decodeToString(), "UTF-8")
        assertTrue(form.startsWith("grant_type=urn:ietf:params:oauth:grant-type:jwt-bearer&assertion="), form)
        // The key itself never leaves the phone.
        assertTrue(pem.lines()[1] !in form)
    }

    @Test
    fun `a refused token request is an error that names Google`() = runTest {
        val http = HttpClient(MockEngine { respond("""{"error":"invalid_grant","error_description":"Invalid JWT Signature."}""", HttpStatusCode.BadRequest) })
        val e = assertFailsWith<LlmException> { GoogleServiceAccount.accessToken(http, GoogleServiceAccount.parse(keyFile()), 1000) }
        assertTrue("Google" in (e.message ?: ""), e.message)
    }

    @Test
    fun `key files that aren't usable are refused with a reason`() {
        assertFailsWith<LlmException> { GoogleServiceAccount.parse("{not json") }
        assertFailsWith<LlmException> { GoogleServiceAccount.parse(keyFile(type = "authorized_user")) }
        // A crafted token_uri would send the signed assertion elsewhere.
        assertFailsWith<LlmException> { GoogleServiceAccount.parse(keyFile(tokenUri = "https://attacker.example/token")) }
        assertFailsWith<LlmException> { GoogleServiceAccount.parse(keyFile().replace(Regex("MII[A-Za-z0-9+/]{20}"), "XXXX")) }
    }
}
