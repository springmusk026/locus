package dev.locus.core.data.repository

import dev.locus.core.agent.home.Connector
import dev.locus.core.data.di.DataModule
import dev.locus.core.datastore.SecretStore
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Connectors in the Library: drafts, secrets stored where connectors can use them, and removal. */
class LibraryRepositoryTest {
    private fun draft(id: String, auth: Connector.Auth) = Connector(
        id = id, name = id, description = "d", baseUrl = "https://$id.example", auth = auth,
        operations = listOf(Connector.Operation("list", "List", path = "/items")),
    )

    @Test
    fun `an MCP server added with a token is active at once, its token stored for connectors only`() = runTest {
        val g = TestGraph(backgroundScope)
        g.library.addMcpServer(" My Server! ", " https://mcp.example.com/mcp ", "  tok-123  ")

        val entry = g.library.library.first().connectors.single()
        assertEquals("my-server", entry.connector.id)
        assertEquals("My Server!", entry.connector.name)
        assertEquals("https://mcp.example.com/mcp", entry.connector.baseUrl)
        assertEquals(Connector.Auth("bearer", secret = "my-server-token"), entry.connector.auth)
        assertFalse(entry.draft)
        assertTrue(entry.hasSecret)
        assertEquals("tok-123", DataModule.secretResolver(g.secrets).resolve("my-server-token"))
        // Nothing went over the network: a token means no sign-in check.
        assertTrue(g.requests.isEmpty())
    }

    @Test
    fun `MCP servers named in other scripts get their own ids and tokens`() = runTest {
        val g = TestGraph(backgroundScope)
        // Both used to become "note": the second replaced the first, and its token overwrote the first's.
        g.library.addMcpServer("我的服务器", "https://one.example.com/mcp", "tok-one")
        g.library.addMcpServer("خادمي", "https://two.example.com/mcp", "tok-two")

        val connectors = g.library.library.first { it.connectors.size == 2 }.connectors.map { it.connector }
        val ids = connectors.map { it.id }
        assertEquals(2, ids.toSet().size, ids.toString())
        ids.forEach { assertTrue(dev.locus.core.agent.home.AgentHome.SKILL_NAME.matches(it), it) }
        assertEquals(setOf("我的服务器", "خادمي"), connectors.map { it.name }.toSet())
        val resolver = DataModule.secretResolver(g.secrets)
        assertEquals("tok-one", resolver.resolve(connectors.first { it.name == "我的服务器" }.auth.secret))
        assertEquals("tok-two", resolver.resolve(connectors.first { it.name == "خادمي" }.auth.secret))
    }

    @Test
    fun `an MCP server's description names its host only, never a password, query or command line`() = runTest {
        val g = TestGraph(backgroundScope)
        g.library.addMcpServer("Query", "https://mcp.example.com?api_key=sk-live-1", "tok")
        g.library.addLocalMcpServer("Brave", "npx -y brave-search --api-key BSAk3yS3cr3t", listOf("--token", "tok-live-2"), emptyList())

        val connectors = g.library.library.first { it.connectors.size == 2 }.connectors.associate { it.connector.id to it.connector }
        assertEquals("MCP server at mcp.example.com", connectors.getValue("query").description)
        val local = connectors.getValue("brave").description
        assertEquals(LibraryRepository.LOCAL_SERVER_DESCRIPTION, local)
        listOf("BSAk3yS3cr3t", "tok-live-2", "npx").forEach { assertFalse(it in local, local) }
    }

    @Test
    fun `an MCP address with a user name or password is refused, in the app's words`() = runTest {
        val g = TestGraph(backgroundScope)
        val e = kotlin.test.assertFailsWith<dev.locus.core.linux.EngineInputException> { g.library.addMcpServer("Creds", "https://me:pw@mcp.example/mcp", "tok") }
        assertEquals(dev.locus.core.linux.EngineText.Res(dev.locus.core.data.R.string.data_address_user_info), e.text)
        assertTrue(g.library.library.first().connectors.isEmpty())
    }

