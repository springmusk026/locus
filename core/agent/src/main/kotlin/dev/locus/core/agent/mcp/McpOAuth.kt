package dev.locus.core.agent.mcp

import dev.locus.core.agent.AgentErrorPhrase
import dev.locus.core.agent.AgentErrorText
import dev.locus.core.agent.AgentTextError
import dev.locus.core.agent.auth.ServerReason
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.parameters
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * A sign-in that didn't work, with a message for the user: [text] as data for the screen when it is Locus's own
 * words, the message its English (a refresh failing during a tool call reaches the model in English).
 */
class McpAuthException private constructor(message: String, override val text: AgentErrorText?) : Exception(message), AgentTextError {
    /** Words that aren't Locus's own (the loopback listener's), shown as they are. */
    constructor(message: String) : this(message, null)
    constructor(text: AgentErrorText) : this(text.english, text)
    constructor(phrase: AgentErrorPhrase, vararg values: Any) : this(AgentErrorText(phrase, *values))

    /** The sign-in itself is over: only a new one helps. Any other failure may pass. */
    val expired: Boolean get() = text?.phrase == AgentErrorPhrase.MCP_EXPIRED
}

/** What a signed-in MCP connector keeps in the vault. Tokens never reach the model. */
@Serializable
data class OAuthSession(
    val issuer: String,
    val clientId: String,
    val tokenEndpoint: String,
    val resource: String,
    val scope: String? = null,
    val accessToken: String,
    val refreshToken: String? = null,
    /** Epoch millis, or null when the server didn't say. */
    val expiresAt: Long? = null,
) {
    /** Whether the access token has ended at [now] (epoch millis), as far as the server said. */
    fun isOver(now: Long) = expiresAt != null && expiresAt <= now
}

/** The OAuth errors of a refresh that only a new sign-in gets past, whatever the status: the refresh token or the client is no longer accepted. */
private val SIGN_IN_OVER = setOf("invalid_grant", "invalid_client", "unauthorized_client")

/** The OAuth errors that pass (RFC 6749, section 4.1.2.1; RFC 8628, section 3.5), which some servers also send with a 400. */
private val TEMPORARY = setOf("temporarily_unavailable", "server_error", "slow_down")

/**
 * Whether this answer to a refresh says the sign-in is no longer good: an OAuth error that means so (RFC 6749, section
 * 5.2), or a 400 or 401 with any other code, such as a server's own, or none, unless the code is a [TEMPORARY] one.
 */
private suspend fun HttpResponse.refusesRefresh(): Boolean {
    val code = runCatching { (Json.parseToJsonElement(bodyAsText()) as? JsonObject)?.get("error") as? JsonPrimitive }.getOrNull()?.contentOrNull
    val refused = status == HttpStatusCode.BadRequest || status == HttpStatusCode.Unauthorized
    return code in SIGN_IN_OVER || (refused && code !in TEMPORARY)
}

/**
 * OAuth for remote MCP servers, following the MCP authorization spec (2026-07-28): protected
 * resource metadata (RFC 9728) → authorization server metadata (RFC 8414 / OIDC discovery, issuer
 * checked) → dynamic client registration as a native public client → authorization code with PKCE
 * S256, `resource` (RFC 8707), state and `iss` (RFC 9207) checks → token refresh.
 *
 * The browser part is left to the caller: [authorizationRequest] gives the URL to open, and
 * [complete] takes the redirect's query parameters.
 */
class McpOAuth(private val http: HttpClient, private val now: () -> Long = System::currentTimeMillis) {

    data class AuthServer(
        val issuer: String,
        val authorizationEndpoint: String,
        val tokenEndpoint: String,
        val registrationEndpoint: String?,
        val issParameterSupported: Boolean,
        val scopesSupported: List<String>,
    )

    data class Discovery(val resource: String, val scope: String?, val server: AuthServer)

