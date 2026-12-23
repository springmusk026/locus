package dev.locus.core.data.agent

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.BackupLimit
import dev.locus.core.model.BackupUse
import dev.locus.core.model.ModelRef
import dev.locus.core.model.ProviderConfig
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A parked approval resumed after the chat's backups were turned off (#850): the resumed run reads the choice as it
 * starts, so its out-of-credit model fails there and the other company is never asked.
 */
class BackupScopeParkedTest {
    private val other = ProviderConfig("other", "Other", ApiFormat.OPENAI_CHAT, "https://other.test/v1", "other-model", requiresKey = false)
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config, other), defaultProviderId = ScriptedProvider.config.id,
        fallbackModels = listOf(ModelRef(other.id, other.model)),
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private val write = ScriptedProvider.toolCall("k1", "write_file", """{"path":"notes.md","content":"hello"}""")
    private val outOfCredit = """{"error":{"message":"Your credit balance is too low.","type":"billing_error"}}"""

    @Test
    fun `a resumed approval follows the choice as it is when it resumes`() = runTest {
        // On the test's scheduler, so the run parks after its two minutes of virtual time.
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        g.http = { request ->
            val sent = if (request.url.encodedPath.endsWith("/chat/completions")) (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString() else null
            when {
                sent == null -> respond("", HttpStatusCode.NotFound)
                request.url.host == "other.test" -> respond(ScriptedProvider.text("From the other company."), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                "\"tool_call_id\":\"k1\"" in sent -> respond(outOfCredit, HttpStatusCode.PaymentRequired, headersOf(HttpHeaders.ContentType, "application/json"))
                else -> respond(write, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
        }
        val runner = g.runner
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        runCurrent()
        runner.send(chat, "save a note")
        runner.states.first { it[chat]?.parked != null && it[chat]?.running == false }
        runCurrent()

        g.settingsRepository.setChatBackupUse(chat, BackupUse.NONE)
        runner.answer("k1", true)
        val done = runner.states.first { it[chat]?.running == false && it[chat]?.parked == null && it[chat]?.error != null }.getValue(chat)

        assertTrue(g.requests.none { it.url.host == "other.test" }, g.requests.map { it.url.host }.toString())
        assertEquals(BackupLimit(BackupUse.NONE, byChat = true), done.failure?.backupLimit)
    }
}
