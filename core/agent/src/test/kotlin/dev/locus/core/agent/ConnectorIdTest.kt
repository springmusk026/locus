package dev.locus.core.agent

import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.Connector
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.home.homeTools
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A connector id is a file name, never a path, and an active connector is only ever replaced by a draft that exists. */
class ConnectorIdTest {
    private val base: File = Files.createTempDirectory("connector-ids").toFile()
    private val dir = File(base, "home").apply { mkdirs() }
    private val home = AgentHome(dir)

    private fun connector(id: String, host: String = "api.example.com") = Connector(
        id = id, name = id, description = "An API", baseUrl = "https://$host",
        operations = listOf(Connector.Operation("list", "List", "GET", "/items")),
    )

    private fun write(file: File, connector: Connector) {
        file.parentFile.mkdirs()
        file.writeText(AgentHome.json.encodeToString(Connector.serializer(), connector))
    }

    init {
        home.addConnector(connector("todoist"))
        home.draftConnector(connector("waiting"))
        write(File(base, "workspace/notes.json"), connector("notes"))
    }

    @AfterTest
    fun cleanup() {
        base.deleteRecursively()
    }

    private val notIds = listOf(
        "../connectors-drafts/waiting", "../../workspace/notes", "../connectors/todoist", "./todoist", "todoist/../todoist",
        File(base, "workspace/notes").absolutePath, "..", ".", "", "Todoist", "todoist.json", "a".repeat(49),
    )

    @Test
    fun `only the id of an active connector finds one`() = runTest {
        val call = homeTools(home, HttpClient(MockEngine { respond("reached") }), SecretResolver { null }, origins = { emptySet() }).first { it.spec.name == "connector_call" }
        fun args(id: String) = JsonObject(mapOf("connector" to JsonPrimitive(id), "operation" to JsonPrimitive("list")))
        for (id in notIds) {
            assertNull(home.connector(id), id)
            assertFalse(call.isObservation(args(id)), id)
            assertFailsWith<ToolException>(id) { call.execute(args(id)) }
        }
        assertNotNull(home.connector("todoist"))
        assertTrue("reached" in call.execute(args("todoist")).content)
    }

    @Test
    fun `changing a connector takes an id too`() {
        for (id in notIds) {
            assertFailsWith<IllegalArgumentException>(id) { home.approveConnector(id) }
            assertFailsWith<IllegalArgumentException>(id) { home.rejectConnector(id) }
            assertFailsWith<IllegalArgumentException>(id) { home.removeConnector(id) }
            assertFailsWith<IllegalArgumentException>(id) { home.addConnector(connector(id)) }
            assertFailsWith<IllegalArgumentException>(id) { home.draftConnector(connector(id)) }
        }
        assertTrue(File(base, "workspace/notes.json").isFile)
        assertEquals(listOf("todoist"), home.connectors().map { it.id })
        assertEquals(listOf("waiting"), home.connectorDrafts().map { it.id })
    }

    @Test
    fun `a linked file, or one that names another connector, isn't a connector`() {
        Files.createSymbolicLink(File(dir, "connectors/notes.json").toPath(), File(base, "workspace/notes.json").toPath())
        write(File(dir, "connectors/other.json"), connector("todoist", "elsewhere.example.com"))
        assertNull(home.connector("notes"))
        assertNull(home.connector("other"))
        assertEquals(listOf("api.example.com"), home.connectors().map { it.host })
    }

    @Test
    fun `approving a draft again leaves the active connector in place`() {
        home.draftConnector(connector("todoist", "new.example.com"))
        home.approveConnector("todoist")
        assertEquals("new.example.com", home.connector("todoist")?.host)

        val e = assertFailsWith<IllegalStateException> { home.approveConnector("todoist") }
        assertTrue("no draft" in e.message.orEmpty(), e.message)
        assertEquals("new.example.com", home.connector("todoist")?.host)
    }
}
