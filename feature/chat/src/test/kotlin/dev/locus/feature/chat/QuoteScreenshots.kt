package dev.locus.feature.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.dp
import dev.locus.core.agent.QuotedReplies
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.designsystem.floatingSurface
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.QuoteOrigin
import dev.locus.core.model.Role
import dev.locus.core.model.TokenUsage
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.feature.chat.Fx.msg
import dev.locus.feature.chat.agents.ExternalChatActions
import dev.locus.feature.chat.agents.ExternalChatHeader
import dev.locus.feature.chat.agents.ExternalChatScreen
import org.junit.Test

/** Quotes (docs/design/quote-reply.md): waiting above the box, the sheet that opens one, a sent message, an agent's chat. */
class QuoteScreenshots : ScreenshotTest() {
    private fun quote(text: String, comment: String = "") = QuotedReplies.passage(text, QuoteOrigin.NONE)!!.copy(comment = comment)

    private val one = listOf(quote("Cache the rendered page for five minutes, keyed by the user's locale and the page's last edit time."))

    private val several = listOf(
        quote("Use a mutex around the cache so two requests don't both rebuild it.", comment = "Isn't an actor simpler here?"),
        quote("Retry the upload three times with exponential backoff, starting at 500 ms."),
        quote("Step one. " + "Measure the slow requests on the staging server first, then compare with production. ".repeat(80) + "Finally, ship it.", comment = "Too long, cut this part"),
        quote("| Region | p95 |\n| eu | 420 ms |"),
    )

    @Composable
    private fun Composer(quotes: List<dev.locus.core.model.QuotedPassage>, text: String = "") = Surface(color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxWidth()) {
            LocusComposer(
                text = text, onTextChange = {}, settings = Fx.settings, actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {},
                quotes = ComposerQuotes(quotes, null, QuoteActions()),
            )
        }
    }

    @Test
    fun composerOneQuote() = snap("quote-composer-one", heightDp = 320) { Composer(one, "Why five minutes?") }

    /** Several waiting: one with a comment, one shortened; the list scrolls before it pushes the box away. */
    @Test
    fun composerSeveral() = snap("quote-composer-several", heightDp = 600) { Composer(several) }

    @Test
    fun cards() = snap("quote-cards", heightDp = 420) {
        Surface(color = MaterialTheme.colorScheme.background) {
            Column(Modifier.padding(16.dp).fillMaxWidth().floatingSurface()) { ComposerQuoteCards(ComposerQuotes(several, null, QuoteActions()), remember { FocusRequester() }) }
        }
    }

    @Test
    fun sheet() = snap("quote-sheet", heightDp = 1000) {
        QuoteSheet(several[2], onDone = {}, onRemove = {}, onDismiss = {})
    }

    @Test
    fun sentBubble() = snap("quote-sent") {
        val block = ModeNote.result(QuotedReplies.forModel(several.take(2))!!)
        ChatScreen(
            state = Fx.state(
                transcriptItems(
                    listOf(
                        msg("a0", Role.ASSISTANT, Part.Text("Here's the plan: use a mutex around the cache, and retry the upload three times.")),
                        msg("u1", Role.USER, Part.Text("[1] Isn't an actor simpler here?\n\nAnd is three retries enough?"), Part.Text(block)),
                        msg("a1", Role.ASSISTANT, Part.Text("An actor works too; three retries cover most blips."), usage = TokenUsage(6_200, 140)),
                    ),
                ),
                title = "Upload cache",
            ),
            onBack = {}, onOpenBrowser = {}, onSend = {}, onStop = {}, onAnswer = { _, _ -> }, onDismissMessages = {}, onResume = {},
        )
    }

    private val header = ExternalChatHeader(
        "Why is the nightly build slow?", AgentCatalog.builtIn.first { it.id == "claude-acp" }, ExternalWhere.Phone("projects/garden-app"),
        projectId = "p1", projectName = "garden-app",
    )

    @Test
    fun agentChat() = snap("quote-agent-chat") {
        val transcript = ExternalTranscript(
            items = listOf(
                ExternalItem.User("u0", "Why is the nightly build slow?", 0),
                ExternalItem.Agent("a1", "The slow part is `pip install`: it runs without a cache. Add a cache step keyed on `requirements.txt`, and split the tests in two shards."),
            ),
            next = 2,
        )
        ExternalChatScreen(
            header, true, ExternalChatState(phase = ExternalPhase.Ready, transcript = transcript), emptyMap(), null,
            ExternalChatActions(quotes = QuoteActions()),
            quotes = listOf(quote("Add a cache step keyed on `requirements.txt`", comment = "Where in the workflow?")),
        )
    }
}
