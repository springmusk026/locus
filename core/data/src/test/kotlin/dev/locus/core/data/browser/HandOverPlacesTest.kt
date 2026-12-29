package dev.locus.core.data.browser

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.res.Resources
import dev.locus.core.browser.HandOver
import dev.locus.core.data.agent.NotificationPhrases
import dev.locus.core.data.agent.RunState
import dev.locus.core.data.agent.WaitingKind
import dev.locus.core.data.attention.Attention
import dev.locus.core.data.attention.AttentionItem
import dev.locus.core.data.attention.AttentionList
import dev.locus.core.data.attention.AttentionNotifier
import dev.locus.core.data.attention.attentionOf
import dev.locus.core.data.integrations.TelegramHandOver
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.data.needsyou.Waiting
import dev.locus.core.data.needsyou.needsYouFeed
import dev.locus.core.data.widget.NeedsYouKind
import dev.locus.core.data.widget.needsYouWidgetModel
import dev.locus.core.model.AppLockSettings
import dev.locus.core.model.AppLockStatus
import dev.locus.core.model.AppSettings
import dev.locus.core.model.LockSession
import dev.locus.core.model.TelegramRemoteSettings
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Everywhere outside the chat that says a browser waits for the user, and what each of them must not say. */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class HandOverPlacesTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    internal object Phrases : NotificationPhrases {
        override fun toolActivity(resources: Resources, tool: String) = tool
        override fun toolLabel(resources: Resources, tool: String, argumentsJson: String) = tool
        override fun budgetReached(resources: Resources, reached: dev.locus.core.agent.BudgetReached) = "Paused"
    }

    private val words = "Enter the code sent to +977 98"
    private val handed = mapOf("a" to HandOver(words))

    private fun feed(lock: AppLockStatus) =
        needsYouFeed(emptyMap(), emptyList(), emptyList(), mapOf("a" to "Pay the bill"), emptyMap(), lock, 0, handOvers = handed) { 7 }

    @Test
    fun `only a chat whose run the user follows waits for them`() = runTest {
        val states = mapOf("a" to RunState(running = true), "s" to RunState(running = true, scheduled = true), "idle" to RunState())
        val waiting = listOf("a", "s", "idle", "helper").associateWith { HandOver(it) }
        assertEquals(mapOf("a" to HandOver("a")), chatHandOvers(flowOf(states), flowOf(waiting)).first())
    }

    @Test
    fun `it is one item of the one list, without the agent's words`() {
        val item = attentionOf(emptyMap(), emptyMap(), setOf("a")).single()
        assertEquals("a:browser" to WaitingKind.BROWSER, item.key to item.kind)
        assertFalse(words in item.toString())
    }

    @Test
    fun `Needs you has the card, and a locked chat's says neither site nor words`() {
        val open = feed(AppLockStatus()).waiting.single() as Waiting.Browser
        assertEquals(HandOver(words) to "Pay the bill", open.handOver to open.chatTitle)
        val settings = AppLockSettings(enabled = true, lockedChats = setOf("a"))
        val locked = feed(AppLockStatus(settings = settings, available = true, session = LockSession())).waiting.single() as Waiting.Browser
        assertTrue(locked.redacted)
        assertNull(locked.handOver)
        assertFalse(words in locked.toString())
    }

    @Test
    fun `the widget says only that it waits`() {
        val rows = needsYouWidgetModel(feed(AppLockStatus()), AppLockSettings(), { it })
        assertEquals(NeedsYouKind.BROWSER, rows.items.single().kind)
        assertFalse(words in rows.toString())
        val locked = needsYouWidgetModel(feed(AppLockStatus()), AppLockSettings(lockedChats = setOf("a")), { it })
        assertEquals(NeedsYouKind.WAITING, locked.items.single().kind)
    }

    @Test
    fun `the notification says to open Locus and takes no reply`() = runTest {
        val g = TestGraph(backgroundScope)
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope)
        lock.loaded()
        AttentionNotifier(context, AttentionList.forTest(flowOf(listOf(Attention.HandOver("a"))), backgroundScope) { 5L }, lock, Phrases, backgroundScope).start()
        runCurrent()
        val posted = Shadows.shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.single()
        assertEquals("Locus needs you in the browser", posted.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("Open Locus to go on.", posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertTrue(posted.actions.isNullOrEmpty())
        assertFalse(words in posted.extras.toString())
    }

    private val item = AttentionItem(Attention.HandOver("tg"), 0)

    @Test
    fun `Telegram passes no code on while its task waits in the browser`() {
        assertTrue(TelegramHandOver.waits(listOf(item), "tg"))
        assertFalse(TelegramHandOver.waits(listOf(item), "other"))
        assertFalse(TelegramHandOver.waits(listOf(AttentionItem(Attention.AgentSignIn("tg", "Claude"), 0)), "tg"))
        assertTrue("Open Locus" in assertNotNull(TelegramHandOver.refusal("the code is 482913")))
        assertFalse("482913" in TelegramHandOver.refusal("482913").orEmpty())
        assertNull(TelegramHandOver.refusal("stop, never mind"))
    }

    @Test
    fun `the bot says it once for each time the task waits`() = runTest {
        val items = MutableStateFlow(emptyList<AttentionItem>())
        val chat = MutableStateFlow<String?>("tg")
        var said = 0
        backgroundScope.launch { TelegramHandOver.starts(items, chat).collect { said++ } }
        listOf(emptyList<AttentionItem>() to 0, listOf(item) to 1, listOf(item, AttentionItem(Attention.HandOver("b"), 0)) to 1, emptyList<AttentionItem>() to 1, listOf(item) to 2)
            .forEach { (now, times) ->
                items.value = now
                runCurrent()
                assertEquals(times, said)
            }
        // Remote mode off: nothing to say.
        chat.value = null
        runCurrent()
        items.value = emptyList()
        runCurrent()
        items.value = listOf(item)
        runCurrent()
        assertEquals(2, said)
    }

    @Test
    fun `the bot says to open Locus only in remote mode`() = runTest {
        val said = mutableListOf<String>()
        val settings = MutableStateFlow(AppSettings(telegramRemote = TelegramRemoteSettings(inbound = false, chatId = "tg")))
        backgroundScope.launch { TelegramHandOver.tell(flowOf(listOf(item)), settings) { said += it } }
        runCurrent()
        assertEquals(emptyList(), said)
        settings.value = AppSettings(telegramRemote = TelegramRemoteSettings(inbound = true, chatId = "tg"))
        runCurrent()
        assertTrue("Open Locus" in said.single() && "Don't send a sign-in code here" in said.single())
    }
}
