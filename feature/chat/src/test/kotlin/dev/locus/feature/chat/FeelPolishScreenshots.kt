package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import dev.locus.core.model.Part
import dev.locus.core.model.ReceiptCost
import dev.locus.core.model.Role
import dev.locus.core.model.SavedPrompt
import dev.locus.core.model.TokenUsage
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import dev.locus.feature.chat.Fx.msg
import org.junit.Test

/**
 * A reply's one-fact footer and its details, saved prompts' readable previews in the `/` list, and inline code
 * as chips (docs/design/design-system.md, "Haptics" and the chat's footer and inline code).
 */
class FeelPolishScreenshots : ScreenshotTest() {

    @Composable
    private fun Chat(state: ChatUiState) = ChatScreen(
        state = state,
        onBack = {},
        onOpenBrowser = {},
        onSend = {},
        onStop = {},
        onAnswer = { _, _ -> },
        onDismissMessages = {},
        onResume = {},
        onVoiceMode = {},
    )

    /** A finished task whose price is known: the footer says only its cost. */
    @Test
    fun footerCost() = snap("message-footer-cost") {
        val priced = Fx.finished.map { item ->
            if (item is ChatItem.Assistant && item.receipt != null) item.copy(receipt = item.receipt.copy(cost = ReceiptCost(0.042, partial = false))) else item
        }
        Chat(Fx.state(priced))
    }

    private val replyOnly = transcriptItems(
        listOf(
            msg("u1", Role.USER, Part.Text("What does `git rebase --onto` do?")),
            msg(
                "a1", Role.ASSISTANT,
                Part.Text(
                    "It moves a range of commits onto a new base. `git rebase --onto main feature~3 feature` takes the last three " +
                        "commits of `feature` and replays them on `main`, leaving out anything older.\n\n" +
                        "Use it when a branch was started from the wrong place: pass the commit *before* the first one you want to keep.",
                ),
                usage = TokenUsage(8_640, 60, cacheRead = 6_000),
            ),
        ),
    )

    /** A reply that finished no task: the footer says what the turn used. */
    @Test
    fun footerTokens() = snap("message-footer-tokens") {
        Chat(Fx.state(replyOnly, title = "git rebase --onto"))
    }

    /** The fact opens the reply's details: tokens in with the cache share, and tokens out. */
    @Test
    fun footerDetails() = snapAfter("message-footer-details", listOf(Step.Tap("8.7k tokens"))) {
        Chat(Fx.state(replyOnly, title = "git rebase --onto"))
    }

    /** Inline code in prose, one span wrapping onto the next line: tight chips, not line-tall grey blocks. */
    @Test
    fun inlineCode() = snap("chat-inline-code") {
        val items = transcriptItems(
            listOf(
                msg("u1", Role.USER, Part.Text("Why does the checkout test fail?")),
                msg(
                    "a1", Role.ASSISTANT,
                    Part.Text(
                        "Stripe v18 replaced `payment_method_types` with `automatic_payment_methods`, so `createPayment()` sends a field " +
                            "the API rejects. The mock in `payment.test.ts` still returns the old shape, and " +
                            "`expect(intent.client_secret).toBeDefined()` fails on `undefined`.\n\n" +
                            "- Run `npm test -- checkout` to see only these.\n" +
                            "- A `{ enabled: true }` object is all it needs.",
                    ),
                ),
            ),
        )
        Chat(Fx.state(items, title = "Fix checkout tests"))
    }

    /** Saved prompts with fields and variables: each reads as words with its fields in brackets, never `{{field:…}}`. */
    @Test
    fun slashFields() = snap("composer-slash-fields", heightDp = 700) {
        val prompts = listOf(
            SavedPrompt("a", "Translate", "Translate into {{field:Language|Spanish}}, keeping a {{field:Tone|friendly}} tone:\n\n{{selection}}"),
            SavedPrompt("b", "Daily standup", "Write my standup for {{date}} from these notes:\n{{clipboard}}"),
            SavedPrompt("c", "Review a PR", "{{field:Repository}} #{{field:Number}}: review it for bugs first, style second."),
            SavedPrompt("d", "Bug report", "Turn this into a bug report with steps to reproduce."),
        )
        LocusComposer(
            text = "/", onTextChange = {}, settings = Fx.settings, actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {},
            onAsideChange = {}, prompts = ComposerPrompts(prompts, pick = { _, _, _ -> }, open = {}, insertion = null, consumed = {}),
        )
    }
}
