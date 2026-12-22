package dev.locus.core.agent

import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.Connector
import dev.locus.core.agent.home.ConnectorDescriptions
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A connector's address can't hold a user name or password; one saved with them before still loads and works (#752). */
class ConnectorUserInfoTest {
    private val dir = Files.createTempDirectory("agent-home").toFile()
    private val home = AgentHome(dir)

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun mcp(url: String, secret: String = "zap-token") =
        Connector(id = "zap", kind = "mcp", name = "Zap", description = "d", baseUrl = url, auth = Connector.Auth("bearer", secret = secret), createdBy = "user")

    @Test
    fun `an address with a user name or password is refused for new connectors and agent drafts`() {
        for (url in listOf("https://me:pw@mcp.example/mcp", "https://me@mcp.example/mcp", "https://a@b@mcp.example/mcp")) {
            assertFailsWith<IllegalArgumentException>(url) { home.addConnector(mcp(url)) }
            assertFailsWith<IllegalArgumentException>(url) { home.draftConnector(mcp(url)) }
        }
        assertTrue(home.connectors().isEmpty() && home.connectorDrafts().isEmpty())
        // An @ in the path is no user info.
        home.addConnector(mcp("https://mcp.example/@team/mcp"))
    }

    @Test
    fun `a connector saved with one before keeps loading and can still be saved at the same address, not a new one`() {
        File(dir, "connectors").mkdirs()
        val old = AgentHome.json.encodeToString(Connector.serializer(), mcp("https://me:pw@mcp.example/mcp"))
        File(dir, "connectors/zap.json").writeText(old)
        assertEquals("https://me:pw@mcp.example/mcp", home.connector("zap")?.baseUrl)
        // A new key name (unsharing a key, a new sign-in): same address, still saved.
        home.addConnector(mcp("https://me:pw@mcp.example/mcp", secret = "zap-token-2"))
        assertEquals("zap-token-2", home.connector("zap")?.auth?.secret)
        assertFailsWith<IllegalArgumentException> { home.addConnector(mcp("https://me:other@mcp.example/mcp")) }
    }

    @Test
    fun `an old draft with one isn't approved`() {
        File(dir, "connectors-drafts").mkdirs()
        File(dir, "connectors-drafts/zap.json").writeText(AgentHome.json.encodeToString(Connector.serializer(), mcp("https://me:pw@mcp.example/mcp")))
        assertFailsWith<IllegalArgumentException> { home.approveConnector("zap") }
        assertEquals(null, home.connector("zap"))
    }

    @Test
    fun `only descriptions Locus wrote are rebuilt from the address`() {
        val url = "https://me:pw@mcp.example/mcp?api_key=k"
        assertEquals("MCP server at mcp.example", ConnectorDescriptions.safe("MCP server at me:pw@mcp.example?api_key=k", url))
        assertEquals(ConnectorDescriptions.LOCAL_SERVER, ConnectorDescriptions.safe("Local MCP server: npx x --api-key k", ""))
        // Free text an agent wrote that happens to start the same way is its own.
        val written = "MCP server at the office, for tickets and builds."
        assertEquals(written, ConnectorDescriptions.safe(written, url))
    }
}
