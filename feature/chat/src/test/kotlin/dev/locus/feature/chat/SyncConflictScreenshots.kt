package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import dev.locus.core.screenshot.ScreenshotTest
import org.junit.Test

/**
 * The sync conflict banner in the chat's dock, above the composer, as the heat services banner is (chat-hot-paused).
 * Every variant: both themes, and 200% font, where the long names and the actions must wrap without cutting.
 */
class SyncConflictScreenshots : ScreenshotTest() {

    @Composable
    private fun Chat(conflict: ChatSyncConflict) = ChatScreen(
        state = Fx.state(Fx.conversation, title = "Debounce a search field"),
        onBack = {},
        onOpenBrowser = {},
        onSend = {},
        onStop = {},
        onAnswer = { _, _ -> },
        onDismissMessages = {},
        onResume = {},
        projectHeader = { ProjectChip("Garden app", onClick = {}) },
        syncConflict = conflict,
    )

    @Test
    fun short() = snap("chat-sync-conflict") {
        Chat(ChatSyncConflict("garden", "build-server", listOf("garden-app/src/search.ts", "garden-app/README.md")))
    }

    /** Over three files, "and N more"; long names and a long machine name wrap instead of pushing the buttons out. */
    @Test
    fun manyFiles() = snap("chat-sync-conflict-many") {
        Chat(
            ChatSyncConflict(
                "garden",
                "build-server-eu-central-1.northwind.internal",
                listOf(
                    "garden-app/src/checkout/PaymentRetryPolicyWithExponentialBackoffAndJitter.test.ts",
                    "garden-app/src/search/debounce.ts",
                    "garden-app/package-lock.json",
                    "garden-app/src/plants/api.ts",
                    "garden-app/src/plants/cache.ts",
                    "garden-app/CHANGELOG.md",
                ),
            ),
        )
    }

    /** One file: the singular title. */
    @Test
    fun oneFile() = snap("chat-sync-conflict-one") {
        Chat(ChatSyncConflict("garden", "mac-mini", listOf("garden-app/notes.md")))
    }
}
