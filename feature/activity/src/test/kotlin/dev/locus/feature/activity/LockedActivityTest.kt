package dev.locus.feature.activity

import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.repository.ActivityRepository
import dev.locus.core.data.repository.AuditCounts
import dev.locus.core.database.AuditDao
import dev.locus.core.database.AuditEntity
import dev.locus.core.database.ConversationEntity
import dev.locus.core.designsystem.UiText
import dev.locus.core.model.AppLockSettings
import dev.locus.core.model.AppLockStatus
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.LockSession
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Activity leaves out what a hidden locked chat did (docs/design/app-lock.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LockedActivityTest {
    @get:Rule val main = MainDispatcherRule()

    private fun entry(id: String, chat: String) =
        AuditEntry(id, chat, "call-$id", "run_command", """{"command":"cat diary.txt"}""", ApprovalDecision.AUTO_ALLOWED, "", false, 0, 0)

    private val entries = listOf(entry("1", "diary"), entry("2", "helper-of-diary"), entry("3", "groceries"))
    private val parents = mapOf("helper-of-diary" to "diary")

    @Test
    fun `a locked chat's steps and its helpers' are left out until the session is unlocked`() {
        val locked = AppLockStatus(AppLockSettings(lockedChats = setOf("diary")), available = true)
        assertEquals(listOf("3"), visibleEntries(entries, locked) { parents[it] }.map { it.id })

        val unlocked = locked.copy(session = LockSession(unlocked = true))
        assertEquals(listOf("1", "2", "3"), visibleEntries(entries, unlocked) { parents[it] }.map { it.id })
    }

    @Test
    fun `nothing is left out when no chat is locked`() {
        assertEquals(entries, visibleEntries(entries, AppLockStatus(available = true)) { parents[it] })
    }

    /** However many chats are locked, the counts are read at most once each: all time's and today's. */
    @Test
    fun `counting without the locked chats takes one query, not one for each`() {
        val scope = CoroutineScope(SupervisorJob())
        try {
            val locked = (1..5).map { "locked-$it" }
            val g = TestGraph(scope, AppSettings(appLock = AppLockSettings(lockedChats = locked.toSet())))
            val now = System.currentTimeMillis()
            runBlocking {
                (locked + "groceries").forEach { chat ->
                    g.database.conversationDao.upsert(ConversationEntity(chat, chat, "", "", now, now))
                    g.database.auditDao.insert(AuditEntity("a-$chat", chat, "call-$chat", "read_file", "{}", ApprovalDecision.AUTO_ALLOWED.name, "", false, now, now))
                }
            }
            val queries = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            val counted = object : AuditDao by g.database.auditDao {
                override fun observeCounts(since: Long, conversationId: String?) = g.database.auditDao.observeCounts(since, conversationId).onStart { queries += "$since $conversationId" }
                override fun observeCountsByChat(since: Long) = g.database.auditDao.observeCountsByChat(since).onStart { queries += "$since by chat" }
            }
            val lock = AppLock.forTest(g.settingsRepository, { true }, scope)
            val vm = main.own(ActivityViewModel(ActivityRepository(counted, g.secrets), g.conversations, g.settingsRepository, lock))
            val state = runBlocking { withTimeout(10_000) { vm.uiState.first { !it.loading && it.days.isNotEmpty() } } }
            assertEquals(AuditCounts(1, 0), state.today)
            assertEquals(2, queries.count { "locked-" in it || "by chat" in it }, "$queries")
        } finally {
            scope.cancel()
        }
    }

    /**
     * Two chats and a helper of the locked one, all used today, over a real lock: the numbers over the list and the
     * page's name keep the locked chat to themselves as the list does.
     */
    @Test
    fun `a locked chat isn't counted or named while it's locked`() {
        val scope = CoroutineScope(SupervisorJob())
        try {
            val g = TestGraph(scope, AppSettings(appLock = AppLockSettings(lockedChats = setOf("diary"))))
            val now = System.currentTimeMillis()
            runBlocking {
                g.database.conversationDao.upsert(ConversationEntity("diary", "My diary", "", "", now, now))
                g.database.conversationDao.upsert(ConversationEntity("groceries", "Groceries", "", "", now, now))
                g.database.conversationDao.upsert(ConversationEntity("helper", "Research", "", "", now, now, parentConversationId = "diary", agentType = "research", hidden = true))
                listOf("diary", "helper", "groceries").forEach { chat ->
                    g.database.auditDao.insert(AuditEntity("a-$chat", chat, "call-$chat", "read_file", "{}", ApprovalDecision.AUTO_ALLOWED.name, "", chat != "groceries", now, now))
                }
            }
            val lock = AppLock.forTest(g.settingsRepository, { true }, scope)
            val vm = main.own(ActivityViewModel(ActivityRepository(g.database.auditDao, g.secrets), g.conversations, g.settingsRepository, lock))
            fun state(until: (ActivityUiState) -> Boolean) = runBlocking { withTimeout(10_000) { vm.uiState.first { !it.loading && until(it) } } }

            val locked = state { it.days.isNotEmpty() }
            assertEquals(listOf("groceries"), locked.days.flatMap { it.runs }.map { it.conversationId })
            assertEquals(AuditCounts(1, 0), locked.today, "neither the diary's step nor its helper's")
            assertEquals(1, locked.totalInScope)

            runBlocking { lock.setChatLocked("diary", false) }
            assertEquals(AuditCounts(3, 2), state { it.days.flatMap { d -> d.runs }.size == 3 && it.today.total == 3 }.today)
            vm.showChat("diary")
            assertEquals("My diary", (state { it.scopedHere }.scopeTitle as UiText.Plain).value)

            // Locked while its view is open: back to everything, without its name.
            runBlocking { lock.setChatLocked("diary", true) }
            val after = state { !it.scopedHere && it.today.total == 1 }
            assertNull(after.scopeTitle)
            assertEquals(AuditCounts(1, 0), after.today)
        } finally {
            scope.cancel()
        }
    }
}
