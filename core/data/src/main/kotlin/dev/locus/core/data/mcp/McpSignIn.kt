package dev.locus.core.data.mcp

import dev.locus.core.agent.mcp.SignInAddresses
import dev.locus.core.agent.mcp.SignInPage
import dev.locus.core.agent.AgentErrorPhrase
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.agent.mcp.McpAuthException
import dev.locus.core.agent.mcp.McpOAuth
import dev.locus.core.agent.mcp.OAuthSession
import dev.locus.core.data.auth.LoopbackRedirect
import dev.locus.core.datastore.SecretStore
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Asks the user before their browser opens a sign-in page on another site than the MCP server's: returns once they
 * go on, and is cancelled when they don't.
 */
fun interface SignInConsent {
    suspend fun ask(page: SignInPage)

    companion object {
        /** For a caller with no one to ask: such a sign-in doesn't start. */
        val None = SignInConsent { error("No one to confirm the sign-in page with.") }
    }
}

/**
 * Signs in to an MCP server in the user's browser. The MCP spec requires a localhost or HTTPS
 * redirect, so for the length of one sign-in Locus listens on 127.0.0.1 for the browser's redirect
 * ([LoopbackRedirect]), checks it, and keeps the tokens in the encrypted vault under a name the
 * agent's connectors can't reach ([SecretStore.mcpOAuthSession]).
 */
@Singleton
class McpSignIn @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val secrets: SecretStore,
    http: HttpClient,
) {
    private val oauth = McpOAuth(http)
    private val json = Json { ignoreUnknownKeys = true }
    private val signInLock = Mutex()
    /** By session: serialises its refreshes and saves, so a refresh can't overwrite a newer one. One server's slow refresh holds up no other's. */
    private val tokenLocks = ConcurrentHashMap<String, Mutex>()

    /**
     * Where refreshes run. A server may give a new refresh token and drop the old one at once, so a refresh that began is
     * finished and saved even when the chat that asked for it is stopped.
     */
    private val refreshes = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Whether [serverUrl] wants OAuth (it answers an unauthenticated request with 401). */
    suspend fun requiresSignIn(serverUrl: String): Boolean = withContext(Dispatchers.IO) {
        try {
            oauth.discover(serverUrl) != null
        } catch (e: CancellationException) {
            throw e
        } catch (e: McpAuthException) {
            throw e
        } catch (e: Exception) {
            throw McpAuthException(AgentErrorPhrase.MCP_UNREACHABLE, serverUrl, e.message ?: e::class.simpleName.toString())
        }
    }

    /** Runs the whole browser sign-in and stores the session under [secretName]. */
    suspend fun signIn(serverUrl: String, secretName: String, consent: SignInConsent) = signInLock.withLock {
        withContext(Dispatchers.IO) {
            val discovery = oauth.discover(serverUrl) ?: throw McpAuthException(AgentErrorPhrase.MCP_NO_SIGN_IN)
            SignInAddresses.page(serverUrl, discovery)?.let { consent.ask(it) }
            // One registration per authorization server, reused for later sign-ins.
            val clientKey = SecretStore.mcpOAuthClient(discovery.server.issuer)
            val clientId = secrets.get(clientKey) ?: oauth.register(discovery.server, REDIRECT_URI).also { secrets.put(clientKey, it) }
            val pending = oauth.authorizationRequest(discovery, clientId, REDIRECT_URI)
            val listener = LoopbackRedirect.open(context, PORT, CALLBACK_PATH, anyPortIfBusy = false)
                ?: throw McpAuthException(AgentErrorPhrase.MCP_PORT_BUSY, PORT)
            listener.use {
                LoopbackRedirect.openBrowser(context, pending.url)
                try {
                    it.await(pending.state, { text -> McpAuthException(text) }) { params ->
                        val session = oauth.complete(discovery, clientId, pending, params)
                        lockOf(secretName).withLock { save(secretName, session) }
                    }
                } catch (e: McpAuthException) {
                    // A registration the server forgot leaves the browser on an error page and us waiting;
                    // drop it so the next attempt registers again.
                    if (e.message.orEmpty().let { m -> "timed out" in m || "invalid_client" in m || "unauthorized_client" in m }) secrets.put(clientKey, null)
                    throw e
                }
            }
            LoopbackRedirect.bringAppBack(context)
        }
    }

    /**
     * A valid access token for [secretName], refreshed (and saved) when it's about to expire; null
     * when there's no session or it was issued for another server than [serverUrl] (its `resource`,
     * RFC 8707). A token is only ever sent to the server it was issued for. When the refresh fails while the
     * token is still good, that token is given; after that the failure is thrown ([McpAuthException.expired]:
     * only a new sign-in helps).
     */
    suspend fun accessToken(secretName: String, serverUrl: String): String? {
        val now = session(secretName, serverUrl) ?: return null
        return if (oauth.needsRefresh(now)) renewed(secretName, serverUrl, force = false) else now.accessToken
    }

    /** The server the session [secretName] was issued for, or null when there's none. */
    suspend fun sessionResource(secretName: String): String? = load(secretName)?.resource

    /**
     * After the server rejected the token: a new one, for [serverUrl]'s own session only; null when there's no such
     * session. Throws when the refresh fails ([McpAuthException.expired]: only a new sign-in helps).
     */
    suspend fun forceRefresh(secretName: String, serverUrl: String): String? = renewed(secretName, serverUrl, force = true)

    /** The session's access token once it's refreshed, on [refreshes]: a caller cancelled meanwhile leaves at once. */
    private suspend fun renewed(secretName: String, serverUrl: String, force: Boolean): String? = refreshes.async {
        lockOf(secretName).withLock {
            // Read again: another call may have refreshed it, or the user signed in, while this one waited.
            val session = session(secretName, serverUrl) ?: return@withLock null
            if (!force && !oauth.needsRefresh(session)) return@withLock session.accessToken
            try {
                oauth.refresh(session).also { save(secretName, it) }.accessToken
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (force || session.isOver(System.currentTimeMillis())) throw e else session.accessToken
            }
        }
    }.await()

    /** Deletes [secretName]'s sign-in; a refresh that is under way ends first, so it can't save it again. */
    suspend fun forget(secretName: String) = lockOf(secretName).withLock { secrets.put(SecretStore.mcpOAuthSession(secretName), null) }

    /** [secretName]'s session when it was issued for [serverUrl]. */
    private suspend fun session(secretName: String, serverUrl: String): OAuthSession? =
        load(secretName)?.takeIf { McpOAuth.covers(it.resource, serverUrl) }

    private fun lockOf(secretName: String): Mutex = tokenLocks.getOrPut(secretName) { Mutex() }

    private suspend fun load(secretName: String): OAuthSession? =
        secrets.get(SecretStore.mcpOAuthSession(secretName))?.let { runCatching { json.decodeFromString(OAuthSession.serializer(), it) }.getOrNull() }

    private suspend fun save(secretName: String, session: OAuthSession) =
        secrets.put(SecretStore.mcpOAuthSession(secretName), json.encodeToString(OAuthSession.serializer(), session))

    private companion object {
        /** Fixed so the registered redirect URI matches exactly on later sign-ins. */
        const val PORT = 33418
        const val CALLBACK_PATH = "/callback"
        const val REDIRECT_URI = "http://127.0.0.1:$PORT$CALLBACK_PATH"
    }
}
