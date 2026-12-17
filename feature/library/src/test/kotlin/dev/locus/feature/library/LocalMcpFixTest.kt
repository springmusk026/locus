package dev.locus.feature.library

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.home.Connector
import dev.locus.core.data.mcp.LocalMcpHealth
import dev.locus.core.data.repository.ConnectorEntry
import dev.locus.core.designsystem.FixWithAgentLinks
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.designsystem.ProvideFixWithAgent
import dev.locus.core.model.FixRequest
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** A local MCP server that didn't start offers "Fix with …" (docs/design/fix-with-agent.md); one that runs doesn't. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1600dp-mdpi")
class LocalMcpFixTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val asked = mutableListOf<FixRequest>()

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private val files = Connector(
        id = "files", kind = "mcp", name = "Files", description = "Reads and writes files under /workspace.",
        local = Connector.Local("npx -y @modelcontextprotocol/server-filesystem", listOf("/workspace", "it's here"), env = listOf(Connector.EnvVar("TOKEN", "files-token"))),
        createdBy = "user",
    )

    private fun show(health: LocalMcpHealth) {
        val links = FixWithAgentLinks(MutableStateFlow("Codex"), fix = { asked += it })
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    ProvideFixWithAgent(links) {
                        LocalMcpRow(ConnectorEntry(files, draft = false, hasSecret = true, health = health), onAddSecret = {}, onStart = {}, onStop = {}, onApprove = {}, onReject = {}, onRemove = {})
                    }
                }
            }
        }
        compose.onNodeWithText("Files").performClick()
    }

    @Test
    fun `a server that failed offers the fix with its command, exit code and stderr, and nothing of its environment`() {
        show(LocalMcpHealth.Failed("it exited with code 127", "sh: npx: not found"))
        compose.onNodeWithText("Fix with Codex").performClick()
        val request = asked.single()
        assertEquals(FixRequest.Kind.MCP_SERVER, request.kind)
        assertEquals("npx -y @modelcontextprotocol/server-filesystem '/workspace' 'it'\\''s here'", request.command)
        assertEquals(127, request.exitCode)
        assertEquals("sh: npx: not found", request.log)
        assertEquals("Files: Failed: it exited with code 127", request.what)
        // The environment stays out: not its variable, not the vault entry it names.
        listOf("TOKEN", "files-token").forEach { assertFalse(it in request.command.orEmpty() + request.log + request.what) }
        assertNull(request.serviceId)
    }

    @Test
    fun `a running server doesn't offer it`() {
        show(LocalMcpHealth.Running(since = 1_793_000_000_000L))
        compose.onNodeWithText("Fix with Codex").assertDoesNotExist()
    }
}
