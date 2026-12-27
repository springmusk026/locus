package dev.locus.feature.chat

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.LayoutDirection
import dev.locus.core.data.agent.RunState
import dev.locus.core.designsystem.Spacing
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test
import java.util.Locale

/** The on-device model's silence notice in the chat's dock, both themes and 200% font, and in the other languages. */
class ModelSilentScreenshots : ScreenshotTest() {
    @Test
    fun silent() = snap("chat-model-silent") {
        ChatScreen(
            state = Fx.state(Fx.conversation.take(1), title = "Debounce a search field", run = RunState(running = true, step = 1)),
            onBack = {},
            onOpenBrowser = {},
            onSend = {},
            onStop = {},
            onAnswer = { _, _ -> },
            onDismissMessages = {},
            onResume = {},
            modelSilent = true,
        )
    }

    @Test
    fun languages() = snap("chat-model-silent-languages", heightDp = 2000, variants = listOf(Variant.Light360, Variant.Dark411, Variant.Font200)) {
        Surface {
            Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                listOf("es", "pt", "zh-Hans", "ar").forEach { In(it) { ModelSilentBanner(onStop = {}, onSwitchModel = {}) } }
            }
        }
    }

    @Composable
    private fun In(language: String, content: @Composable () -> Unit) {
        val context = LocalContext.current
        val config = Configuration(LocalConfiguration.current).apply { setLocale(Locale.forLanguageTag(language)) }
        CompositionLocalProvider(
            LocalResources provides context.createConfigurationContext(config).resources,
            LocalLayoutDirection provides if (language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr,
            content = content,
        )
    }
}
