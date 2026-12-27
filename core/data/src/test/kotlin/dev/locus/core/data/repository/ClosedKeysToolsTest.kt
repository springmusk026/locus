package dev.locus.core.data.repository

import android.content.ContextWrapper
import dev.locus.core.agent.ToolRegistry
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.tools.QuestionDesk
import dev.locus.core.model.DeviceIntegrations
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.TestVault
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The tools that hand text on refuse while the saved keys can't be read; the ones that only show text on the phone don't. */
class ClosedKeysToolsTest {
    private fun args(vararg pairs: Pair<String, String>) = JsonObject(pairs.associate { (k, v) -> k to JsonPrimitive(v) })

    @Test
    fun `copying to the clipboard waits for the saved keys`() = runTest {
        val vault = TestVault(open = false)
        val g = TestGraph(backgroundScope, vault = vault)
        val copy = g.tools.registry[DeviceIntegrations.COPY]!!
        val e = assertFailsWith<KeysClosedException> { copy.execute(args("text" to "hello")) }
        assertTrue("so nothing was sent" in e.message!!, e.message)
        vault.setOpen(true)
        // No phone in this graph to copy to: it got past the check.
        assertTrue("clipboard" in copy.execute(args("text" to "hello")).content)
    }

    @Test
    fun `a deploy doesn't start`() = runTest {
        val vault = TestVault(open = false)
        val g = TestGraph(backgroundScope, vault = vault)
        val tools = ToolRegistry(
            ToolCatalog.allTools(
                g.workspace, g.httpClient, g.browser, g.linux, g.home, SecretResolver { "token" }, g.mcp, g.ssh, g.settingsRepository,
                ContextWrapper(null), dev.locus.core.data.script.SandboxScriptEngine(g.context), g.conversations, QuestionDesk(),
                knownSecrets = { g.secrets.valuesForScrubbing() }, secretsToSend = { g.secrets.valuesToSend() },
                subagents = { error("not started in this test") },
            ),
        )
        File(g.workspace.base, "site").apply { mkdirs() }.let { File(it, "index.html").writeText("<p>hi</p>") }
        for (name in listOf("netlify_deploy", "vercel_deploy", "cloudflare_deploy_static", "supabase_function_deploy")) {
            val tool = tools[name] ?: error("no $name")
            assertFailsWith<KeysClosedException>(name) { tool.execute(args("path" to "site", "name" to "site", "site" to "site", "project" to "site", "project_ref" to "abcdefghijklmnopqrst", "slug" to "site")) }
        }
        assertEquals(emptyList(), g.requests.filter { it.method.value != "GET" })
    }
}
