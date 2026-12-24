package dev.locus.feature.chat

import dev.locus.core.data.needsyou.NeedsYouFeed
import dev.locus.core.model.ChatImportSource
import dev.locus.core.model.Conversation
import dev.locus.core.model.ImportedChats
import dev.locus.core.model.SetupItem
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** When Home's backup reminder shows, and which card has the one place (docs/design/backup.md, "The reminder on Home"). */
class HomeBackupOfferTest {
    private val now = 1_800_000_000_000L
    private val day = 24 * 60 * 60 * 1000L

    private fun chats(n: Int, age: Long = 0, title: String = "Chat", id: (Int) -> String = { "c$it" }) =
        List(n) { Conversation(id(it), title, null, "", createdAt = now - age, updatedAt = now) }

    @Test
    fun `twenty chats are worth a backup at once, nineteen new ones aren't`() {
        assertFalse(worthBackingUp(chats(19), now))
        assertTrue(worthBackingUp(chats(20), now))
    }

    @Test
    fun `five chats are after two weeks, four never`() {
        assertFalse(worthBackingUp(chats(5, age = 14 * day - 1), now))
        assertTrue(worthBackingUp(chats(5, age = 14 * day), now))
        assertTrue(worthBackingUp(chats(4) + chats(1, age = 20 * day), now))
        assertFalse(worthBackingUp(chats(4, age = 400 * day), now))
    }

    @Test
    fun `imported chats and scheduled runs don't count`() {
        val imported = chats(300, age = 400 * day) { ImportedChats.chatId(ChatImportSource.CHATGPT, "x$it") }
        val runs = chats(60, age = 30 * day, title = "Scheduled: Morning news · 12/1/26, 9:00 AM") { "r$it" }
        assertFalse(worthBackingUp(imported + runs + chats(4), now))
        assertTrue(worthBackingUp(imported + runs + chats(20), now))
    }

    private val ready = ConversationsUiState.Ready(rows = emptyList(), hasProvider = true, setup = listOf(SetupItem.Linux, SetupItem.Ssh))

    @Test
    fun `one card at a time, the backup before setup steps, nothing while the user is asked something`() {
        assertEquals(HomeOffer.Setup(SetupItem.Linux, 2), homeOffer(ready, offerBackup = false, waiting = false))
        assertEquals(HomeOffer.Setup(SetupItem.Linux, 2), homeOffer(ready, offerBackup = false, waiting = true))
        assertEquals(HomeOffer.Backup, homeOffer(ready, offerBackup = true, waiting = false))
        assertNull(homeOffer(ready, offerBackup = true, waiting = true))
        assertNull(homeOffer(ready.copy(hasProvider = false), offerBackup = true, waiting = false))
        assertNull(homeOffer(ready.copy(setup = emptyList()), offerBackup = false, waiting = false))
        assertFalse(NeedsYouFeed().asksUser())
    }
}
