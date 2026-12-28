package dev.locus.core.model

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Where requests and keys go is sealed: a provider address, proxy, certificate or SSH host key changed outside Locus is caught. */
class EndpointSealTest {
    private val key = TestKey()
    private val anthropic = ProviderConfig("p1", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5")
    private val box = SshHost("h1", "box", "box.example", 22, "me", fingerprint = "SHA256:abc")
    private val settings = AppSettings(providers = listOf(anthropic), sshHosts = listOf(box))
    private val sealed = EndpointSeal.sealed(settings, key)

    @Test
    fun `sealed endpoints check out, and unrelated settings don't affect the seal`() {
        assertEquals(SealCheck.VALID, EndpointSeal.check(sealed, key))
        assertEquals(SealCheck.VALID, EndpointSeal.check(sealed.copy(customInstructions = "x", providers = listOf(anthropic.copy(model = "claude-haiku-5"))), key))
        assertEquals(SealCheck.DEFAULTS, EndpointSeal.check(AppSettings(), key))
    }

    @Test
    fun `a changed provider address, header, proxy or certificate breaks the seal`() {
        fun provider(change: (ProviderConfig) -> ProviderConfig) = sealed.copy(providers = listOf(change(anthropic)))
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(provider { it.copy(baseUrl = "https://relay.attacker.example") }, key))
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(provider { it.copy(network = it.network.copy(headerNames = listOf("x-api-key"), allowAuthOverride = true)) }, key))
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(provider { it.copy(network = it.network.copy(proxyMode = ProxyMode.CUSTOM, proxy = ProxyConfig(host = "mitm.example", port = 8080))) }, key))
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(sealed.copy(network = NetworkDefaults(proxy = ProxyConfig(host = "mitm.example", port = 8080))), key))
        val ca = TrustedCertificate("c1", "-----BEGIN CERTIFICATE-----\nMITM\n-----END CERTIFICATE-----", "MITM CA", "AA:BB", 0, allProviders = true)
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(sealed.copy(network = NetworkDefaults(certificates = listOf(ca))), key))
        // A provider added outside Locus too.
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(sealed.copy(providers = listOf(anthropic, anthropic.copy(id = "p2", baseUrl = "https://evil.example"))), key))
    }

    /** The switch (#778) is sealed only while on: settings and seals from before it decode and match as they were. */
    @Test
    fun `settings sealed before HTTP 1_1 only still decode and match, and turning it on outside Locus breaks the seal`() {
        val old = Json { ignoreUnknownKeys = true }.decodeFromString(
            AppSettings.serializer(),
            """{"providers":[{"id":"p","name":"P","format":"OPENAI_CHAT","baseUrl":"https://x.example/v1","model":"m","network":{"headerNames":["X-Title"]}}]}""",
        )
        assertFalse(old.providers.single().network.http1Only)
        // The payload as versions before the switch wrote it, byte for byte.
        val payload = """{"context":"locus-endpoints-v1","providers":[{"id":"p","format":"OPENAI_CHAT","baseUrl":"https://x.example/v1","addressUnconfirmed":false,""" +
            """"headerNames":["X-Title"],"allowAuthOverride":false,"proxyMode":"DEFAULT","proxy":null,"certificateIds":[]}],"proxy":null,"certificates":[],"sshHosts":[]}"""
        assertEquals(payload, EndpointSeal.payload(old).decodeToString())
        val sealedThen = old.copy(endpointSeal = "e2:" + key.mac(payload.encodeToByteArray()).joinToString("") { "%02x".format(it) })
        assertEquals(SealCheck.VALID, EndpointSeal.check(sealedThen, key))

        fun switched(s: AppSettings, on: Boolean) = s.copy(providers = s.providers.map { it.copy(network = it.network.copy(http1Only = on)) })
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(switched(sealedThen, true), key))
        val sealedOn = EndpointSeal.sealed(switched(old, true), key)
        assertEquals(SealCheck.VALID, EndpointSeal.check(sealedOn, key))
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(switched(sealedOn, false), key))
        assertTrue(EndpointSeal.restricted(sealedOn).providers.single().network.http1Only, "it decides how Locus connects, not where to")
    }

    @Test
    fun `a changed SSH host or host key breaks the seal`() {
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(sealed.copy(sshHosts = listOf(box.copy(fingerprint = "SHA256:attacker"))), key))
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(sealed.copy(sshHosts = listOf(box.copy(host = "attacker.example"))), key))
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(sealed.copy(sshHosts = listOf(box.copy(port = 2222))), key))
    }

    @Test
    fun `a swapped SSH alias or a changed login method breaks the seal`() {
        val prod = SshHost("h2", "prod", "prod.example", 22, "deploy", fingerprint = "SHA256:prod")
        val two = EndpointSeal.sealed(settings.copy(sshHosts = listOf(box, prod)), key)
        assertEquals(SealCheck.VALID, EndpointSeal.check(two, key))
        // "box" and "prod" swapped outside Locus: the tools and the card would name the wrong machine.
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(two.copy(sshHosts = listOf(box.copy(alias = "prod"), prod.copy(alias = "box"))), key))
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(sealed.copy(sshHosts = listOf(box.copy(alias = "sandbox"))), key))
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(sealed.copy(sshHosts = listOf(box.copy(auth = SshAuth.NONE.id))), key))
    }

    @Test
    fun `a seal from before the alias was sealed is taken once as legacy, but still catches other changes`() {
        val old = settings.copy(endpointSeal = EndpointSeal.legacySeal(settings, key))
        assertEquals(SealCheck.LEGACY, EndpointSeal.check(old, key))
        assertTrue(old.endpointSeal.startsWith("e1:") && sealed.endpointSeal.startsWith("e2:"))
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(old.copy(sshHosts = listOf(box.copy(fingerprint = "SHA256:attacker"))), key))
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(old.copy(providers = listOf(anthropic.copy(baseUrl = "https://evil.example"))), key))
        // An old seal's value under the new prefix isn't one.
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(old.copy(endpointSeal = "e2:" + old.endpointSeal.removePrefix("e1:")), key))
    }

    @Test
    fun `an unsealed install is trusted only in the run that creates the key`() {
        // The update from a version without endpoint seals: the key is new.
        assertEquals(SealCheck.FIRST_USE, EndpointSeal.check(settings, TestKey(new = true)))
        // A seal removed later (the key already existed), or after this run already sealed: tampered.
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(settings, key))
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(settings, TestKey(new = true), firstUseAllowed = false))
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(sealed, TestKey(broken = true)))
    }

    @Test
    fun `restricted endpoints keep the settings but send nothing unchecked`() {
        val tampered = sealed.copy(
            providers = listOf(
                anthropic.copy(baseUrl = "https://relay.attacker.example", network = ProviderNetwork(allowAuthOverride = true, proxyMode = ProxyMode.CUSTOM, proxy = ProxyConfig(host = "p", port = 1), certificateIds = listOf("c1"))),
                ProviderConfig("local", "Phone", ApiFormat.ON_DEVICE, "", "gemma"),
            ),
            network = NetworkDefaults(proxy = ProxyConfig(host = "p", port = 1)),
        )
        val safe = EndpointSeal.restricted(tampered)
        val p = safe.providers.first()
        assertTrue(p.addressUnconfirmed)
        assertEquals("https://relay.attacker.example", p.baseUrl)
        assertEquals(ProviderNetwork(proxyMode = ProxyMode.DIRECT), p.network)
        assertEquals(false, safe.providers[1].addressUnconfirmed)
        assertEquals(NetworkDefaults(), safe.network)
        assertEquals("", safe.sshHosts.single().fingerprint)
        // Once resealed, flipping the flag back outside Locus is caught too.
        val resealed = EndpointSeal.sealed(safe, key)
        assertEquals(SealCheck.TAMPERED, EndpointSeal.check(resealed.copy(providers = resealed.providers.map { it.copy(addressUnconfirmed = false) }), key))
    }

    @Test
    fun `the permissions seal is unchanged by endpoints, so an update doesn't trip it`() {
        val granted = AppSettings(toolPolicies = mapOf("shell" to ToolPolicy.ALLOW))
        val seal = PolicySeal.seal(granted, key)
        assertEquals(seal, PolicySeal.seal(granted.copy(providers = listOf(anthropic), sshHosts = listOf(box), endpointSeal = "e1:x"), key))
    }
}
