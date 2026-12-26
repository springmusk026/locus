package dev.locus.feature.chat

import dev.locus.core.data.attention.ChatNotices
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals

/** Locking a chat (docs/design/app-lock.md). */
class ChatLockViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    @Test
    fun `locking a chat takes down what its last run said, once it is locked`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings(), dispatcher = StandardTestDispatcher(testScheduler))
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope)
        val cleared = mutableListOf<Pair<String, Boolean>>()
        val notices = object : ChatNotices {
            override fun clear(chatIds: Collection<String>) = error("only the finished notice goes")
            override fun clearFinished(chatId: String) {
                cleared += chatId to (chatId in runBlocking { g.settingsRepository.current() }.appLock.lockedChats)
            }
        }
        val host = ViewModelHost()
        val vm = host.add(ChatLockViewModel(lock, g.conversations, notices))
        vm.setLocked("c1", true)
        advanceUntilIdle()
        assertEquals(listOf("c1" to true), cleared)
        vm.setLocked("c1", false)
        advanceUntilIdle()
        assertEquals(1, cleared.size)
        host.clear()
    }
}
