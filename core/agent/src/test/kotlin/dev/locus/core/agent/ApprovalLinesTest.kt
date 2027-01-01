package dev.locus.core.agent

import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.home.homeTools
import dev.locus.core.agent.tools.ProviderDraftStore
import dev.locus.core.agent.tools.ProviderDraftTool
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.agent.tools.workspaceTools
import dev.locus.core.model.ProviderDraft
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The approval lines of core/agent's tools that ask (docs/design/localization.md): each tool's `describe`
 * still says exactly the English it said before its line became data (the audit log's, the reviewer's),
 * and its [Tool.describeText] says the same English, so the card can word it in the user's language.
 */
class ApprovalLinesTest {
    private val base = Files.createTempDirectory("lines").toFile()
    private val ws = Workspace(File(base, "workspace"), File(base, "trash"))
    private val http = HttpClient(MockEngine { respond("") })

    private val tools: Map<String, Tool> = (
        workspaceTools(ws) +
            homeTools(AgentHome(File(base, "home")), http, SecretResolver { null }, origins = { emptySet() }) +
            ProviderDraftTool(
                object : ProviderDraftStore {
                    override suspend fun save(draft: ProviderDraft) = draft
                },
            )
        ).associateBy { it.spec.name }

    private fun args(json: String) = Json.parseToJsonElement(json) as JsonObject

    /** [name] with [json] says [english], and its line as data says the same. */
    private fun says(english: String, name: String, json: String) {
        val tool = assertNotNull(tools[name], name)
        val a = args(json)
        assertEquals(english, tool.describe(a), "$name $json")
        val line = assertNotNull(tool.describeText(a), "$name has no line as data")
        assertEquals(english, line.english, "$name $json")
    }

    @Test
    fun workspaceToolsSayWhatTheyAlwaysSaid() {
        says("Create notes.md (5 characters)", "write_file", """{"path":"notes.md","content":"hello"}""")
        File(ws.root, "old.md").writeText("x")
        says("Overwrite old.md (1 characters)", "write_file", """{"path":"old.md","content":"y"}""")
        says("Edit a.kt", "edit_file", """{"path":"a.kt"}""")
        says("Edit a.kt (1 changes)", "multi_edit", """{"path":"a.kt","edits":[{}]}""")
        says("Edit a.kt (0 changes)", "multi_edit", """{"path":"a.kt"}""")
        says("Move a → b/a", "move_path", """{"from":"a","to":"b/a"}""")
        says("Copy a → b", "copy_path", """{"from":"a","to":"b"}""")
        says("Delete old/ (recoverable from trash)", "delete_path", """{"path":"old/"}""")
        says("Create folder src", "make_directory", """{"path":"src"}""")
    }

    @Test
    fun memoryAndDraftsSayWhatTheyAlwaysSaid() {
        says("Remember “coffee”", "memory_save", """{"topic":"coffee","content":"oat"}""")
        says("Forget “coffee”", "memory_forget", """{"topic":"coffee"}""")
        says("Draft provider “Groq” at api.groq.com for your review", dev.locus.core.model.ProviderDrafts.TOOL, """{"name":"Groq","api_type":"openai_chat","base_url":"https://api.groq.com/openai/v1"}""")
        says("Draft provider “Local” at 192.168.1.5 for your review", dev.locus.core.model.ProviderDrafts.TOOL, """{"name":"Local","api_type":"openai_chat","base_url":"http://192.168.1.5:8080/v1"}""")
    }

    @Test
    fun aPluralLineCountsAndAnUnknownToolHasNone() {
        val line = tools.getValue("multi_edit").describeText(args("""{"path":"a.kt","edits":[{},{}]}"""))!!
        assertEquals(2, line.count)
        // A tool that doesn't ask has no line as data: the card shows its describe() as it is.
        assertEquals(null, tools.getValue("read_file").describeText(args("""{"path":"a"}""")))
    }
}
