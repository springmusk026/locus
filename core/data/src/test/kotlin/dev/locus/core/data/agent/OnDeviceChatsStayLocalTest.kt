package dev.locus.core.data.agent

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * "With the on-device model, nothing leaves" (#573): a chat on the phone's model never hands any of itself to a
 * helper model in the cloud, even one the user chose for titles and suggestions. Work that isn't one chat's
 * (Tidy up over memory notes, on the user's tap) still uses that helper.
 */
class OnDeviceChatsStayLocalTest {
    private val phone = ScriptedProvider.config.copy(id = "phone", name = "Gemma", format = ApiFormat.ON_DEVICE, baseUrl = "", model = "gemma")
    private val cloud = ScriptedProvider.config
    private val settings = AppSettings(
        providers = listOf(phone, cloud), defaultProviderId = "phone",
        helperProviderId = cloud.id, helperModel = "cheap-model",
        autoTitle = true, suggestFollowUps = true, reflectAfterTasks = false,
    )

    @Test
    fun `an on-device chat gets no helper, even a cloud one the user chose`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create("phone").id
        assertNull(g.helper.providerFor(phone, chat))
        assertNull(g.helper.providerFor(phone, chat, automatic = false))
        assertNull(g.reviewer.reviewerFor(phone, chat))
        // A cloud chat still gets the helper it was set up with.
        assertEquals("cheap-model", g.helper.providerFor(cloud)?.model)
        // So does work that isn't one chat's: Tidy up, on the user's tap.
        assertEquals("cheap-model", g.helper.providerFor(phone, forChat = false)?.model)
    }

    @Test
    fun `with review on, an on-device chat's reviewer sends the call to the user, not the cloud`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create("phone").id
        val reviewer = g.reviewer.reviewerOrAsk(phone, chat)
        assertTrue(reviewer is dev.locus.core.agent.NoReviewer && reviewer.onDevice)
        val ctx = dev.locus.core.agent.ReviewContext(listOf("tidy my notes"), null, "write_file", dev.locus.core.model.ToolRisk.WRITE, "Write notes.md", null, "{}")
        kotlin.test.assertFailsWith<dev.locus.core.agent.ReviewerNotRunning> { reviewer.review(ctx) }
        assertTrue(g.requests.isEmpty())
        // A cloud chat keeps its real reviewer.
        assertNotNull(g.reviewer.reviewerFor(cloud, null))
    }

    @Test
    fun `titles and suggestions of an on-device chat send nothing`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.script(ScriptedProvider.text("A title"), ScriptedProvider.text("One\nTwo"))
        val chat = g.conversations.create("phone").id
        val title = g.helper.complete(phone, "Title for: plan my trip", conversationId = chat, quick = true)
        assertNull(title)
        assertTrue(g.requests.isEmpty(), "nothing of the chat went to the cloud helper")
    }

    @Test
    fun `a side question in an on-device chat says why it isn't asked, and sends nothing`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        g.script(ScriptedProvider.text("An answer"))
        val chat = g.conversations.create("phone").id
        g.sideQuestions.ask(chat, "which file are you on?")
        val exchange = assertNotNull(g.sideQuestions.threads.first { it[chat]?.current?.done == true }[chat]?.current)
        assertTrue(exchange.onDevice)
        assertNull(exchange.error)
        assertTrue(g.requests.isEmpty())
    }
}
