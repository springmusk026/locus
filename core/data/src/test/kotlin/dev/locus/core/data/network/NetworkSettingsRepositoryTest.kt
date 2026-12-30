package dev.locus.core.data.network

import dev.locus.core.datastore.IntegrityAlerts
import dev.locus.core.datastore.SealedSettingsStore
import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.IntegrityKey
import dev.locus.core.model.IntegrityKeyUnavailableException
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProviderNetwork
import dev.locus.core.model.ProxyConfig
import dev.locus.core.model.ProxyMode
import dev.locus.core.model.ProxyType
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NetworkSettingsRepositoryTest {
    private fun resource(name: String) = javaClass.getResourceAsStream("/network/$name")!!.readBytes()

    @Test
    fun `certificates import once, and removing one clears it from providers`() = runTest {
        val graph = TestGraph(backgroundScope)
        val repo = NetworkSettingsRepository(graph.context, graph.settingsStore, graph.secrets)
        assertEquals(1, repo.importCertificates(resource("test-ca.pem")))
        assertEquals(0, repo.importCertificates(resource("test-ca.pem")), "the same certificate twice")
        assertEquals(2, repo.importCertificates(resource("other-ca.pem") + resource("impostor-ca.pem")))
        assertFailsWith<IllegalArgumentException> { repo.importCertificates("not a cert".toByteArray()) }

        val certs = repo.defaults.first().certificates
        assertEquals(listOf("Locus Test CA", "Other CA", "Locus Test CA"), certs.map { it.subject })
        val id = certs.first().id
        graph.settingsRepository.saveProvider(ProviderConfig("p", "P", ApiFormat.OPENAI_CHAT, "https://x", "m", network = ProviderNetwork(certificateIds = listOf(id))), null)
        assertEquals(mapOf(id to listOf("P")), repo.providersByCertificate.first().filterValues { it.isNotEmpty() })

        repo.setTrustedByAll(id, true)
        assertTrue(repo.defaults.first().certificates.first().allProviders)
        repo.removeCertificate(id)
        assertTrue(repo.defaults.first().certificates.none { it.id == id })
        assertTrue(graph.settingsRepository.current().providers.single().network.certificateIds.isEmpty())
    }

    @Test
    fun `the default proxy's credentials live in the vault and go when the proxy does`() = runTest {
        val graph = TestGraph(backgroundScope)
        val repo = NetworkSettingsRepository(graph.context, graph.settingsStore, graph.secrets)
        val proxy = ProxyConfig(ProxyType.SOCKS5, "socks.corp", 1080, hasCredentials = true)
        val key = SecretStore.proxyCredentials(SecretStore.DEFAULT_PROXY_SCOPE, proxy.address)

        repo.setDefaultProxy(ProxyConfig(ProxyType.SOCKS5, " socks.corp ", 1080, hasCredentials = true), "alice" to "pw-123456")
        assertEquals(proxy, repo.defaults.first().proxy)
        assertFalse("pw-123456" in graph.settingsStore.value.toString())
        assertEquals(ProxyCredentials("alice", "pw-123456"), ProviderHttpClients.readProxyCredentials(graph.secrets.get(key)))
        assertTrue(repo.saved.first().hasProxyPassword(SavedNetworkSecrets.DEFAULT_SCOPE, proxy))

        // Saving again without typing keeps them; turning the proxy off removes them.
        repo.setDefaultProxy(proxy.copy(host = "SOCKS.corp"), null)
        assertEquals(ProxyCredentials("alice", "pw-123456"), ProviderHttpClients.readProxyCredentials(graph.secrets.get(key)))
        repo.setDefaultProxy(null, null)
        assertNull(repo.defaults.first().proxy)
        assertNull(graph.secrets.get(key))
    }

    @Test
    fun `a proxy moved to another address has no password until one is entered, and the old one is gone`() = runTest {
        val graph = TestGraph(backgroundScope)
        val repo = NetworkSettingsRepository(graph.context, graph.settingsStore, graph.secrets)
        val proxy = ProxyConfig(ProxyType.HTTP, "proxy.corp", 3128, hasCredentials = true)
        listOf(proxy.copy(host = "other.corp"), proxy.copy(port = 3129), proxy.copy(type = ProxyType.SOCKS5)).forEach { moved ->
            repo.setDefaultProxy(proxy, "alice" to "pw-123456")
            assertTrue(repo.saved.first().hasProxyPassword(SavedNetworkSecrets.DEFAULT_SCOPE, proxy))
            assertFalse(repo.saved.first().hasProxyPassword(SavedNetworkSecrets.DEFAULT_SCOPE, moved))
            repo.setDefaultProxy(moved, null)
            assertEquals(emptyMap(), graph.secrets.entries("proxy:"), "$moved")
        }
    }

    @Test
    fun `a password saved without an address is bound once to the proxy set now, or removed without one`() = runTest {
        val graph = TestGraph(backgroundScope)
        val repo = NetworkSettingsRepository(graph.context, graph.settingsStore, graph.secrets)
        val proxy = ProxyConfig(ProxyType.HTTP, "proxy.corp", 3128, hasCredentials = true)
        val own = proxy.copy(host = "own.corp")
        val stored = ProviderHttpClients.writeProxyCredentials("alice", "pw-123456")
        graph.settingsStore.updateData {
            it.copy(
                network = it.network.copy(proxy = proxy),
                providers = listOf(ProviderConfig("p", "P", ApiFormat.OPENAI_CHAT, "https://x", "m", network = ProviderNetwork(proxyMode = ProxyMode.CUSTOM, proxy = own))),
            )
        }
        listOf(SecretStore.DEFAULT_PROXY_SCOPE, "p", "gone").forEach { graph.secrets.put(SecretStore.proxyCredentials(it), stored) }

        assertTrue(repo.bindProxyPasswords())
        val bound = mapOf(
            SecretStore.proxyCredentials(SecretStore.DEFAULT_PROXY_SCOPE, proxy.address) to stored,
            SecretStore.proxyCredentials("p", own.address) to stored,
        )
        assertEquals(bound, graph.secrets.entries("proxy:"))

        // Later the proxies are others: what was bound stays with the address it had.
        graph.settingsStore.updateData { it.copy(network = it.network.copy(proxy = proxy.copy(host = "other.corp"))) }
        assertTrue(repo.bindProxyPasswords())
        assertEquals(bound, graph.secrets.entries("proxy:"))
    }

    /** A Keystore that can stop answering for a while. */
    private class EndpointKey(var down: Boolean = false) : IntegrityKey {
        override fun mac(data: ByteArray): ByteArray = if (down) throw IntegrityKeyUnavailableException() else data.copyOf()
        override fun createdThisRun(): Boolean = if (down) throw IntegrityKeyUnavailableException() else true
    }

    @Test
    fun `while the settings' seal can't be checked a saved password stays, and is bound once it can`() = runTest {
        val graph = TestGraph(backgroundScope)
        val key = EndpointKey()
        fun store() = SealedSettingsStore(graph.settingsStore, EndpointKey(), IntegrityAlerts(), backgroundScope, key)
        val proxy = ProxyConfig(ProxyType.HTTP, "proxy.corp", 3128, hasCredentials = true)
        val stored = ProviderHttpClients.writeProxyCredentials("alice", "pw-123456")
        store().updateData { it.copy(network = it.network.copy(proxy = proxy)) }
        graph.secrets.put(SecretStore.proxyCredentials(SecretStore.DEFAULT_PROXY_SCOPE), stored)

        key.down = true
        val repo = NetworkSettingsRepository(graph.context, store(), graph.secrets)
        assertFalse(repo.bindProxyPasswords())
        assertEquals(mapOf(SecretStore.proxyCredentials(SecretStore.DEFAULT_PROXY_SCOPE) to stored), graph.secrets.entries("proxy:"))

        key.down = false
        assertTrue(repo.bindProxyPasswords())
        assertEquals(mapOf(SecretStore.proxyCredentials(SecretStore.DEFAULT_PROXY_SCOPE, proxy.address) to stored), graph.secrets.entries("proxy:"))
    }

    @Test
    fun `saving no default proxy while the settings' seal can't be checked leaves the saved password`() = runTest {
        val graph = TestGraph(backgroundScope)
        val key = EndpointKey()
        fun repo() = NetworkSettingsRepository(graph.context, SealedSettingsStore(graph.settingsStore, EndpointKey(), IntegrityAlerts(), backgroundScope, key), graph.secrets)
        val proxy = ProxyConfig(ProxyType.HTTP, "proxy.corp", 3128, hasCredentials = true)
        repo().setDefaultProxy(proxy, "alice" to "pw-123456")
        val saved = graph.secrets.entries("proxy:")
        assertEquals(setOf(SecretStore.proxyCredentials(SecretStore.DEFAULT_PROXY_SCOPE, proxy.address)), saved.keys)

        key.down = true
        repo().setDefaultProxy(null, null)
        assertEquals(saved, graph.secrets.entries("proxy:"))
    }

    @Test
    fun `a provider's own proxy credentials are saved with it and removed with it`() = runTest {
        val graph = TestGraph(backgroundScope)
        val settings = graph.settingsRepository
        val provider = ProviderConfig(
            "p", "P", ApiFormat.OPENAI_CHAT, "https://x", "m",
            network = ProviderNetwork(proxyMode = ProxyMode.CUSTOM, proxy = ProxyConfig(ProxyType.HTTP, "proxy", 3128, hasCredentials = true)),
        )
        val key = SecretStore.proxyCredentials("p", provider.network.proxy!!.address)
        settings.saveProvider(provider, null, NetworkSecretEdits(proxyCredentials = "bob" to "pw-abcdef"))
        assertEquals(ProxyCredentials("bob", "pw-abcdef"), ProviderHttpClients.readProxyCredentials(graph.secrets.get(key)))
        assertTrue(settings.networkSecrets.first().hasProxyPassword("p", provider.network.proxy!!))

        // Moved to another address without a new password: the saved one goes.
        settings.saveProvider(provider.copy(network = provider.network.copy(proxy = provider.network.proxy!!.copy(host = "elsewhere"))), null)
        assertEquals(emptyMap(), graph.secrets.entries("proxy:"))
        settings.saveProvider(provider, null, NetworkSecretEdits(proxyCredentials = "bob" to "pw-abcdef"))

        // An invalid custom proxy is stored as Default, and its credentials are dropped.
        settings.saveProvider(provider.copy(network = provider.network.copy(proxy = ProxyConfig(ProxyType.HTTP, "", 0, hasCredentials = true))), null)
        assertEquals(ProxyMode.DEFAULT, settings.current().providers.single().network.proxyMode)
        assertNull(graph.secrets.get(key))

        settings.saveProvider(provider, null, NetworkSecretEdits(proxyCredentials = "bob" to "pw-abcdef"))
        settings.deleteProvider("p")
        assertNull(graph.secrets.get(key))
    }
}
