package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolContent
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalShortened
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test
import java.io.File

/** Items shortened for storage (docs/design/external-agents.md, "Storage"): with their full text to share, and without. */
class ExternalShortenedScreenshots : ScreenshotTest() {
    private val two = listOf(Variant.Light360, Variant.Dark360)
    private val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
    private val phone = ExternalChatHeader("Why do the tests fail?", claude, ExternalWhere.Phone("projects/garden-app"))
    private val marker = "\n\n[…]\n\n"

    private val run = AcpToolCall(
        "t1", "Run the full test suite", AcpToolKind.EXECUTE, AcpToolStatus.COMPLETED,
        content = listOf(AcpToolContent.Text("> garden-app@1.4.0 test\n> vitest run\n\n ✓ src/api/health.test.ts (2)" + marker + " Test Files  1 failed | 41 passed (42)\n      Tests  1 failed | 318 passed (319)")),
        input = "npm test",
    )

    private val transcript = ExternalTranscript(
        items = listOf(
            ExternalItem.User("u0", "Why do the tests fail on CI but not here?", 0),
            ExternalItem.Thought("h1", "The log is long. Look for the first failure, then the setup it depends on." + marker + "So the time zone is the difference.", shortened = ExternalShortened("h1.txt")),
            ExternalItem.Tool("c2", run, shortened = ExternalShortened("c2.txt")),
            ExternalItem.Agent(
                "a3",
                "One test fails: `formatDate` in `src/util/date.test.ts` expects **UTC**, and CI runs in another time zone." + marker + "Set `TZ=UTC` in the test script and it passes in both places.",
                shortened = ExternalShortened("a3.txt"),
            ),
        ),
        next = 4,
    )

    /** Kept on the phone for the reply and the tool call; the thought's was kept by an older version, so it has none. */
    private val kept = mapOf("c2" to File("c2.txt"), "a3" to File("a3.txt"))

    @Test
    fun shortenedWithFullText() = snap("external-shortened", variants = two + Variant.Font200) {
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Ready, transcript = transcript), emptyMap(), null, ExternalChatActions(), fullTexts = kept)
    }

    @Test
    fun shortenedNotKept() = snap("external-shortened-not-kept", variants = two) {
        ExternalChatScreen(phone, true, ExternalChatState(phase = ExternalPhase.Ready, transcript = transcript), emptyMap(), null, ExternalChatActions())
    }
}
