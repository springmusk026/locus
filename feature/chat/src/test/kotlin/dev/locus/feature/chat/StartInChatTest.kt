package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.FullyDrawnReporter
import androidx.activity.FullyDrawnReporterOwner
import androidx.activity.compose.LocalFullyDrawnReporterOwner
import androidx.activity.compose.ReportDrawn
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.database.ConversationDao
import dev.locus.core.database.ConversationEntity
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.testing.FakeDatabase
import dev.locus.core.testing.LocusDaos
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import dev.locus.feature.chat.agents.ExternalChatActions
import dev.locus.feature.chat.agents.ExternalChatHeader
import dev.locus.feature.chat.agents.ExternalChatScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A start in the last chat (docs/design/app-start.md): the start window stays until the chat says it's there
 * (`ReportDrawnWhen`), so not while it's looked up or read.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StartInChatTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val host = ViewModelHost()
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private var reported = false

    /** The chat's row, read when the test says. */
    private val row = MutableSharedFlow<ConversationEntity?>(replay = 1)

    private inner class SlowRow(val db: FakeDatabase = FakeDatabase()) : LocusDaos by db {
        override val conversationDao: ConversationDao = object : ConversationDao by db.conversationDao {
            override fun observe(id: String): Flow<ConversationEntity?> = row
        }
    }

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun close() {
        scenario?.close()
        runBlocking { host.clear() }
        scope.cancel()
    }

    /** [content] as MainActivity has it: its frame says it's there, unless the screen in it has more to wait for. */
    private fun show(content: @Composable () -> Unit) {
        val main = Handler(Looper.getMainLooper())
        val owner = object : FullyDrawnReporterOwner {
            override val fullyDrawnReporter = FullyDrawnReporter({ main.post(it) }) { reported = true }
        }
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                CompositionLocalProvider(LocalFullyDrawnReporterOwner provides owner) {
                    LocusTheme(darkTheme = false) {
                        ReportDrawn()
                        content()
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    /** Runs the main thread until the report comes, which is posted there; `waitUntil` only runs frames. */
    private fun awaitReport() = runBlocking {
        withTimeoutOrNull(WAIT_MS) {
            while (!reported) {
                compose.waitForIdle()
                delay(POLL_MS)
            }
        }
        assertTrue(reported, "the chat never says it's there")
    }

    private fun gate() = host.add(ChatGateViewModel(CHAT, TestGraph(scope, storage = SlowRow()).conversations))

    @Test
    fun `a chat being looked up isn't there yet, one that's gone is`() {
        val gate = gate()
        show { UnifiedChatRoute(CHAT, ChatGateNavigation(onBack = {}), viewModel = gate) }
        assertFalse(reported, "the start window goes while the chat is looked up")

        row.tryEmit(null)
        awaitReport()
        compose.onNodeWithText("This chat is gone").assertExists()
    }

    @Test
    fun `a coding agent's chat is there once it's read, not before`() {
        val gate = gate()
        var found by mutableStateOf(false)
        var header by mutableStateOf<ExternalChatHeader?>(null)
        show {
            // What the gate does when it found the chat: the agent's screen, whose own reading begins.
            if (!found) {
                UnifiedChatRoute(CHAT, ChatGateNavigation(onBack = {}), viewModel = gate)
            } else {
                ExternalChatScreen(header, if (header == null) null else true, ExternalChatState(phase = ExternalPhase.Ready), emptyMap(), null, ExternalChatActions())
            }
        }
        found = true
        compose.waitForIdle()
        assertFalse(reported, "the start window goes before the agent's chat is read")

        header = ExternalChatHeader("Port the API routes", AgentCatalog.builtIn.first { it.id == "claude-acp" }, ExternalWhere.Phone("projects/garden-app"))
        awaitReport()
    }

    private companion object {
        const val CHAT = "c1"
        const val WAIT_MS = 10_000L
        const val POLL_MS = 5L
    }
}