    @Test
    fun `descriptions saved by an older Locus reach the model without the address's password, query or the command`() = runTest {
        val g = TestGraph(backgroundScope)
        // Saved as an older Locus saved them, before such addresses were refused.
        g.home.connectorsDir.mkdirs()
        listOf(
            Connector(id = "zap", kind = "mcp", name = "Zap", description = LibraryRepository.REMOTE_DESCRIPTION + "me:pw@mcp.example?api_key=sk-live-1",
                baseUrl = "https://me:pw@mcp.example?api_key=sk-live-1", createdBy = "user"),
            Connector(id = "brave", kind = "mcp", name = "Brave", description = LibraryRepository.LOCAL_DESCRIPTION + "npx brave --api-key BSAk3yS3cr3t",
                local = Connector.Local("npx brave --api-key BSAk3yS3cr3t"), createdBy = "user"),
        ).forEach { java.io.File(g.home.connectorsDir, "${it.id}.json").writeText(dev.locus.core.agent.home.AgentHome.json.encodeToString(Connector.serializer(), it)) }
        val prompt = g.home.snapshot().substringAfter("<available_connectors>").substringBefore("</available_connectors>")
        listOf("me:pw", "sk-live-1", "BSAk3yS3cr3t").forEach { assertFalse(it in prompt, "$it in $prompt") }
        assertTrue("MCP server at mcp.example" in prompt, prompt)
        assertTrue(LibraryRepository.LOCAL_SERVER_DESCRIPTION in prompt, prompt)
    }

    @Test
    fun `a drafted connector waits for review and its secret`() = runTest {
        val g = TestGraph(backgroundScope)
        g.home.draftConnector(draft("todo", Connector.Auth("bearer", secret = "todo-token")))
        var entry = g.library.library.first().connectors.single()
        assertTrue(entry.draft)
        assertFalse(entry.hasSecret)

        g.library.approveConnector("todo")
        g.library.setConnectorSecret("todo-token", "  sk-1  ", connectorId = "todo")
        entry = g.library.library.first { lib -> lib.connectors.single().hasSecret }.connectors.single()
        assertFalse(entry.draft)
        assertEquals("sk-1", g.secrets.get(SecretStore.connectorSecret("todo-token")))
    }

    @Test
    fun `adding a server again takes the place of the draft a backup left incomplete, and of no other draft`() = runTest {
        val g = TestGraph(backgroundScope)
        fun local(id: String, command: String) = Connector(id, kind = "mcp", name = id, description = "", local = Connector.Local(command))
        g.home.draftConnector(local("brave", "brave --api-key REMOVED"))
        g.home.draftConnector(local("files", "files-server --fast"))
        g.library.addLocalMcpServer("Brave", "brave --api-key-env KEY", emptyList(), emptyList())
        g.library.addLocalMcpServer("Files", "files-server", emptyList(), emptyList())
        assertEquals(listOf("brave", "files"), g.home.connectors().map { it.id })
        assertEquals(listOf("files"), g.home.connectorDrafts().map { it.id })
    }

    @Test
    fun `adding a server again also takes the place of an incomplete draft of the same name under another id`() = runTest {
        val g = TestGraph(backgroundScope)
        fun draft(id: String, name: String, command: String) = g.home.draftConnector(Connector(id, kind = "mcp", name = name, description = "", local = Connector.Local(command)))
        draft("brave-search", "Brave", "brave --api-key REMOVED")
        draft("brave-whole", "Brave", "brave")
        draft("other", "Other", "other --api-key REMOVED")
        g.library.addLocalMcpServer(" brave ", "brave --api-key x", emptyList(), emptyList())
        assertEquals(listOf("brave-whole", "other"), g.home.connectorDrafts().map { it.id })
    }

    @Test
    fun `an OAuth connector counts as set up only with its own session`() = runTest {
        val g = TestGraph(backgroundScope)
        g.home.addConnector(draft("notion", Connector.Auth("oauth", secret = "notion-oauth")).copy(kind = "mcp", operations = emptyList()))
        g.secrets.put(SecretStore.connectorSecret("notion-oauth"), "not a session")
        assertFalse(g.library.library.first().connectors.single().hasSecret)
        g.secrets.put(
            SecretStore.mcpOAuthSession("notion-oauth"),
            """{"issuer":"https://auth.test","clientId":"c","tokenEndpoint":"https://auth.test/token","resource":"https://notion.example","accessToken":"at"}""",
        )
        assertTrue(g.library.library.first { lib -> lib.connectors.single().hasSecret }.connectors.single().hasSecret)
    }

    @Test
    fun `connectors without auth need nothing, and removing one archives it`() = runTest {
        val g = TestGraph(backgroundScope)
        g.home.addConnector(draft("weather", Connector.Auth()))
        assertTrue(g.library.library.first().connectors.single().hasSecret)
        g.library.removeConnector("weather")
        assertTrue(g.library.library.first { it.connectors.isEmpty() }.connectors.isEmpty())
        assertNull(g.home.connector("weather"))
    }

