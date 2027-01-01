package dev.locus.core.data.attention

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import androidx.core.app.NotificationCompat
import dev.locus.core.data.R
import dev.locus.core.data.tasks.lookOf
import dev.locus.core.data.tasks.titleText
import dev.locus.core.linux.EngineText
import dev.locus.core.model.AppLockSettings
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskRunOutcome
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A finished reply as Android gets it (#975, docs/design/needs-you.md, "Finished"). */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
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
    fun `a muted chat's notice makes no sound, also while the chat is locked`() {
        for (lock in listOf(open, AskLock.of(AppLockSettings(lockedChats = setOf("c1"))))) {
            FinishedNotices.chat(context, "c1", done.copy(quiet = true), lock)
            assertEquals(Notification.GROUP_ALERT_SUMMARY, posted("c1").groupAlertBehavior)
            FinishedNotices.chat(context, "c2", done, lock)
            assertEquals(Notification.GROUP_ALERT_ALL, posted("c2").groupAlertBehavior)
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
    fun `a run that ended well is green, a failed one red, and a locked chat's doesn't say which`() {
        fun colorAfter(outcome: TaskOutcome, lock: AskLock = open): Int {
            FinishedNotices.chat(context, "c1", runEndNotice(outcome, researchGoal = null, reply = "Done"), lock)
            return posted("c1").color
        }
        assertEquals(context.getColor(R.color.data_notice_done), colorAfter(TaskOutcome.DONE))
        assertEquals(context.getColor(R.color.data_notice_failed), colorAfter(TaskOutcome.FAILED))
        val locked = AskLock.of(AppLockSettings(lockedChats = setOf("c1")))
        assertEquals(setOf(context.getColor(R.color.data_notice_locus)), setOf(colorAfter(TaskOutcome.DONE, locked), colorAfter(TaskOutcome.FAILED, locked)))
        // What a phone that hides the content shows on its lock screen is Locus's colour as well, with Lock Locus on or off.
        listOf(TaskOutcome.DONE, TaskOutcome.FAILED).forEach { outcome ->
            listOf(open, AskLock.of(AppLockSettings(enabled = true))).forEach { lock ->
                colorAfter(outcome, lock)
                val public = assertNotNull(posted("c1").publicVersion)
                assertEquals(context.getColor(R.color.data_notice_locus), public.color)
                assertEquals(posted("c1").channelId, public.channelId)
                assertFalse("Done" in words(public), words(public))
            }
        }
    }

    @Test
    fun `a scheduled run's colour goes with its title, and one that was stopped is neither`() {
        assertEquals(
            listOf(NoticeLook.DONE, NoticeLook.FAILED, NoticeLook.LOCUS),
            listOf(TaskRunOutcome.DONE, TaskRunOutcome.FAILED, TaskRunOutcome.STOPPED).map { lookOf(titleText("Morning news", it)) },
        )
    }

    @Test
    fun `research that reached its budget isn't a failure`() {
        assertEquals(NoticeLook.LOCUS, runEndNotice(TaskOutcome.BUDGET, researchGoal = "Compare phones", reply = null).look)
        assertEquals(NoticeLook.FAILED, runEndNotice(TaskOutcome.FAILED, researchGoal = "Compare phones", reply = null).look)
    }

    @Test
    fun `a sent reply is added under the message, and one that wasn't sent says so`() {
        FinishedNotices.chat(context, "c1", done, open)
        FinishedNotices.replied(context, "c1", "Ship it", open)
        assertEquals(listOf("Done\nAll 12 tests pass, see Main.kt.", "Ship it"), messages(posted("c1")).map { it.text.toString() })
        assertNull(posted("c1").actions)

        FinishedNotices.chat(context, "c1", done, open)
        FinishedNotices.notSent(context, "c1", open)
        val kept = messages(posted("c1"))
        assertEquals(listOf("Claude", "Locus"), kept.map { it.person?.name.toString() })
        assertEquals("Done\nAll 12 tests pass, see Main.kt.", kept.first().text.toString())
        assertEquals("Your reply wasn't sent\nOpen the chat to send it.", kept.last().text.toString())
    }

    @Test
    fun `a locked chat's reply that wasn't sent says only that`() {
        for (lock in listOf(AskLock.of(AppLockSettings(lockedChats = setOf("c1"))), AskLock.of(null))) {
            FinishedNotices.chat(context, "c1", done.copy(chat = "Move to Postgres"), open)
            FinishedNotices.notSent(context, "c1", lock)
            val n = posted("c1")
            assertTrue("Your reply wasn't sent" in words(n), words(n))
            assertFalse("tests" in words(n) || "Claude" in words(n), words(n))
            assertNull(NotificationCompat.getSubText(n))
        }
    }

    @Test
    fun `a reply to a chat that was deleted says so and points to no chat`() {
        FinishedNotices.chat(context, "c1", done, open)
        FinishedNotices.notSent(context, "c1", open, deleted = true)
        val n = posted("c1")
        assertTrue("Your reply wasn't sent" in words(n) && "This chat was deleted" in words(n), words(n))
        assertFalse("Open the chat" in words(n) || "tests" in words(n), words(n))
        assertNull(n.actions)
    }

    @Test
    fun `a chat's title shows beside the app's name unless the chat is locked or Lock Locus is on`() {
        val named = done.copy(chat = "Move to Postgres")
        fun title() = NotificationCompat.getSubText(posted("c1"))?.toString()
        FinishedNotices.chat(context, "c1", named, open)
        assertEquals("Move to Postgres", title())
        FinishedNotices.replied(context, "c1", "Ship it", open)
        assertEquals("Move to Postgres", title())
        FinishedNotices.notSent(context, "c1", open)
        assertEquals("Move to Postgres", title())
        for (lock in listOf(AppLockSettings(lockedChats = setOf("c1")), AppLockSettings(enabled = true), null)) {
            FinishedNotices.chat(context, "c1", named, AskLock.of(lock))
            assertNull(title(), "$lock")
        }
        assertEquals("Move to Postgres", chatNamed(" Move to Postgres ", "Claude"))
        assertEquals("Water the garden", chatNamed("Scheduled: Water the garden"))
        listOf(null, " ", "New chat", "Untitled chat", "Claude").forEach { assertNull(chatNamed(it, "Claude"), "$it") }
    }

    @Test
    fun `locking a chat takes down only its finished notice`() {
        listOf("c1", "c2").forEach { FinishedNotices.chat(context, it, done, open) }
        ChatNotices.of(context).clearFinished("c1")
        assertNull(shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(FinishedNotices.finishedId("c1")))
        posted("c2")
    }
}
