package dev.locus.feature.chat.agents

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.feature.chat.A11yHost
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** An agent ready on its free models says so whole on the Agents screen: its chip was cut to "Ready · free m…". */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FreeModelsUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val host = A11yHost(compose)

    @Before fun setUp() = host.register()

    @After fun tearDown() = host.close()

    private fun check(ready: String, free: String) = listOf(1f, 2f).forEach { scale ->
        RuntimeEnvironment.setFontScale(scale)
        val row = AgentRow(AgentCatalog.find("opencode", emptyList())!!, AgentPhoneStatus.READY_NO_SIGN_IN)
        host.show { AgentsScreen(AgentsUiState(agents = listOf(row), loaded = true, explained = true), null, null, AgentsActions()) }
        val texts = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { node -> mutableListOf<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(it) } }
        for (words in listOf(ready, free)) {
            val shown = texts.filter { it.layoutInput.text.text == words }
            assertEquals(1, shown.size, "$words at $scale: ${texts.map { it.layoutInput.text.text }}")
            assertTrue((0 until shown[0].lineCount).none(shown[0]::isLineEllipsized), "$words is cut at $scale")
        }
        host.close()
    }

    @Test @Config(sdk = [36], qualifiers = "en-w360dp-h1400dp-mdpi")
    fun english() = check("Ready", "Free models")

    @Test @Config(sdk = [36], qualifiers = "es-w360dp-h1400dp-mdpi")
    fun spanish() = check("Listo", "Modelos gratuitos")

    @Test @Config(sdk = [36], qualifiers = "pt-w360dp-h1400dp-mdpi")
    fun portuguese() = check("Pronto", "Modelos gratuitos")

    @Test @Config(sdk = [36], qualifiers = "b+zh+Hans-w360dp-h1400dp-mdpi")
    fun chinese() = check("就绪", "免费模型")
}
