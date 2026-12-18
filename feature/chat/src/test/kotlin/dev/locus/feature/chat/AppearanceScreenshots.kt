package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.AppearanceSettings
import dev.locus.core.model.TranscriptTextSize
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test

/**
 * A chat under Settings → Appearance: the transcript at the smallest and largest text sizes (only the
 * messages change; the header, composer and chrome stay), and on pure black.
 */
class AppearanceScreenshots : ScreenshotTest() {

    /** The conversation fixture, with its user message, Markdown reply and code block, in [appearance]. */
    @Composable
    private fun Conversation(appearance: AppearanceSettings, dark: Boolean = Locus.isDark) {
        LocusTheme(appearance, darkTheme = dark) {
            ChatScreen(
                state = Fx.state(Fx.conversation, title = "Debounce a search field"),
                onBack = {},
                onOpenBrowser = {},
                onSend = {},
                onStop = {},
                onAnswer = { _, _ -> },
                onDismissMessages = {},
                onResume = {},
                onVoiceMode = {},
            )
        }
    }

    @Test
    fun textSmall() = snap("chat-text-size-small", heightDp = 1200) {
        Conversation(AppearanceSettings(transcriptText = TranscriptTextSize.SMALL))
    }

    @Test
    fun textLarger() = snap("chat-text-size-larger", heightDp = 1600) {
        Conversation(AppearanceSettings(transcriptText = TranscriptTextSize.LARGER))
    }

    @Test
    fun pureBlack() = snap("chat-pure-black", heightDp = 1200, variants = listOf(Variant.Dark360, Variant.Dark411)) {
        Conversation(AppearanceSettings(pureBlack = true), dark = true)
    }
}
