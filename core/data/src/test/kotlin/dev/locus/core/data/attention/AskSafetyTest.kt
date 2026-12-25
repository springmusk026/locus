package dev.locus.core.data.attention

import dev.locus.core.data.EnglishResources
import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.AcpPermissionOption
import dev.locus.core.data.attention.AttentionFixtures.allowOnce
import dev.locus.core.data.attention.AttentionFixtures.always
import dev.locus.core.data.attention.AttentionFixtures.permission
import dev.locus.core.data.attention.AttentionFixtures.reject
import dev.locus.core.linux.EngineText
import dev.locus.core.model.AppLockSettings
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a notification or Telegram may do without the chat (docs/design/needs-you.md, docs/design/app-lock.md):
 * never an "always" option, Allow and an agent's answers only with the phone unlocked, a locked chat (or a lock
 * not read yet) never named.
 */
class AskSafetyTest {
    private val rejectAlways = AcpPermissionOption("never", "Always reject", AcpOptionKind.REJECT_ALWAYS)

    @Test
    fun `Allow and Deny send only the once options, never an always one`() {
        // The fixture offers allow once, allow always and reject once.
        val ask = Attention.AgentPermission("c", "Claude", permission(1))
        assertEquals(allowOnce.id, ask.allowOnce)
        assertEquals(reject.id, ask.rejectOnce)
        assertEquals(allowOnce.id, AgentTelegram.option(ask, approve = true))
        assertEquals(reject.id, AgentTelegram.option(ask, approve = false))
        val sent = listOf(ask.allowOnce, ask.rejectOnce, AgentTelegram.option(ask, true), AgentTelegram.option(ask, false))
        assertFalse(always.id in sent)
    }

    @Test
    fun `with no reject-once option there is no Deny, and Telegram offers no buttons`() {
        val ask = Attention.AgentPermission("c", "Claude", permission(1, options = listOf(allowOnce, always, rejectAlways)))
        assertNull(ask.rejectOnce)
        assertNull(AgentTelegram.option(ask, approve = false))
        assertNull(AgentTelegram.request(ask).flags)
        // Only "always" to allow: no Allow either.
        val onlyAlways = Attention.AgentPermission("c", "Claude", permission(2, options = listOf(always, reject)))
        assertNull(onlyAlways.allowOnce)
        assertNull(AgentTelegram.request(onlyAlways).flags)
    }

    @Test
    fun `Allow, Continue and an agent's answers need the phone unlocked, lock on or off`() {
        val off = AppLockSettings()
        assertTrue(AskButton.ALLOW.unlock(off))
        assertTrue(AskButton.CONTINUE.unlock(off))
        assertTrue(AskButton.AGENT_ANSWER.unlock(off))
        assertFalse(AskButton.DENY.unlock(off))
        assertFalse(AskButton.STOP.unlock(off))
        // With Lock Locus on every button does.
        assertTrue(AskButton.entries.all { it.unlock(AppLockSettings(enabled = true)) })
        // Below Android 12 the unlock can't be enforced, so those buttons aren't offered at all.
        assertFalse(AskButton.AGENT_ANSWER.offered(off, sdk = 30))
        assertFalse(AskButton.ALLOW.offered(off, sdk = 30))
        assertTrue(AskButton.DENY.offered(off, sdk = 30))
        assertTrue(AskButton.AGENT_ANSWER.offered(off, sdk = 31))
        // With Lock Locus on they aren't offered at all (#686), Deny and Stop are; so with the lock not read yet.
        val on = AppLockSettings(enabled = true)
        AskButton.entries.forEach { assertEquals(!it.needsUnlock, it.offered(on, sdk = 31), "$it") }
        assertFalse(AskButton.ALLOW.offered(AskLock.of(null).privacy, sdk = 31))
    }

    @Test
    fun `an agent's question without its buttons lists every choice and says to open the chat`() {
        val request = AttentionFixtures.choiceForm(custom = false)
        val withButtons = EnglishResources.render(AttentionNotifier.agentQuestionText(request))
        val without = EnglishResources.render(AttentionNotifier.agentQuestionText(request, buttons = false))
        assertFalse("PostgreSQL" in withButtons, "every choice is a button: $withButtons")
        assertTrue("1. PostgreSQL" in without && "2. SQLite" in without, without)
        assertTrue(without.endsWith(EnglishResources.render(EngineText.Res(dev.locus.core.data.R.string.data_notif_agent_question_open))), without)
    }

    @Test
    fun `until the lock's settings are read every chat counts as locked`() {
        val unknown = AskLock.of(null)
        assertTrue(unknown.locked("any"))
        assertTrue(unknown.privacy.enabled)
        val known = AskLock.of(AppLockSettings(lockedChats = setOf("secret")))
        assertTrue(known.locked("secret"))
        assertFalse(known.locked("open"))
        assertFalse(known.privacy.enabled)
    }

    @Test
    fun `a locked chat's finished notice says only that it has news`() {
        val title = EngineText.Res(dev.locus.core.data.R.string.data_notif_run_done)
        val text = EngineText.Plain("The migration to Postgres is done; the password is in .env")
        val lock = AskLock.of(AppLockSettings(lockedChats = setOf("secret")))
        val end = EndNotice(title, text, from = EngineText.Plain("Claude"))
        val (shownTitle, shownText, from) = FinishedNotices.shown("secret", end, lock)
        assertNull(from, "a locked chat's notice is no message, so it gets no Reply")
        val words = EnglishResources.render(shownTitle) + "\n" + EnglishResources.render(shownText)
        assertFalse("Postgres" in words, words)
        assertEquals("Locus", EnglishResources.render(shownTitle))
        // Unknown lock: the same.
        assertFalse("Postgres" in EnglishResources.render(FinishedNotices.shown("open", end, AskLock.of(null)).text))
        // An unlocked chat keeps its words.
        assertEquals(end, FinishedNotices.shown("open", end, lock))
        assertNotNull(lock)
    }
}
