package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import dev.locus.core.data.agent.RunState
import dev.locus.core.designsystem.ListDetailPane
import dev.locus.core.designsystem.ListDetailPanes
import dev.locus.core.designsystem.windowTwoPane
import dev.locus.core.model.Conversation
import dev.locus.core.screenshot.FakeKeyboard
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test

/**
 * Home and a chat on a foldable, a tablet and a Chromebook (docs/design/adaptive-layout.md): the list and the chat
 * side by side at expanded width, the empty chat pane before one is open, a chat at medium width, a chat pane wider
 * than the transcript's cap, and the same chat on a phone, which is as before. Beside home, the open chat's row is
 * marked, and the keyboard lifts only the pane typed in.
 */
class AdaptiveScreenshots : ScreenshotTest() {

    private val now = System.currentTimeMillis()
    private val min = 60_000L
    private val hour = 60 * min

    private val actions = HomeActions(
        onStart = {}, onNewChat = {}, onOpenConversation = {}, onOpenMessage = { _, _ -> }, onDelete = {}, onPin = { _, _ -> },
        onRename = { _, _ -> }, onSearch = {}, onOpenSettings = {}, onOpenLibrary = {}, onOpenTasks = {}, onOpenWorkspace = {},
        onOpenActivity = {}, onOpenAnalytics = {},
    )

    private fun row(id: String, title: String, ago: Long, running: Boolean = false) = ConversationRow(
        Conversation(id, title, "a", "", now - ago - hour, now - ago),
        running = running, needsApproval = false, providerName = "Anthropic", providerUrl = "https://api.anthropic.com", model = "claude-opus-5-5",
    )

    private val home = ConversationsUiState.Ready(
        rows = listOf(
            row("c1", "Fix checkout tests", 2 * min, running = true),
            row("c4", "Debounce a search field", 5 * hour),
            row("c3", "Plan a 3-day trip to Lisbon", 7 * hour),
            row("c6", "Rename photos by date", 30 * hour),
        ),
        hasProvider = true,
        defaultModel = DefaultModel("Anthropic", "https://api.anthropic.com", "claude-opus-5-5", onDevice = false),
    )

    @Composable
    private fun Home(openChatId: String? = null) = ConversationsScreen(home, actions, composer = HomeComposer(Fx.settings), now = now, openChatId = openChatId)

    @Composable
    private fun Chat() = ChatScreen(
        state = Fx.state(
            Fx.conversation,
            title = "Debounce a search field",
            run = RunState(suggestions = listOf("Show it with a TextField", "How do I test the debounce?")),
        ),
        onBack = {},
        onOpenBrowser = {},
        onSend = {},
        onStop = {},
        onAnswer = { _, _ -> },
        onDismissMessages = {},
        onResume = {},
    )

    /** A landscape tablet or a Chromebook: the list, and the chat beside it with no back arrow. */
    @Test
    fun listAndChat() = snap("adaptive-list-chat", variants = expanded) {
        ListDetailPanes(list = { Home() }, detail = { Chat() })
    }

    /** The chat open beside home: its row on home is marked as selected. */
    @Test
    fun listAndChatMarked() = snap("adaptive-list-chat-marked", variants = expanded) {
        ListDetailPanes(list = { Home(openChatId = "c4") }, detail = { Chat() })
    }

    /** Typing in the chat: the keyboard lifts the chat's composer, and home's ask bar stays at the bottom. */
    @Test
    fun keyboardInChat() = snap("adaptive-keyboard-chat", variants = listOf(Variant.Light1280)) {
        FakeKeyboard(300.dp)
        ListDetailPanes(list = { Home(openChatId = "c4") }, detail = { Chat() }, typingIn = ListDetailPane.Detail)
    }

    /** Home alone at expanded width: the chat pane says what goes there. */
    @Test
    fun listAndNoChat() = snap("adaptive-list-no-chat", variants = expanded) {
        ListDetailPanes(list = { Home() }, detail = { NoChatOpen() })
    }

    /** A foldable or a small tablet: one screen at a time, as on a phone, with more room. */
    @Test
    fun chatMedium() = snap("adaptive-chat-medium", variants = listOf(Variant.Light700)) { Chat() }

    @Test
    fun homeMedium() = snap("adaptive-home-medium", variants = listOf(Variant.Light700)) { Home() }

    /** A chat pane wider than the transcript's cap (a wide Chromebook window): the transcript and composer stay in the middle. */
    @Test
    fun chatWidePane() = snap("adaptive-chat-wide-pane", variants = listOf(Variant.Light1280)) { Chat() }

    /** A phone: the same chat as always, edge to edge. */
    @Test
    fun chatCompact() = snap("adaptive-chat-compact", variants = listOf(Variant.Light360)) { Chat() }

    /**
     * A foldable as Play's foldable screenshots show it (1:1 and 4:3 inner, 10:16 outer), laid out as the app lays out
     * `[Home, Chat]` at that size: side by side where [windowTwoPane], otherwise the chat on its own.
     */
    @Test
    fun foldableHomeAndChat() = snap("adaptive-fold-home-chat", variants = Variant.foldable) {
        if (windowTwoPane()) ListDetailPanes(list = { Home(openChatId = "c4") }, detail = { Chat() }) else Chat()
    }

    /** Home alone on a foldable: beside the empty chat pane where two panes fit, otherwise on its own. */
    @Test
    fun foldableHome() = snap("adaptive-fold-home", variants = Variant.foldable) {
        if (windowTwoPane()) ListDetailPanes(list = { Home() }, detail = { NoChatOpen() }) else Home()
    }

    private val expanded = listOf(Variant.Light1280, Variant.Dark1280)
}
