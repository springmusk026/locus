package dev.locus.feature.settings

import dev.locus.core.model.NetworkDefaults
import dev.locus.core.model.ProviderNetwork
import dev.locus.core.model.ProxyConfig
import dev.locus.core.model.ProxyMode
import dev.locus.core.model.ProxyType
import dev.locus.core.model.TrustedCertificate
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import android.content.Context
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NetworkSettingsTest {
    private val res: Resources get() = ApplicationProvider.getApplicationContext<Context>().resources

    private val cert = TrustedCertificate("c1", "pem", "Corp CA", "AB:CD", notAfter = 0)

    @Test
    fun `summaries name the proxy and count certificates`() {
        val defaults = NetworkDefaults(proxy = ProxyConfig(ProxyType.SOCKS5, "s", 1080), certificates = listOf(cert))
        assertEquals("No proxy", networkSummary(res, ProviderNetwork(), NetworkDefaults()))
        assertEquals("Default proxy", networkSummary(res, ProviderNetwork(), defaults))
        assertEquals(
            "2 headers · No proxy · 1 certificate",
            networkSummary(res, ProviderNetwork(headerNames = listOf("A", "B"), proxyMode = ProxyMode.DIRECT, certificateIds = listOf("c1")), defaults),
        )
        assertEquals("SOCKS5 proxy · 1 certificate", networkHubSummary(res, defaults))
        assertEquals("Direct", networkHubSummary(res, NetworkDefaults()))
        assertEquals("Not used by any provider yet", certificateUse(res, cert, emptyList()))
        assertEquals("Trusted by every provider", certificateUse(res, cert.copy(allProviders = true), listOf("A")))
    }

    @Test
    fun `the draft keeps values out of the settings and asks before replacing the key header`() {
        val draft = NetworkDraft(ProviderNetwork())
        draft.headers.add(HeaderDraft("X-Title", "Locus"))
        draft.headers.add(HeaderDraft("Authorization", "Bearer gw-123"))
        assertNotNull(draft.problem, "a credential header needs the explicit override")
        draft.allowAuthOverride = true
        assertNull(draft.problem)

        val network = draft.network()
        assertEquals(listOf("X-Title", "Authorization"), network.headerNames)
        assertTrue(network.allowAuthOverride)
        assertFalse("Locus" in network.toString() || "gw-123" in network.toString())
        assertEquals(mapOf("X-Title" to "Locus", "Authorization" to "Bearer gw-123"), draft.secrets().headerValues)
        assertFalse("gw-123" in draft.secrets().toString())
    }

    @Test
    fun `HTTP 1_1 only is a change to save, and the row's summary names it`() {
        val draft = NetworkDraft(ProviderNetwork())
        assertFalse(draft.dirty)
        draft.http1Only = true
        assertTrue(draft.dirty)
        assertEquals(ProviderNetwork(http1Only = true), draft.network())
        assertEquals("No proxy · HTTP/1.1", networkSummary(res, draft.network(), NetworkDefaults()))
        // Reopened as saved: nothing to save, and turning it off is a change again.
        val reopened = NetworkDraft(draft.network())
        assertTrue(reopened.http1Only && !reopened.dirty)
        reopened.http1Only = false
        assertTrue(reopened.dirty)
    }

    @Test
    fun `a custom proxy needs a host and port`() {
        val draft = NetworkDraft(ProviderNetwork())
        draft.proxyMode = ProxyMode.CUSTOM
        assertNotNull(draft.problem)
        draft.proxyHost = "proxy.corp"
        draft.proxyPort = "3128"
        draft.proxyAuth = true
        draft.proxyUser = "alice"
        draft.proxyPassword = "pw"
        assertNull(draft.problem)
        assertEquals(ProxyConfig(ProxyType.HTTP, "proxy.corp", 3128, hasCredentials = true), draft.network().proxy)
        assertEquals("alice" to "pw", draft.secrets().proxyCredentials)
    }

    @Test
    fun `added request fields are saved by name, and a new value takes the old one's place in any spelling`() {
        val draft = NetworkDraft(ProviderNetwork(fieldNames = listOf("service_tier", "user")))
        assertFalse(draft.dirty)
        draft.addFields(mapOf("serviceTier" to "\"gw-secret\"", "metadata" to "{}"))
        assertTrue(draft.dirty)
        assertEquals(listOf("serviceTier", "user", "metadata"), draft.network().fieldNames)
        assertEquals(mapOf("serviceTier" to "\"gw-secret\"", "metadata" to "{}"), draft.secrets().fieldValues)
        assertFalse("gw-secret" in draft.network().toString() + draft.secrets() + draft.fields.toList())
    }

    @Test
    fun `every problem names what's wrong`() {
        fun words(text: String) = fieldProblemInWords(res, dev.locus.core.model.RequestFields.parse(text, dev.locus.core.model.ApiFormat.OPENAI_CHAT).problem!!)
        assertEquals("“model” can't be added: Locus sets the model from your choice.", words("""{"model":"x"}"""))
        assertEquals("“stream_options.include_usage” can't be added: Locus sets how the reply arrives.", words("""{"stream_options":{"include_usage":false}}"""))
        assertEquals("“stream_options” has to be an object, because Locus adds to it too.", words("""{"stream_options":1}"""))
        assertEquals("This isn't valid JSON yet. Names and text need double quotes.", words("{"))
        val all = dev.locus.core.model.FieldOwner.entries.map { fieldProblemInWords(res, dev.locus.core.model.FieldProblem.Owned("x", it)) }
        assertEquals(all.size, all.toSet().size)
    }

    @Test
    fun `a longest reply is empty, or fits between the minimum and the context window`() {
        fun problem(reply: String, window: String = "") = longestReplyProblem(reply, window)?.let { (it as dev.locus.core.designsystem.UiText.Res).id }
        assertNull(problem(""))
        assertNull(problem("1024"))
        assertNull(problem("8000", "200000"))
        assertEquals(R.string.settings_models_longest_reply_small, problem("1023"))
        assertEquals(R.string.settings_models_longest_reply_large, problem("200000", "200000"))
    }
}
