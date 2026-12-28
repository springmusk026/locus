package dev.locus.feature.chat

import dev.locus.core.agent.home.MemoryAuthor
import dev.locus.core.data.setup.SetupChecklist
import dev.locus.core.database.ConversationDao
import dev.locus.core.database.ConversationEntity
import dev.locus.core.datastore.VaultAccess
import dev.locus.core.datastore.VaultState
import dev.locus.core.model.AppSettings
import dev.locus.core.model.SetupItem
import dev.locus.core.testing.FakeDatabase
import dev.locus.core.testing.LocusDaos
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What Home and an open chat wait for at a start (docs/design/app-start.md, "What the first screen waits for"): the
 * chats and the settings, not the vault, the library or the workspace. A guard: a new wait on one of those fails here.
 */
class HomeStartTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false, setupLater = setOf(SetupItem.Identity),
    )

    /** A vault whose key, once [close]d, takes as long to open as the test says, as a slow Keystore does at a start. */
    private class SlowVault : VaultAccess {
        private val opened = CountDownLatch(1)
        override val state = MutableStateFlow<VaultState>(VaultState.Ready)

        fun close() {
            state.value = VaultState.Locked
        }

        fun open() {
            state.value = VaultState.Ready
            opened.countDown()
        }

        override fun ensureOpen(): VaultState {
            opened.await(20, TimeUnit.SECONDS)
            return state.value
        }

        override fun reset(): VaultState = state.value
    }

    /** The database, counting how often the library is read: each read looks up the chat its one note was saved in. */
    private class CountingDaos(val db: FakeDatabase) : LocusDaos by db {
        var libraryReads = 0
        var fails = false
        override val conversationDao: ConversationDao = object : ConversationDao by db.conversationDao {
            override suspend fun get(id: String): ConversationEntity? {
                if (id == NOTE_CHAT) {
                    libraryReads++
                    if (fails) throw java.io.IOException("the disk said no")
                }
                return db.conversationDao.get(id)
            }
        }
    }

    private fun runTest(vault: SlowVault, body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        try {
            body()
        } finally {
            vault.open() // lets go of the thread that waits for it
            host.clear()
        }
    }

    private fun TestScope.graph(vault: VaultAccess, daos: LocusDaos = FakeDatabase()) =
        TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler), storage = daos, vault = vault)

    private fun TestGraph.homeModel() = host.add(
        ConversationsViewModel(
            conversations, settingsRepository, directory, runner, library, tasks, workspaceRepository,
            checklist = SetupChecklist(settingsRepository, linux, library),
        ),
    )

    @Test
    fun `a library read that fails doesn't end the counts`() = SlowVault().let { vault ->
        runTest(vault) {
            val daos = CountingDaos(FakeDatabase())
            val g = graph(vault, daos)
            g.home.saveMemory("units", "Metric units", "Use metric.", by = MemoryAuthor.AGENT, chatId = NOTE_CHAT)
            daos.fails = true
            val vm = g.homeModel()
            backgroundScope.launch { vm.uiState.collect {} }
            advanceTimeBy(5_000)
            assertEquals(0, assertIs<ConversationsUiState.Ready>(vm.uiState.value).counts.memories)
            assertTrue(daos.libraryReads > 0)

            daos.fails = false
            g.library.refresh()
            advanceTimeBy(5_000)
            assertEquals(1, assertIs<ConversationsUiState.Ready>(vm.uiState.value).counts.memories)
        }
    }

    private suspend fun TestGraph.chatWith(text: String): String {
        val id = conversations.create(ScriptedProvider.config.id).id
        conversations.appendUserMessage(id, text)
        return id
    }

    @Test
    fun `home shows its chats and the ask bar while the vault is still closed, and the counts follow`() = SlowVault().let { vault ->
        runTest(vault) {
            val g = graph(vault)
            g.home.saveMemory("units", "Metric units", "Use metric.", by = MemoryAuthor.USER)
            val chat = g.chatWith("hello")
            vault.close()
            val vm = g.homeModel()
            backgroundScope.launch { vm.uiState.collect {} }
            backgroundScope.launch { vm.composer.collect {} }
            runCurrent()

            val first = assertIs<ConversationsUiState.Ready>(vm.uiState.value, "home waited for the vault")
            assertEquals(listOf(chat), first.rows.map { it.conversation.id })
            assertEquals(ScriptedProvider.config.id, vm.composer.value.settings.provider?.id)
            assertEquals(0, first.counts.memories)

            vault.open()
            val counted = vm.uiState.first { it is ConversationsUiState.Ready && it.counts.memories == 1 } as ConversationsUiState.Ready
            assertEquals(first.rows, counted.rows)
        }
    }

    @Test
    fun `an open chat shows while the vault is still closed`() = SlowVault().let { vault ->
        runTest(vault) {
            val g = graph(vault)
            val chat = g.chatWith("hello")
            vault.close()
            val vm = host.add(
                ChatViewModel(
                    chat, g.conversations, g.settingsRepository, g.directory, g.runner, g.browser, g.workspaceRepository, g.library, g.workspace,
                    g.onDevice, g.sentRequests, g.sideQuestions, g.changes, g.compute, g.receipts,
                ),
            )
            backgroundScope.launch { vm.uiState.collect {} }
            runCurrent()

            assertTrue(!vm.uiState.value.loading, "the chat waited for the vault")
            assertEquals(1, vm.uiState.value.items.size)
        }
    }

    @Test
    fun `home reads the library once, for everything on it that shows some of it`() = SlowVault().let { vault ->
        runTest(vault) {
            val daos = CountingDaos(FakeDatabase())
            val g = graph(vault, daos)
            g.home.saveMemory("units", "Metric units", "Use metric.", by = MemoryAuthor.AGENT, chatId = NOTE_CHAT)
            // The first read ever notes in the vault which address each key is for, and reads again for that.
            g.library.library.first { it.memory.isNotEmpty() }
            advanceTimeBy(5_000)
            daos.libraryReads = 0
            val vm = g.homeModel()
            backgroundScope.launch { vm.uiState.collect {} }
            backgroundScope.launch { vm.composer.collect {} }
            vm.uiState.first { it is ConversationsUiState.Ready && it.counts.memories == 1 }
            advanceTimeBy(5_000)
            runCurrent()

            assertEquals(1, daos.libraryReads)

            // The agent saved something: one more read, whoever is looking.
            g.library.refresh()
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(2, daos.libraryReads)
        }
    }

    private companion object {
        const val NOTE_CHAT = "note-chat"
    }
}
