package dev.locus.core.data.attention

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import androidx.core.app.NotificationCompat
import dev.locus.core.linux.EngineText
import dev.locus.core.model.AppLockSettings
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A finished reply as Android gets it (#975, docs/design/needs-you.md, "Finished"). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class FinishedNoticesTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val open = AskLock.of(AppLockSettings())
    private val done = EndNotice(EngineText.Plain("Claude finished"), requireNotNull(FinishedNotices.words("## Done\n\nAll **12** tests pass, see `Main.kt`.")), from = EngineText.Plain("Claude"))

    private fun posted(chatId: String): Notification =
        assertNotNull(shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(FinishedNotices.finishedId(chatId)))

    private fun messages(n: Notification) = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)?.messages.orEmpty()

    private fun words(n: Notification): String = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT)
        .mapNotNull { n.extras.getCharSequence(it) }.joinToString("\n") + messages(n).joinToString { "${it.person?.name} ${it.text}" }

    @Test
    fun `a reply is a plain-text message from who wrote it, with one Reply that asks for the unlock and works once`() {
        FinishedNotices.chat(context, "c1", done, open)
        val n = posted("c1")
        val message = messages(n).single()
        assertEquals("Claude", message.person?.name)
        assertEquals("Done\nAll 12 tests pass, see Main.kt.", message.text.toString())
        val reply = n.actions.single()
        assertEquals("Reply", reply.title)
        assertTrue(reply.isAuthenticationRequired)
        assertEquals(1, reply.remoteInputs.size)
        val pending = shadowOf(reply.actionIntent)
        assertNotEquals(0, pending.flags and PendingIntent.FLAG_ONE_SHOT)
        assertEquals("c1" to "Thanks", FinishedReplyIntents.reply(pending.savedIntent.dataString, " Thanks "))
    }

    @Test
    fun `each chat's Reply names its own chat, also for ids that hash alike`() {
        assertEquals("Aa".hashCode(), "BB".hashCode())
        listOf("Aa", "BB").forEach { FinishedNotices.chat(context, it, done, open) }
        val pending = listOf("Aa", "BB").map { requireNotNull(AttentionActions(context).finishedReply(it, open)?.actionIntent) }
        assertEquals(listOf("Aa", "BB"), pending.map { FinishedReplyIntents.reply(shadowOf(it).savedIntent.dataString, "x")?.first })
    }

    @Test
    fun `a locked chat, or any before the lock is read, says nothing and offers no Reply`() {
        for (lock in listOf(AskLock.of(AppLockSettings(lockedChats = setOf("c1"))), AskLock.of(null))) {
            FinishedNotices.chat(context, "c1", done, lock)
            val n = posted("c1")
            assertFalse("tests" in words(n) || "Claude" in words(n), words(n))
            assertNull(n.actions)
        }
    }

    @Test
    fun `with Lock Locus on the lock screen shows none of it, and there's no Reply`() {
        FinishedNotices.chat(context, "c1", done, AskLock.of(AppLockSettings(enabled = true)))
        val n = posted("c1")
        assertNull(n.actions)
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        assertFalse("tests" in words(assertNotNull(n.publicVersion)))
    }

    @Test
    @Config(sdk = [30])
    fun `below Android 12 nothing can ask for the unlock, so there's no Reply`() {
        FinishedNotices.chat(context, "c1", done, open)
        assertNull(posted("c1").actions)
        assertEquals(1, messages(posted("c1")).size)
    }

    @Test
    fun `what Locus says about a run is no message and gets no Reply`() {
        FinishedNotices.chat(context, "c1", EndNotice(EngineText.Plain("Claude couldn't finish"), EngineText.Plain("Rate limited")), open)
        val n = posted("c1")
        assertTrue(messages(n).isEmpty())
        assertEquals("Claude couldn't finish", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertNull(n.actions)
    }

    @Test
    fun `a sent reply is added under the message, and one that wasn't sent says so`() {
        FinishedNotices.chat(context, "c1", done, open)
        FinishedNotices.replied(context, "c1", "Ship it", open)
        assertEquals(listOf("Done\nAll 12 tests pass, see Main.kt.", "Ship it"), messages(posted("c1")).map { it.text.toString() })
        assertNull(posted("c1").actions)

        FinishedNotices.notSent(context, "c1", open)
        assertTrue(messages(posted("c1")).isEmpty())
        assertTrue("Your reply wasn't sent" in words(posted("c1")))
    }
}