    @Test
    fun `removing a server deletes its key and the address it was for, or its sign-in`() = runTest {
        val g = TestGraph(backgroundScope)
        for (auth in listOf(Connector.Auth("bearer"), Connector.Auth("header", name = "X-Api-Key"), Connector.Auth("query", name = "api_key"))) {
            g.library.addMcpServer("Notes", "https://notes.example/mcp", "sk-notes", sentAs = auth)
            assertEquals("sk-notes", g.secrets.get(SecretStore.connectorSecret("notes-token")))
            g.library.removeConnector("notes")
            assertNull(g.secrets.get(SecretStore.connectorSecret("notes-token")), auth.type)
            assertNull(g.secrets.get(SecretStore.connectorKeyOrigins("notes-token")), auth.type)
        }

        g.library.addLocalMcpServer("Files", "files-mcp", emptyList(), listOf("API_KEY" to "sk-files"))
        val name = g.home.connector("files")!!.secretNames.single()
        g.library.removeConnector("files")
        assertNull(g.secrets.get(SecretStore.connectorSecret(name)))

        g.home.addConnector(Connector("issues", "mcp", "Issues", "d", "https://issues.example/mcp", auth = Connector.Auth("oauth", secret = "issues-oauth")))
        g.secrets.put(SecretStore.mcpOAuthSession("issues-oauth"), "session")
        g.library.removeConnector("issues")
        assertNull(g.secrets.get(SecretStore.mcpOAuthSession("issues-oauth")))
    }

    @Test
    fun `a key another connector or a draft uses stays until the last one goes`() = runTest {
        val g = TestGraph(backgroundScope)
        // As an older Locus could save them: a shared name isn't refused when the user adds a connector.
        val key = Connector.Auth("bearer", secret = "shared")
        g.home.addConnector(draft("one", key))
        g.home.addConnector(draft("two", key))
        g.secrets.put(SecretStore.connectorSecret("shared"), "sk-shared")
        g.library.removeConnector("one")
        assertEquals("sk-shared", g.secrets.get(SecretStore.connectorSecret("shared")))
        g.library.removeConnector("two")
        assertNull(g.secrets.get(SecretStore.connectorSecret("shared")))

        // A draft that would replace a connector names its key: rejecting it leaves the connector as it was.
        g.library.addMcpServer("Notes", "https://notes.example/mcp", "sk-notes")
        g.home.draftConnector(g.home.connector("notes")!!.copy(description = "changed"))
        g.library.rejectConnector("notes")
        assertEquals("sk-notes", g.secrets.get(SecretStore.connectorSecret("notes-token")))
    }

    @Test
    fun `a server that can't be saved leaves the key of the one it would replace`() = runTest {
        val g = TestGraph(backgroundScope)
        g.library.addMcpServer("Notes", "https://notes.example/mcp", "sk-1")
        assertFailsWith<IllegalArgumentException> { g.library.addMcpServer("Notes", "ftp://other.example/mcp", "sk-2") }
        assertEquals("sk-1", g.secrets.get(SecretStore.connectorSecret("notes-token")))
        assertEquals(setOf("https://notes.example"), g.keyOrigins.read("notes-token"))
        assertFailsWith<IllegalArgumentException> { g.library.addMcpServer("New", "ftp://other.example/mcp", "sk-3") }
        assertNull(g.secrets.get(SecretStore.connectorSecret("new-token")))
    }

    @Test
    fun `rejecting a draft deletes the key added to it`() = runTest {
        val g = TestGraph(backgroundScope)
        g.home.draftConnector(draft("spam", Connector.Auth("bearer", secret = "spam-token")))
        g.library.setConnectorSecret("spam-token", "sk-spam", "spam")
        assertEquals("sk-spam", g.secrets.get(SecretStore.connectorSecret("spam-token")))
        g.library.rejectConnector("spam")
        assertNull(g.secrets.get(SecretStore.connectorSecret("spam-token")))
    }

    @Test
    fun `rejecting a draft removes it without activating anything`() = runTest {
        val g = TestGraph(backgroundScope)
        g.home.draftConnector(draft("spam", Connector.Auth("bearer", secret = "spam-token")))
        g.library.rejectConnector("spam")
        assertTrue(g.home.connectorDrafts().isEmpty())
        assertTrue(g.home.connectors().isEmpty())
    }
}
