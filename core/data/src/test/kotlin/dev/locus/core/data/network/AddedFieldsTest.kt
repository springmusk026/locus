package dev.locus.core.data.network

import dev.locus.core.datastore.SecretStore
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.LlmErrorText
import dev.locus.core.llm.LlmException
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProviderNetwork
import dev.locus.core.model.Role
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Fields people add to a provider's requests (#898), from the vault to the wire and everywhere a value could show. */
class AddedFieldsTest {
    private val secret = "gw-Trace-Token-77"
    private val gateway = ProviderConfig(
        "gw", "Gateway", ApiFormat.OPENAI_CHAT, "https://gateway.example/v1", "m",
        network = ProviderNetwork(fieldNames = listOf("metadata", "service_tier")),
    )
    private val values = mapOf("metadata" to """{"trace":"$secret","chat":"{chat_id}"}""", "service_tier" to "\"priority\"")
    private val request = ChatRequest("You are Locus.", listOf(Message("u", "c", Role.USER, listOf(Part.Text("hi")), 0)), emptyList())

    private class Wire(val graph: TestGraph, val bodies: MutableList<String>)

    private suspend fun TestScope.wire(status: HttpStatusCode = HttpStatusCode.OK, answer: String = "data: [DONE]\n\n"): Wire {
        val graph = TestGraph(backgroundScope)
        val bodies = mutableListOf<String>()
        graph.http = { req ->
            bodies += (req.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            respond(answer, status)
        }
        graph.settingsRepository.saveProvider(gateway, "sk-gateway-key-123456", NetworkSecretEdits(fieldValues = values))
        return Wire(graph, bodies)
    }

    private suspend fun Wire.send(conversationId: String?, provider: ProviderConfig = gateway): JsonObject {
        runCatching { graph.access.chatModel(provider, conversationId = conversationId).stream(request).toList() }
        return Json.parseToJsonElement(bodies.last()).jsonObject
    }

    private fun JsonObject.chat() = (getValue("metadata").jsonObject["chat"] as JsonPrimitive).content

    @Test
    fun `saved fields go out with every request, and the chat's id is one made for it`() = runTest {
        val w = wire()
        val one = w.send("chat-1")
        assertEquals(JsonPrimitive("priority"), one["service_tier"])
        assertEquals(JsonPrimitive(secret), one.getValue("metadata").jsonObject["trace"])
        assertEquals(one.chat(), w.send("chat-1").chat())
        assertNotEquals(one.chat(), w.send("chat-2").chat())
        assertFalse("chat-1" in one.toString())
        assertEquals("none", w.send(null).chat())
        // The connection test sends them too: it says whether the provider works as it is set up.
        runCatching { w.graph.access.chatModel(gateway, primaryKeyOnly = true).stream(request).toList() }
        assertTrue("service_tier" in w.bodies.last())
    }

    @Test
    fun `a helper's request carries them, with its chat's id`() = runTest {
        val w = wire()
        val chat = w.send("chat-1").chat()
        w.graph.helper.complete(gateway, "Title this chat", conversationId = "chat-1")
        val sent = Json.parseToJsonElement(w.bodies.last()).jsonObject
        assertTrue("Title this chat" in sent.toString())
        assertEquals(chat, sent.chat())
        assertEquals(JsonPrimitive("priority"), sent["service_tier"])
    }

    @Test
    fun `values are in the vault only, and in nothing that prints`() = runTest {
        val g = wire().graph
        val stored = g.settingsStore.value.toString()
        assertFalse(secret in stored || "priority" in stored, stored)
        assertEquals(listOf("metadata", "service_tier"), g.settingsStore.value.providers.single { it.id == "gw" }.network.fieldNames)
        assertEquals(values["metadata"], g.secrets.get(SecretStore.providerField("gw", "metadata")))
        assertFalse(secret in NetworkSecretEdits(fieldValues = values).toString())
        assertTrue(SavedNetworkSecrets.from(g.secrets.names.first()).hasField("gw", "metadata"))
        // Scrubbed from logs, tool output and what was sent; a plain word such as a tier isn't, or it would garble text.
        val scrubbed = g.secrets.valuesForScrubbing()
        assertTrue(secret in scrubbed)
        assertFalse("priority" in scrubbed)
        assertEquals(setOf("gw"), g.settingsRepository.providersWithKeys.first().filter { it == "gw" }.toSet())
    }

    @Test
    fun `a removed field and a removed provider leave nothing in the vault`() = runTest {
        val g = wire().graph
        val repo = g.settingsRepository
        repo.saveProvider(gateway.copy(model = "m2"), null)
        assertEquals(values["service_tier"], g.secrets.get(SecretStore.providerField("gw", "service_tier")))
        repo.saveProvider(gateway.copy(network = ProviderNetwork(fieldNames = listOf("service_tier"))), null)
        assertNull(g.secrets.get(SecretStore.providerField("gw", "metadata")))
        repo.deleteProvider("gw")
        assertTrue(g.secrets.names.first().none { it.startsWith(SecretStore.PROVIDER_FIELD_PREFIX) })
    }

    @Test
    fun `a refusal names the field and hides its value`() = runTest {
        val w = wire(HttpStatusCode.BadRequest, """{"error":{"message":"metadata.trace: '$secret' is not allowed","param":"metadata"}}""")
        val e = assertFailsWith<LlmException> { w.graph.access.chatModel(gateway, conversationId = "c").stream(request).toList() }
        assertEquals(LlmErrorText.Kind.FIELD_REFUSED, e.text?.kind)
        assertEquals("metadata", e.text?.values?.get(1))
        assertFalse(secret in e.toString() || secret in e.rawBody.orEmpty() || secret in e.text.toString())
        assertTrue("[secret]" in e.message.orEmpty())
        assertFalse(w.graph.diagnosticsLog.entries().toString().contains(secret))
    }

    @Test
    fun `a field with no value, or one Locus owns, stops the request and says so`() = runTest {
        val w = wire()
        w.graph.secrets.put(SecretStore.providerField("gw", "metadata"), null)
        val missing = assertFailsWith<LlmException> { w.graph.access.chatModel(gateway) }
        assertEquals(listOf("Gateway", "metadata"), missing.text?.values)
        assertEquals(LlmErrorText.Kind.FIELD_NO_VALUE, missing.text?.kind)

        w.graph.secrets.put(SecretStore.providerField("gw", "max_tokens"), "5")
        val owned = assertFailsWith<LlmException> { w.graph.access.chatModel(gateway.copy(network = ProviderNetwork(fieldNames = listOf("max_tokens")))) }
        assertEquals(LlmErrorText.Kind.FIELD_OWNED, owned.text?.kind)
        assertFalse(owned.retryable)
        assertTrue(w.bodies.isEmpty())
    }

    @Test
    fun `what was sent shows the real request with the added values hidden`() = runTest {
        val w = wire()
        w.graph.sentRequests.record("c", w.graph.access.chatModel(gateway, conversationId = "c"), gateway, request, "reply")
        val view = assertNotNull(w.graph.sentRequests.view("c", null))
        val params = view.params.toMap()
        assertEquals("[hidden]", params["metadata"])
        assertEquals("[hidden]", params["service_tier"])
        // Through every wrapper ProviderAccess puts around the adapter: the request itself, not only its prompt.
        assertEquals("true", params["stream"])
        assertEquals("hi", (view.messages.single().blocks.single() as dev.locus.core.agent.SentBlock.Text).text)
        assertFalse(secret in view.toString())
    }
}