    data class PendingAuthorization(val url: String, val state: String, val verifier: String, val redirectUri: String)

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Finds how to sign in to [serverUrl], or returns null when it doesn't need OAuth (it answered
     * an unauthenticated request without a 401).
     */
    suspend fun discover(serverUrl: String): Discovery? {
        val resource = canonicalResource(serverUrl)
        // An unauthenticated initialize: a server that needs auth answers 401 with a challenge.
        val probe = http.post(serverUrl) {
            contentType(ContentType.Application.Json)
            header("Accept", "application/json, text/event-stream")
            setBody("""{"jsonrpc":"2.0","id":0,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"locus","version":"0.1.0"}}}""")
        }
        if (probe.status.value != 401) return null
        val challenge = parseChallenge(probe.headers["WWW-Authenticate"].orEmpty())
        val prm = (listOfNotNull(challenge["resource_metadata"]?.takeIf { SignInAddresses.isSecure(it, serverUrl) }) + protectedResourceMetadataUrls(serverUrl))
            .firstNotNullOfOrNull { url -> fetchJson(url) }
            ?: throw McpAuthException(AgentErrorPhrase.MCP_NO_METADATA)
        // RFC 9728 §3.3: the metadata must describe this very server.
        val described = (prm["resource"] as? JsonPrimitive)?.contentOrNull
        if (described != null && runCatching { canonicalResource(described) }.getOrNull() != resource) {
            throw McpAuthException(AgentErrorPhrase.MCP_METADATA_OTHER_ADDRESS, described)
        }
        val issuer = (prm["authorization_servers"] as? JsonArray)?.firstNotNullOfOrNull { (it as? JsonPrimitive)?.contentOrNull }
            ?: throw McpAuthException(AgentErrorPhrase.MCP_NO_AUTH_SERVER)
        if (!SignInAddresses.isSecure(issuer, serverUrl)) throw McpAuthException(AgentErrorPhrase.MCP_AUTH_SERVER_NOT_HTTPS)
        val server = authServer(issuer, serverUrl)
        val scope = challenge["scope"] ?: (prm["scopes_supported"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.joinToString(" ")?.ifBlank { null }
        return Discovery(resource, scope, server)
    }

    private suspend fun authServer(issuer: String, serverUrl: String): AuthServer {
        val meta = authServerMetadataUrls(issuer).firstNotNullOfOrNull { url ->
            // The document must be for exactly this issuer, or it can't be trusted.
            fetchJson(url)?.takeIf { (it["issuer"] as? JsonPrimitive)?.contentOrNull == issuer }
        } ?: throw McpAuthException(AgentErrorPhrase.MCP_AUTH_METADATA_UNREADABLE, issuer)
        fun s(k: String) = (meta[k] as? JsonPrimitive)?.contentOrNull
        val methods = (meta["code_challenge_methods_supported"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        if (methods == null || "S256" !in methods) throw McpAuthException(AgentErrorPhrase.MCP_NO_PKCE)
        // Codes, verifiers and tokens travel to these, and the first one is opened in the browser.
        fun secure(k: String) = s(k)?.also { if (!SignInAddresses.isSecure(it, serverUrl)) throw McpAuthException(AgentErrorPhrase.MCP_ENDPOINT_NOT_HTTPS, k) }
        return AuthServer(
            issuer = issuer,
            authorizationEndpoint = secure("authorization_endpoint") ?: throw McpAuthException(AgentErrorPhrase.MCP_NO_AUTHORIZATION_ENDPOINT),
            tokenEndpoint = secure("token_endpoint") ?: throw McpAuthException(AgentErrorPhrase.MCP_NO_TOKEN_ENDPOINT),
            registrationEndpoint = secure("registration_endpoint"),
            issParameterSupported = s("authorization_response_iss_parameter_supported") == "true",
            scopesSupported = (meta["scopes_supported"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty(),
        )
    }

    /** Registers Locus as a native public client (RFC 7591) and returns its client id. */
    suspend fun register(server: AuthServer, redirectUri: String): String {
        val endpoint = server.registrationEndpoint
            ?: throw McpAuthException(AgentErrorPhrase.MCP_NEEDS_PREREGISTERED_CLIENT)
        val body = buildJsonObject {
            put("client_name", "Locus")
            putJsonArray("redirect_uris") { add(redirectUri) }
            putJsonArray("grant_types") { add("authorization_code"); add("refresh_token") }
            putJsonArray("response_types") { add("code") }
            put("token_endpoint_auth_method", "none")
            put("application_type", "native")
        }
        val response = http.post(endpoint) {
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        val obj = parse(response, REGISTRATION)
        return (obj["client_id"] as? JsonPrimitive)?.contentOrNull ?: throw McpAuthException(AgentErrorPhrase.MCP_NO_CLIENT_ID)
    }

    fun authorizationRequest(discovery: Discovery, clientId: String, redirectUri: String): PendingAuthorization {
        val verifier = randomToken(48)
        val state = randomToken(24)
        val scope = withOfflineAccess(discovery.scope, discovery.server.scopesSupported)
        val url = URLBuilder(discovery.server.authorizationEndpoint).apply {
            parameters.append("response_type", "code")
            parameters.append("client_id", clientId)
            parameters.append("redirect_uri", redirectUri)
            parameters.append("code_challenge", challengeFor(verifier))
            parameters.append("code_challenge_method", "S256")
            parameters.append("state", state)
            parameters.append("resource", discovery.resource)
            scope?.let { parameters.append("scope", it) }
        }.buildString()
        return PendingAuthorization(url, state, verifier, redirectUri)
    }

    /** Checks the redirect ([params] is its query) and exchanges the code for tokens. */
    suspend fun complete(discovery: Discovery, clientId: String, pending: PendingAuthorization, params: Map<String, String>): OAuthSession {
        if (params["state"] != pending.state) throw McpAuthException(AgentErrorPhrase.MCP_RESPONSE_MISMATCH)
        // RFC 9207: the response must come from the server we sent the user to.
        val iss = params["iss"]
        if (iss != null && iss != discovery.server.issuer) throw McpAuthException(AgentErrorPhrase.MCP_RESPONSE_UNEXPECTED_SERVER)
        if (iss == null && discovery.server.issParameterSupported) throw McpAuthException(AgentErrorPhrase.MCP_RESPONSE_NO_ISSUER)
        // The server's own words go through the same cleaning as its token endpoint's ([reason]).
        if (params["error"] != null) {
            throw ServerReason.ofRedirect(params)?.let { McpAuthException(AgentErrorPhrase.MCP_NOT_COMPLETED, it) } ?: McpAuthException(AgentErrorPhrase.SIGN_IN_NO_REASON)
        }
        val code = params["code"] ?: throw McpAuthException(AgentErrorPhrase.MCP_NO_CODE)
        val response = postToken(
            discovery.server.tokenEndpoint,
            parameters {
                append("grant_type", "authorization_code")
                append("code", code)
                append("redirect_uri", pending.redirectUri)
                append("client_id", clientId)
                append("code_verifier", pending.verifier)
                append("resource", discovery.resource)
            },
        )
        return session(parse(response, TOKEN_REQUEST), discovery.server.issuer, clientId, discovery.server.tokenEndpoint, discovery.resource, discovery.scope, previousRefresh = null)
    }

    fun needsRefresh(session: OAuthSession) = session.expiresAt != null && session.expiresAt - now() < 60_000

    /**
     * New tokens for [session]. Fails with [McpAuthException.expired] when the server refuses the sign-in itself
     * ([refusesRefresh]); a rate limit, a server error or no connection is a failure of this request only.
     */
    suspend fun refresh(session: OAuthSession): OAuthSession {
        // A session saved before its address was checked as [SignInAddresses.isSecure] does now needs a new sign-in.
        val refreshToken = session.refreshToken?.takeIf { SignInAddresses.isSecure(session.tokenEndpoint, session.resource) }
            ?: throw McpAuthException(AgentErrorPhrase.MCP_EXPIRED)
        val response = postToken(
            session.tokenEndpoint,
            parameters {
                append("grant_type", "refresh_token")
                append("refresh_token", refreshToken)
                append("client_id", session.clientId)
                append("resource", session.resource)
            },
        )
        if (response.refusesRefresh()) throw McpAuthException(AgentErrorPhrase.MCP_EXPIRED)
        return session(parse(response, TOKEN_REFRESH), session.issuer, session.clientId, session.tokenEndpoint, session.resource, session.scope, previousRefresh = refreshToken)
    }

    private fun session(obj: JsonObject, issuer: String, clientId: String, tokenEndpoint: String, resource: String, scope: String?, previousRefresh: String?): OAuthSession {
        fun s(k: String) = (obj[k] as? JsonPrimitive)?.contentOrNull
        val access = s("access_token") ?: throw McpAuthException(AgentErrorPhrase.MCP_NO_ACCESS_TOKEN)
        val expiresIn = (obj["expires_in"] as? JsonPrimitive)?.longOrNull
        return OAuthSession(
            issuer = issuer,
            clientId = clientId,
            tokenEndpoint = tokenEndpoint,
            resource = resource,
            scope = s("scope") ?: scope,
            accessToken = access,
            // Public clients get rotated refresh tokens; keep the old one only if no new one came.
            refreshToken = s("refresh_token") ?: previousRefresh,
            expiresAt = expiresIn?.let { now() + it * 1000 },
        )
    }

    private suspend fun fetchJson(url: String): JsonObject? = runCatching {
        val response = http.get(url) { header("Accept", "application/json") }
        if (response.status.value != 200) null else json.parseToJsonElement(response.bodyAsText()) as? JsonObject
    }.onFailure { if (it is CancellationException) throw it }.getOrNull()

    /**
     * The token endpoint's client: it doesn't follow redirects, so the form (a code and PKCE verifier, or a refresh
     * token) is never sent on to another address; [parse] refuses the redirect instead.
     */
    private val tokenHttp: HttpClient by lazy { http.config { followRedirects = false } }

    /** POSTs [form] to the token endpoint [url], asking for JSON (some servers answer form-encoded otherwise). */
    private suspend fun postToken(url: String, form: io.ktor.http.Parameters): HttpResponse =
        tokenHttp.submitForm(url, form) { header(HttpHeaders.Accept, "application/json") }

    /** How [parse] words a failure of one request: refused (with the status and reason), redirected, or not JSON. */
    private class Wording(val failed: AgentErrorPhrase, val redirected: AgentErrorPhrase, val notJson: AgentErrorPhrase)

    /**
     * A registration or token response's JSON, or a failure worded by [wording] ("Token request failed (400): …").
     * Its reason is a JSON error answer's `error_description` (cleaned by [ServerReason]: at most 200 characters, credentials scrubbed),
     * else its OAuth error code, else the status's name. Nothing else of the answer is ever quoted, and nothing at all
     * of a 2xx or 3xx one: a form-encoded token answer or a server's debug page can carry a token.
     */
    private suspend fun parse(response: HttpResponse, wording: Wording): JsonObject {
        val status = response.status
        val redirect = status.value in REDIRECTS
        val obj = if (redirect) null else runCatching { json.parseToJsonElement(response.bodyAsText()) as? JsonObject }.getOrNull()
        if (status.isSuccess() && obj != null) return obj
        throw when {
            redirect -> McpAuthException(wording.redirected, status.value.toString())
            status.isSuccess() -> McpAuthException(wording.notJson, status.value.toString())
            else -> McpAuthException(wording.failed, status.value.toString(), reason(obj) ?: HttpStatusCode.fromValue(status.value).description)
        }
    }

    companion object {
        private val random = SecureRandom()

        private val REGISTRATION = Wording(
            AgentErrorPhrase.MCP_REGISTRATION_FAILED, AgentErrorPhrase.MCP_REGISTRATION_REDIRECTED, AgentErrorPhrase.MCP_REGISTRATION_NOT_JSON,
        )
        private val TOKEN_REQUEST = Wording(AgentErrorPhrase.MCP_TOKEN_REQUEST_FAILED, AgentErrorPhrase.MCP_TOKEN_REDIRECTED, AgentErrorPhrase.MCP_TOKEN_NOT_JSON)
        private val TOKEN_REFRESH = Wording(AgentErrorPhrase.MCP_TOKEN_REFRESH_FAILED, AgentErrorPhrase.MCP_TOKEN_REDIRECTED, AgentErrorPhrase.MCP_TOKEN_NOT_JSON)

        /** The 3xx statuses: a redirect, never followed for the token endpoint. */
        private val REDIRECTS = 300..399

        /** An OAuth error code (RFC 6749, section 5.2: `invalid_grant`, `invalid_client`…). */
        private val OAUTH_ERROR_CODE = Regex("[a-z_]{1,40}")

        /** A JSON error answer's own reason ([parse]); null when it gives none. */
        private fun reason(obj: JsonObject?): String? {
            fun s(key: String) = (obj?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val description = s("error_description")?.let(ServerReason::clean)?.takeIf { it.isNotEmpty() }
            return description ?: s("error")?.takeIf(OAUTH_ERROR_CODE::matches)
        }

        fun randomToken(bytes: Int): String = ByteArray(bytes).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

        /** PKCE S256: BASE64URL(SHA256(verifier)). */
        fun challengeFor(verifier: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

        /** The server's canonical URI for `resource`: lowercase scheme and host, no fragment or query, no trailing slash. */
        fun canonicalResource(serverUrl: String): String {
            val u = Url(serverUrl)
            val port = if (u.port == u.protocol.defaultPort) "" else ":${u.port}"
            return "${u.protocol.name.lowercase()}://${u.host.lowercase()}$port${u.encodedPath.trimEnd('/')}"
        }

        /**
         * Whether a token issued for [resource] (RFC 8707, the canonical URI it was requested for) may
         * be sent to [serverUrl]: the same canonical URI, or one below it at a path-segment boundary
         * (`https://a.test/mcp` covers `https://a.test/mcp/sse`, not `https://a.test/mcpx` or another host).
         */
        fun covers(resource: String, serverUrl: String): Boolean {
            val target = runCatching { canonicalResource(serverUrl) }.getOrNull() ?: return false
            val issued = runCatching { canonicalResource(resource) }.getOrNull() ?: return false
            return target == issued || target.startsWith("$issued/")
        }

        /** RFC 9728 well-known locations: path-specific first, then the root. */
        fun protectedResourceMetadataUrls(serverUrl: String): List<String> {
            val u = Url(serverUrl)
            val origin = "${u.protocol.name}://${u.hostWithPortIfSpecified()}"
            val path = u.encodedPath.trimEnd('/')
            return listOfNotNull(
                path.takeIf { it.isNotEmpty() }?.let { "$origin/.well-known/oauth-protected-resource$it" },
                "$origin/.well-known/oauth-protected-resource",
            )
        }

        /** RFC 8414 and OpenID discovery locations, in the order the MCP spec gives. */
        fun authServerMetadataUrls(issuer: String): List<String> {
            val u = Url(issuer)
            val origin = "${u.protocol.name}://${u.hostWithPortIfSpecified()}"
            val path = u.encodedPath.trimEnd('/')
            return if (path.isEmpty()) {
                listOf("$origin/.well-known/oauth-authorization-server", "$origin/.well-known/openid-configuration")
            } else {
                listOf(
                    "$origin/.well-known/oauth-authorization-server$path",
                    "$origin/.well-known/openid-configuration$path",
                    "$origin$path/.well-known/openid-configuration",
                )
            }
        }

        /** Parses `Bearer resource_metadata="…", scope="…"` into its parameters. */
        fun parseChallenge(header: String): Map<String, String> =
            Regex("""([A-Za-z_]+)\s*=\s*(?:"((?:[^"\\]|\\.)*)"|([^\s,]+))""").findAll(header)
                .associate { m -> m.groupValues[1] to (m.groupValues[2].ifEmpty { m.groupValues[3] }).replace("\\\"", "\"") }

        /**
         * Asks for offline_access too when the server offers it, so the sign-in can be refreshed.
         * Not when no scope is known: a lone offline_access would replace the server's defaults.
         */
        fun withOfflineAccess(scope: String?, supported: List<String>): String? {
            if (scope.isNullOrBlank() || "offline_access" !in supported) return scope
            val parts = scope?.split(' ')?.filter { it.isNotBlank() }.orEmpty()
            return (parts + "offline_access").distinct().joinToString(" ")
        }

        private fun Url.hostWithPortIfSpecified() = if (port == protocol.defaultPort) host else "$host:$port"
    }
}
