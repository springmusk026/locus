package dev.locus.feature.library

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.runtime.snapshots.Snapshot
import dev.locus.core.data.connectors.ConnectorTemplates
import dev.locus.core.data.mcp.McpTemplates
import dev.locus.core.screenshot.Step
import dev.locus.core.screenshot.recreateAfter
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The MCP template, local MCP server and service-template forms keep a typed key or variable in memory only (#595):
 * their saved state (what goes into the Bundle Android may write to disk) holds the other fields but never the secret.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FormSecretsStateTest {
    private val secret = "sk_violet_harbor_lamp_42"

    private fun <T : Any> Saver<T, Any>.saved(value: T): Any? = with(this) { SaverScope { true }.save(value) }

    private fun <T : Any> Saver<T, Any>.restored(value: T): T? = saved(value)?.let { restore(it) }

    // In a snapshot of its own: a write to the global snapshot outside any composition would leave Compose's global
    // apply scheduler (shared by every Robolectric test in this JVM) waiting.
    private fun inSnapshot(block: () -> Unit) = Snapshot.withMutableSnapshot(block)

    @Test
    fun `an MCP template's key stays out of saved state`() = inSnapshot {
        val render = McpTemplates.byId("render")!!
        val key = mutableStateOf("")
        val form = TemplateForm(render, key).apply { this.key = secret; url = "https://mcp.render.com/mcp?x=1"; useSavedKey = true }
        val saver = TemplateForm.saver(render, key, emptyMap())
        assertFalse(secret in saver.saved(form).toString())
        val back = saver.restored(form)!!
        assertEquals("https://mcp.render.com/mcp?x=1", back.url)
        assertTrue(back.useSavedKey)
        // The key comes back from memory, through the form.
        assertEquals(secret, back.key)
        assertEquals(secret, key.value)
    }

    @Test
    fun `an MCP template's variables stay out of saved state`() = inSnapshot {
        val brave = McpTemplates.byId("brave-local")!!
        val env = mapOf("BRAVE_API_KEY" to mutableStateOf(""))
        val form = TemplateForm(brave, envStates = env).apply { this.env = mapOf("BRAVE_API_KEY" to secret) }
        assertEquals(listOf("BRAVE_API_KEY" to secret), form.envPairs())
        assertTrue(form.isValid)
        val saver = TemplateForm.saver(brave, mutableStateOf(""), env)
        assertFalse(secret in saver.saved(form).toString())
        assertEquals(mapOf("BRAVE_API_KEY" to secret), saver.restored(form)!!.env)
    }

    @Test
    fun `a local MCP server's variable values stay out of saved state`() = inSnapshot {
        val values = mutableStateOf("")
        val form = LocalMcpForm().apply {
            command = "npx -y some-server"
            args = "--port\n8080"
            env.add("API_KEY" to secret)
            env.add("REGION" to "eu:west")
        }
        val saver = LocalMcpForm.saver(values)
        val saved = saver.saved(form)
        assertFalse(secret in saved.toString())
        // Saving puts the values in the state it was given (memory), one per row, beside the names it saves.
        assertEquals(listOf(secret, "eu:west"), LocalMcpForm.decodeValues(values.value))
        // Values kept in memory (a rotation): they fill the rows again.
        val back = saver.restore(saved!!)!!
        assertEquals("npx -y some-server", back.command)
        assertEquals("--port\n8080", back.args)
        assertEquals(listOf("API_KEY" to secret, "REGION" to "eu:west"), back.env.toList())
        // Nothing in memory (the process died): the rows come back by name, their values empty.
        values.value = ""
        assertEquals(listOf("API_KEY" to "", "REGION" to ""), saver.restore(saved)!!.env.toList())
        // Values that don't match the rows (one per row) are left out rather than put in the wrong row.
        values.value = LocalMcpForm.encodeValues(listOf(secret))
        assertEquals(listOf("API_KEY" to "", "REGION" to ""), saver.restore(saved)!!.env.toList())
    }

    @Test
    fun `local MCP values read back as written`() {
        val values = listOf("", "a:b", "12:x", "ü🙂\n")
        assertEquals(values, LocalMcpForm.decodeValues(LocalMcpForm.encodeValues(values)))
        assertEquals(emptyList(), LocalMcpForm.decodeValues(""))
        assertEquals(null, LocalMcpForm.decodeValues("9:short"))
    }

    @Test
    fun `a service template's key stays out of saved state`() = inSnapshot {
        val key = mutableStateOf("")
        val form = ServiceForm("rss.example.com", key).apply { username = "ana"; this.key = secret }
        val saver = ServiceForm.saver(key)
        assertFalse(secret in saver.saved(form).toString())
        val back = saver.restored(form)!!
        assertEquals("rss.example.com", back.address)
        assertEquals("ana", back.username)
        assertEquals(secret, back.key)
    }

    @Test
    fun `a typed service key survives a rotation`() {
        val miniflux = checkNotNull(ConnectorTemplates.byId("miniflux"))
        val (before, after) = recreateAfter(listOf(Step.Type("rss.example.com", 0), Step.Type(secret, 1))) {
            ServiceTemplateSheet(
                miniflux, ServiceSetup(), dev.locus.core.designsystem.rememberLocalNetworkGate(),
                onTest = { _, _, _ -> }, onAdd = { _, _, _ -> }, onEdited = {}, onDismiss = {},
            )
        }
        val dots = "•".repeat(secret.length)
        assertTrue(before.shows(dots), before.texts.toString())
        assertTrue(after.shows(dots), after.texts.toString())
        assertTrue(after.shows("rss.example.com"), after.texts.toString())
    }

    @Test
    fun `a local MCP server's typed value survives a rotation`() {
        val (before, after) = recreateAfter(listOf(Step.Tap("Add variable"), Step.Type("API_KEY", 2), Step.Type(secret, 3))) {
            val form = rememberLocalMcpForm()
            androidx.compose.foundation.layout.Column { LocalMcpFields(form, linuxInstalled = true, onOpenLinux = {}, onExample = {}) }
        }
        val dots = "•".repeat(secret.length)
        assertTrue(before.shows(dots), before.texts.toString())
        assertTrue(after.shows("API_KEY"), after.texts.toString())
        assertTrue(after.shows(dots), after.texts.toString())
    }
}
