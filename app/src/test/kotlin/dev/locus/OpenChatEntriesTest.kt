package dev.locus

import android.app.Application
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import dev.locus.core.data.lock.AppLock
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** MainActivity's own chat entries: one state per chat, and no screen that opens a chat around [AppNavigation.openChat]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class OpenChatEntriesTest {
    @Test
    fun `an open chat asked for a message keeps its entry's state`() = runTest {
        val lock = AppLock.forTest(TestGraph(backgroundScope).settingsRepository, device = { false }, scope = backgroundScope)
        val backStack = mutableListOf<NavKey>(ConversationsRoute)
        val entries = entryProvider {
            chatEntries(backStack, {}, lock, handDraft = { _, _ -> })
            agentEntries(backStack, {}, lock, handDraft = { _, _ -> })
        }
        val open = entries(ChatRoute("a", draft = "hi")).contentKey
        assertEquals(open, entries(ChatRoute("a", focusMessageId = "m1", focusAsk = 1)).contentKey)
        assertEquals(open, entries(ExternalChatRoute("a")).contentKey)
        assertNotEquals(open, entries(ChatRoute("b")).contentKey)
    }

    @Test
    fun `only a chat just made is put on the back stack directly`() {
        val direct = File("src/main/kotlin/dev/locus").walk().filter { it.extension == "kt" }.flatMap { file ->
            file.readLines().filter { Regex("""\b(add|openOnce)\(.*\b(External)?ChatRoute\(""").containsMatchIn(it) && "newChat {" !in it }.map { "${file.name}: ${it.trim()}" }
        }.toList()
        assertEquals(emptyList(), direct)
    }
}
