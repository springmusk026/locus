package dev.locus.core.agent

import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import com.icegreen.greenmail.util.ServerSetupTest
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.integrations.checkNewMail
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import kotlinx.coroutines.runBlocking
import java.util.Properties
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The mail trigger's inbox check (docs/design/event-triggers.md) against GreenMail, an in-process IMAP server. */
class MailCheckTest {
    private val green = GreenMail(arrayOf(ServerSetupTest.SMTP, ServerSetupTest.IMAP).map { it.dynamicPort() }.toTypedArray<ServerSetup>()).apply { start() }
    private val agent = green.setUser("agent@locus.test", "agent@locus.test", "pw")
    private val secrets = SecretResolver {
        if (it == "integration-email") "smtp+insecure://agent@locus.test:pw@127.0.0.1:${green.smtp.port} imap+insecure://127.0.0.1:${green.imap.port}" else null
    }

    @AfterTest
    fun stop() = green.stop()

    private fun deliver(subject: String) {
        val msg = MimeMessage(Session.getInstance(Properties()))
        msg.setFrom(InternetAddress("ann@x.test"))
        msg.setRecipients(jakarta.mail.Message.RecipientType.TO, "agent@locus.test")
        msg.subject = subject
        msg.setText("body")
        msg.saveChanges()
        agent.deliver(msg)
    }

    @Test
    fun `a first check only records where the inbox stands`() = runBlocking {
        deliver("old")
        val first = checkNewMail(secrets, null, null)
        assertTrue(first.mail.isEmpty())
        assertEquals(0, first.unchecked)
        assertTrue(first.lastUid >= 1)
    }

    @Test
    fun `a long backlog reads headers of the newest only, counts the rest, and moves past all of it`() = runBlocking {
        deliver("old")
        val start = checkNewMail(secrets, null, null)
        repeat(30) { deliver("mail $it") }
        val check = checkNewMail(secrets, start.uidValidity, start.lastUid, scan = 10)
        assertEquals((20 until 30).map { "mail $it" }, check.mail.map { it.subject })
        assertEquals(20, check.unchecked)
        assertEquals(start.lastUid + 30, check.lastUid)
        // Nothing new: the cursor stays and nothing is read.
        val again = checkNewMail(secrets, check.uidValidity, check.lastUid, scan = 10)
        assertTrue(again.mail.isEmpty())
        assertEquals(check.lastUid, again.lastUid)
    }
}
