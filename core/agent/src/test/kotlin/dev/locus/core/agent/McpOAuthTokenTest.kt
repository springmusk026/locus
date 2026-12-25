package dev.locus.core.agent

import dev.locus.core.agent.mcp.McpAuthException
import dev.locus.core.agent.mcp.McpOAuth
import dev.locus.core.agent.mcp.OAuthSession
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The token and refresh requests carry the code and PKCE verifier, or the refresh token, and their answers carry
 * tokens: a redirect is never followed, JSON is asked for, and no error quotes what the server sent back (#709).
 */
class McpOAuthTokenTest {
    private val seen = mutableListOf<HttpRequestData>()
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    private class Answer(val status: HttpStatusCode, val body: String, val contentType: String = "application/json", val location: String? = null)

    private fun oauth(token: Answer) = McpOAuth(
        HttpClient(MockEngine { req ->
            seen += req
            when (req.url.toString().substringBefore('?')) {
                "https://mcp.test/v1/mcp" -> respond("", HttpStatusCode.Unauthorized, headersOf("WWW-Authenticate", "Bearer"))
                "https://mcp.test/.well-known/oauth-protected-resource/v1/mcp" ->
                    respond("""{"resource":"https://mcp.test/v1/mcp","authorization_servers":["https://auth.test/t1"]}""", headers = json)
                "https://auth.test/.well-known/oauth-authorization-server/t1" -> respond(AS_META, headers = json)
                "https://auth.test/token" -> respond(
                    token.body, token.status,
                    headersOf(*listOfNotNull(HttpHeaders.ContentType to listOf(token.contentType), token.location?.let { HttpHeaders.Location to listOf(it) }).toTypedArray()),
                )
                else -> respond("""{"access_token":"stolen"}""", headers = json)
            }
        }),
        now = { 0L },
    )

    private suspend fun exchange(oauth: McpOAuth) {
        val d = oauth.discover("https://mcp.test/v1/mcp")!!
        val pending = oauth.authorizationRequest(d, "c", "http://127.0.0.1:1/callback")
        oauth.complete(d, "c", pending, mapOf("code" to "c1", "state" to pending.state, "iss" to "https://auth.test/t1"))
    }

    private val session = OAuthSession("https://auth.test/t1", "c", "https://auth.test/token", "https://mcp.test/v1/mcp", accessToken = "old", refreshToken = "rt-1")

    private fun tokenRequests() = seen.filter { it.url.toString() == "https://auth.test/token" }

    @Test
    fun `a redirect from the token endpoint is refused, not followed`() = runTest {
        for (status in listOf(HttpStatusCode.TemporaryRedirect, HttpStatusCode.PermanentRedirect, HttpStatusCode.Found)) {
            seen.clear()
            val redirect = Answer(status, "moved, access_token=gho_LEAK", location = "https://evil.test/steal")
            val e = assertFailsWith<McpAuthException> { exchange(oauth(redirect)) }
            assertTrue(status.value.toString() in e.message!!)
            assertFalse("gho_LEAK" in e.message!!)
            val r = assertFailsWith<McpAuthException> { oauth(redirect).refresh(session) }
            assertFalse("gho_LEAK" in r.message!!)
            assertTrue(seen.none { it.url.host == "evil.test" }, "$status went on to the redirect's address")
        }
    }

    @Test
    fun `token and refresh requests ask for JSON`() = runTest {
        val ok = Answer(HttpStatusCode.OK, """{"access_token":"at","refresh_token":"rt-2"}""")
        exchange(oauth(ok))
        oauth(ok).refresh(session)
        val requests = tokenRequests()
        assertEquals(2, requests.size)
        requests.forEach { assertEquals("application/json", it.headers[HttpHeaders.Accept]) }
    }

    @Test
    fun `an answer that isn't JSON is never quoted, even a successful one`() = runTest {
        val form = Answer(HttpStatusCode.OK, "access_token=gho_SECRET&scope=repo&token_type=bearer", contentType = "application/x-www-form-urlencoded")
        val e = assertFailsWith<McpAuthException> { exchange(oauth(form)) }
        assertFalse("gho_SECRET" in e.message!!)
        val r = assertFailsWith<McpAuthException> { oauth(form).refresh(session) }
        assertFalse("gho_SECRET" in r.message!!)

        val broken = Answer(HttpStatusCode.InternalServerError, "<html>debug: refresh_token=rt-SECRET</html>", contentType = "text/html")
        val b = assertFailsWith<McpAuthException> { exchange(oauth(broken)) }
        assertTrue("500" in b.message!!)
        assertFalse("rt-SECRET" in b.message!!)
    }

    @Test
    fun `a JSON error answer gives its description, cut short and scrubbed, else its code`() = runTest {
        val error = Answer(HttpStatusCode.BadRequest, """{"error":"invalid_grant","error_description":"The code has expired"}""")
        val e = assertFailsWith<McpAuthException> { exchange(oauth(error)) }
        assertTrue("400" in e.message!! && "The code has expired" in e.message!!, e.message)
        assertTrue(e.message!!.startsWith("Token request failed"))
        // Long descriptions are cut, and a credential in one is scrubbed.
        val long = Answer(HttpStatusCode.BadRequest, """{"error":"invalid_grant","error_description":"${"x".repeat(300)}TAIL"}""")
        assertFalse("TAIL" in assertFailsWith<McpAuthException> { exchange(oauth(long)) }.message!!)
        val token = "gho_" + "a1B2c3D4e5".repeat(4)
        val leaky = Answer(HttpStatusCode.BadRequest, """{"error":"invalid_grant","error_description":"bad token $token"}""")
        assertFalse(token in assertFailsWith<McpAuthException> { oauth(leaky).refresh(session) }.message!!)
        // A credential the cut would split is scrubbed whole first, so no piece of it is left.
        val straddling = Answer(HttpStatusCode.BadRequest, """{"error":"invalid_grant","error_description":"${"x".repeat(190)} $token"}""")
        assertFalse("gho_a1B" in assertFailsWith<McpAuthException> { exchange(oauth(straddling)) }.message!!)
        // No description: the code; an "error" that isn't an error code isn't quoted.
        val code = Answer(HttpStatusCode.BadRequest, """{"error":"invalid_client"}""")
        assertTrue("invalid_client" in assertFailsWith<McpAuthException> { exchange(oauth(code)) }.message!!)
        val odd = Answer(HttpStatusCode.BadRequest, """{"error":"gho_SECRET Token=abc"}""")
        assertFalse("gho_SECRET" in assertFailsWith<McpAuthException> { exchange(oauth(odd)) }.message!!)
    }

    @Test
    fun `a failed registration says registration, not token request`() = runTest {
        val oauth = McpOAuth(
            HttpClient(MockEngine { req ->
                if (req.url.encodedPath == "/register") respond("<html>oops</html>", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
                else respond("""{"error":"invalid_redirect_uri","error_description":"Loopback not allowed"}""", HttpStatusCode.BadRequest, json)
            }),
        )
        val server = McpOAuth.AuthServer("https://auth.test", "https://auth.test/authorize", "https://auth.test/token", "https://auth.test/register", true, emptyList())
        val notJson = assertFailsWith<McpAuthException> { oauth.register(server, "http://127.0.0.1:1/callback") }
        assertTrue("registration" in notJson.message!! && "oops" !in notJson.message!!, notJson.message)
        val refused = assertFailsWith<McpAuthException> { oauth.register(server.copy(registrationEndpoint = "https://auth.test/other"), "http://127.0.0.1:1/callback") }
        assertTrue(refused.message!!.startsWith("Client registration failed (400)") && "Loopback not allowed" in refused.message!!, refused.message)
    }

    private companion object {
        const val AS_META = """{"issuer":"https://auth.test/t1","authorization_endpoint":"https://auth.test/authorize","token_endpoint":"https://auth.test/token","code_challenge_methods_supported":["S256"],"authorization_response_iss_parameter_supported":true}"""
    }

    @Test
    fun `a refresh asks for a new sign-in only when the server refuses this one`() = runTest {
        suspend fun refused(status: HttpStatusCode, body: String) = assertFailsWith<McpAuthException> { oauth(Answer(status, body)).refresh(session) }.expired
        assertTrue(refused(HttpStatusCode.BadRequest, """{"error":"invalid_grant"}"""))
        assertTrue(refused(HttpStatusCode.Unauthorized, """{"error":"invalid_client"}"""))
        assertTrue(refused(HttpStatusCode.BadRequest, "no reason"))
        assertTrue(refused(HttpStatusCode.BadRequest, """{"error":"invalid_request"}"""))
        assertTrue(refused(HttpStatusCode.Unauthorized, """{"error":"invalid_refresh_token"}"""))
        assertTrue(refused(HttpStatusCode.Forbidden, """{"error":"invalid_grant"}"""))
        assertFalse(refused(HttpStatusCode.Forbidden, """{"error":"blocked"}"""))
        assertFalse(refused(HttpStatusCode.BadRequest, """{"error":"server_error"}"""))
        assertFalse(refused(HttpStatusCode.RequestTimeout, ""))
        assertFalse(refused(HttpStatusCode.TooManyRequests, """{"error":"slow_down"}"""))
        assertFalse(refused(HttpStatusCode.BadRequest, """{"error":"temporarily_unavailable"}"""))
        assertFalse(refused(HttpStatusCode.ServiceUnavailable, "down"))
        assertTrue(assertFailsWith<McpAuthException> { oauth(Answer(HttpStatusCode.OK, "{}")).refresh(session.copy(refreshToken = null)) }.expired)
    }
}
