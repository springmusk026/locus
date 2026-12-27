package dev.locus.core.data.mcp

import dev.locus.core.agent.mcp.SignInPage
import android.app.Application
import dev.locus.core.testing.TestGraph
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** Before the browser opens a sign-in page on another site than the MCP server's, the user is asked (#687). */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class McpSignInConsentTest {
    private val app: Application = RuntimeEnvironment.getApplication()

    @Test
    fun `not going on registers nothing and opens nothing`() = runTest {
        val posts = mutableListOf<String>()
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val http = HttpClient(MockEngine { req ->
            val url = req.url.toString()
            if (req.method.value == "POST") posts += url
            when (url) {
                "https://mcp.test/mcp" -> respond("", HttpStatusCode.Unauthorized, headersOf("WWW-Authenticate", "Bearer"))
                "https://mcp.test/.well-known/oauth-protected-resource/mcp" -> respond("""{"resource":"https://mcp.test/mcp","authorization_servers":["https://auth.test"]}""", headers = json)
                "https://auth.test/.well-known/oauth-authorization-server" -> respond(
                    """{"issuer":"https://auth.test","authorization_endpoint":"https://auth.test/authorize","token_endpoint":"https://auth.test/token","registration_endpoint":"https://auth.test/register","code_challenge_methods_supported":["S256"]}""",
                    headers = json,
                )
                else -> respond("", HttpStatusCode.NotFound)
            }
        })
        val asked = mutableListOf<SignInPage>()
        assertFailsWith<CancellationException> {
            McpSignIn(app, TestGraph(backgroundScope).secrets, http).signIn("https://mcp.test/mcp", "mine") { page ->
                asked += page
                throw CancellationException("not going on")
            }
        }
        assertEquals(listOf(SignInPage("mcp.test", "auth.test")), asked)
        assertEquals(listOf("https://mcp.test/mcp"), posts)
        assertNull(shadowOf(app).nextStartedActivity)
    }
}
