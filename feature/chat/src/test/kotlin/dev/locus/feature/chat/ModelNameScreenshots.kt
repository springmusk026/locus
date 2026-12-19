package dev.locus.feature.chat

import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test

/**
 * The model's name, not its id, where Home and the composer show it, with a long name at 200% font: it ends in an
 * ellipsis on one line and leaves the other controls in place.
 */
class ModelNameScreenshots : ScreenshotTest() {
    private val variants = listOf(Variant.Light360, Variant.Font200)

    /** Relative times count back from the real clock, so they read the same on every run. */
    private val now = System.currentTimeMillis()

    private val actions = HomeActions(
        onStart = {}, onNewChat = {}, onOpenConversation = {}, onOpenMessage = { _, _ -> }, onDelete = {}, onPin = { _, _ -> },
        onRename = { _, _ -> }, onSearch = {}, onOpenSettings = {}, onOpenLibrary = {}, onOpenTasks = {}, onOpenWorkspace = {},
        onOpenActivity = {}, onOpenAnalytics = {},
    )

    /** The composer's model pill on a hosted model with a long listed name (OpenRouter's). */
    @Test
    fun composerLongName() = snap("composer-model-long-name", heightDp = 300, variants = variants) {
        val settings = Fx.settings.copy(
            provider = Fx.router.copy(model = LONG_ID),
            controls = Fx.controls.copy(model = LONG_ID, modelName = LONG_NAME, modelOverridden = true),
        )
        LocusComposer(text = "", onTextChange = {}, settings = settings, actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {})
    }

    /** The composer's model pill on a hosted model no list names yet: the humanised id ("Claude Opus 5.5"). */
    @Test
    fun composerHumanisedId() = snap("composer-model-humanised", heightDp = 300, variants = variants) {
        LocusComposer(text = "", onTextChange = {}, settings = Fx.settings, actions = ComposerActions(), sheet = null, onSheet = {}, onSend = {})
    }

    /** Home's "Ready · <model>" line with the long name: one line, ending in an ellipsis. */
    @Test
    fun homeReadyLongName() = snap("home-ready-model-long-name", variants = variants) {
        val state = ConversationsUiState.Ready(
            rows = listOf(
                ConversationRow(
                    dev.locus.core.model.Conversation("c1", "Plan a 3-day trip to Lisbon", "r", "", now - 2 * HOUR, now - HOUR),
                    running = false, needsApproval = false, providerName = "OpenRouter", providerUrl = "https://openrouter.ai/api/v1", model = LONG_ID,
                ),
            ),
            hasProvider = true,
            defaultModel = DefaultModel("OpenRouter", "https://openrouter.ai/api/v1", LONG_ID, onDevice = false, name = LONG_NAME),
        )
        val composer = HomeComposer(Fx.settings.copy(provider = Fx.router.copy(model = LONG_ID), controls = Fx.controls.copy(model = LONG_ID, modelName = LONG_NAME)))
        ConversationsScreen(state, actions, composer = composer, now = now)
    }

    private companion object {
        const val LONG_ID = "anthropic/claude-sonnet-5-5-thinking-extended"
        const val HOUR = 3_600_000L
        const val LONG_NAME = "Anthropic: Claude Sonnet 5.5 Extended Thinking (1M context, beta)"
    }
}
