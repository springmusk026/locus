package dev.locus.core.data.mcp

import dev.locus.core.agent.home.Connector
import dev.locus.core.model.ConnectorSealFormat
import dev.locus.core.model.FileTrees
import dev.locus.core.model.runCatchingCancellable
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ClientOptions
import io.modelcontextprotocol.kotlin.sdk.client.VersionNegotiationMode
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.LATEST_MODERN_VERSION
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.isModernProtocolVersion
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLException

/**
 * Which of MCP's two protocols each connector's server speaks (docs/design/mcp-connectors.md, "Old and new servers"):
 * the one that opens with an `initialize` handshake (up to 2025-11-25), or the one of 2026-07-28, which has none and
 * says its version in every request. A server Locus hasn't talked to yet is asked first (`server/discover`), and the
 * answer is remembered with the server's address or command, so connecting again asks nothing extra. In one small JSON
 * file in the app's no-backup storage; without a [file], in memory only.
 */
class McpProtocols(private val file: File? = null) {
    /** [server]: a hash of the address or command it was learned from, so a connector pointed elsewhere starts afresh. */
    @Serializable
    private data class Learned(val server: String, val modern: Boolean)

    private val json = Json { ignoreUnknownKeys = true }
    private val learned = ConcurrentHashMap(load())

    private fun load(): Map<String, Learned> {
        val f = file?.takeIf { it.isFile && !FileTrees.isLink(it) } ?: return emptyMap()
        return runCatching { json.decodeFromString<Map<String, Learned>>(f.readText()) }.getOrDefault(emptyMap())
    }

    /** How to open a connection to [connector]: the way it spoke last, or asking when that isn't known. */
    fun mode(connector: Connector): VersionNegotiationMode = when (learned[connector.id]?.takeIf { it.server == serverOf(connector) }?.modern) {
        null -> VersionNegotiationMode.Auto
        true -> MODERN
        false -> VersionNegotiationMode.Legacy
    }

    /** [client] is connected to [connector]: how is remembered for next time. */
    fun remember(connector: Connector, client: Client) {
        val now = Learned(serverOf(connector), modern(client))
        if (learned.put(connector.id, now) != now) save()
    }

    /** Drops what's known of [id], after the connector was removed. */
    fun forget(id: String) {
        if (learned.remove(id) != null) save()
    }

    /** A file that can't be written costs a question to the server after a restart, nothing more. */
    @Synchronized
    private fun save() {
        val to = file ?: return
        runCatching { FileTrees.writeReplacing(checkNotNull(to.parentFile), to, json.encodeToString<Map<String, Learned>>(learned.toSortedMap())) }
    }

    private fun serverOf(connector: Connector): String =
        ConnectorSealFormat.sha256((connector.local?.let(LocalLaunch::commandLine) ?: connector.baseUrl).encodeToByteArray())

    /**
     * A connection to the remote server [connector], made by [attempt]: the way [mode] says, then the other ways. The
     * server may have been updated since, or it chokes on being asked (an error page, no answer) though the handshake
     * works. An offline phone and a refused sign-in ([signInRefused]) are the same either way, so they end it at once.
     */
    suspend fun connect(connector: Connector, signInRefused: (Throwable) -> Boolean, attempt: suspend (VersionNegotiationMode) -> Client): Client {
        var first: Throwable? = null
        for (mode in listOf(mode(connector), VersionNegotiationMode.Auto, VersionNegotiationMode.Legacy).distinct()) {
            val tried = runCatchingCancellable { attempt(mode) }
            tried.onSuccess { remember(connector, it) }
            val e = tried.exceptionOrNull() ?: return tried.getOrThrow()
            if (signInRefused(e) || e is Error || unreachable(e)) throw e
            first = first ?: e
        }
        throw checkNotNull(first)
    }

    /** How a local server's start went wrong: what decides how the second start opens ([secondStart]). */
    enum class StartFailed { EXITED, REFUSED, OTHER }

    companion object {
        private val MODERN = VersionNegotiationMode.Pin(LATEST_MODERN_VERSION)

        /** Whether [client]'s connection speaks the protocol without a handshake. */
        fun modern(client: Client): Boolean = client.protocolVersion?.let(::isModernProtocolVersion) == true

        /**
         * How the second start of a local server opens after the [first] failed with [why]. One that exited may have
         * done so because it was asked, so it gets the plain handshake. One that refused speaks the other protocol: a
         * new server slow to start (a first `npx -y` downloads it) missed the question and got a handshake. Anything
         * else says nothing about the protocol.
         */
        fun secondStart(first: VersionNegotiationMode, why: StartFailed): VersionNegotiationMode = when (why) {
            StartFailed.EXITED -> VersionNegotiationMode.Legacy
            StartFailed.REFUSED -> if (first == VersionNegotiationMode.Auto) MODERN else VersionNegotiationMode.Auto
            StartFailed.OTHER -> first
        }

        /** Whether [e] is a server's own answer that it won't connect this way, not a connection that closed or stayed silent. */
        fun refused(e: Throwable): Boolean = generateSequence(e) { it.cause }.filterIsInstance<McpException>()
            .any { it.code != RPCError.ErrorCode.CONNECTION_CLOSED && it.code != RPCError.ErrorCode.REQUEST_TIMEOUT }

        /** No connection was made at all, so nothing was learned of the server. */
        private fun unreachable(e: Throwable): Boolean = generateSequence(e) { it.cause }.any {
            it is UnknownHostException || it is ConnectException || it is NoRouteToHostException || it is SocketTimeoutException || it is SSLException
        }
    }
}

/**
 * A client that opens with [mode]. Its response cache stays off (no `responseCache`): a server of the new protocol may
 * say its tool list stays good for hours, and tool pinning must check what the server offers now.
 */
@OptIn(ExperimentalMcpApi::class)
internal fun mcpClient(mode: VersionNegotiationMode): Client =
    Client(Implementation(name = "locus", version = "0.1.0"), ClientOptions(versionNegotiation = mode))
