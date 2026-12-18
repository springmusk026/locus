package dev.locus.core.model

import java.net.URI
import java.net.URLDecoder

/**
 * An Azure OpenAI (or Microsoft Foundry) resource's address in the form Locus stores: [baseUrl] is the v1 API's
 * root, `https://{host}/openai/v1`, and [deployment] the deployment named by a pasted legacy URL, when there was one.
 *
 * Only the v1 API is supported. Microsoft made it generally available in August 2025 and recommends it going
 * forward: no dated `api-version` parameter, the deployment name goes in the request's `model`, and the same
 * OpenAI paths (`/openai/v1/chat/completions`, `/openai/v1/responses`, `/openai/v1/models`) as OpenAI's own API
 * (https://learn.microsoft.com/en-us/azure/ai-foundry/openai/api-version-lifecycle). Resources answer on
 * `{resource}.openai.azure.com`, `{resource}.services.ai.azure.com` (Foundry) or `{resource}.cognitiveservices.azure.com`.
 * A key goes in the `api-key` header (the REST examples on that page); Entra ID tokens would use `Authorization: Bearer`,
 * which Locus doesn't offer for Azure.
 *
 * The older per-deployment form, `https://{resource}.openai.azure.com/openai/deployments/{deployment}/chat/completions?api-version=…`,
 * is accepted as input only: [parse] turns it into the v1 address and hands back its deployment.
 */
data class AzureEndpoint(val baseUrl: String, val deployment: String? = null) {

    /** Why an address typed in the resource field can't be used, for the field's error. */
    enum class Problem { EMPTY, NOT_HTTPS, NOT_AZURE }

    companion object {
        /** The hosts Azure OpenAI and Foundry resources answer on; a resource's name is the label before one. */
        val HOST_SUFFIXES = listOf(".openai.azure.com", ".services.ai.azure.com", ".cognitiveservices.azure.com")

        /** The v1 API's path under the host. */
        const val V1_PATH = "/openai/v1"

        /** Azure resource names: letters, digits and hyphens, 2 to 64, not starting or ending with a hyphen. */
        private val RESOURCE_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9-]{0,62}[A-Za-z0-9]$")

        /** Deployment names: letters, digits, `-`, `_` and `.`, up to 64. */
        private val DEPLOYMENT_NAME = Regex("^[A-Za-z0-9._-]{1,64}$")

        private val LEGACY_PATH = Regex("^/openai/deployments/([^/]+)(/.*)?$")

        /** Paths under the v1 root a pasted URL may end with: the root, or one of the endpoints under it. */
        private val V1_TAILS = setOf("", "/chat/completions", "/responses", "/models")

        private const val HTTPS_PORT = 443

        /** Whether [baseUrl] is an Azure OpenAI or Foundry resource over https, so its key goes in `api-key`. */
        fun isAzure(baseUrl: String): Boolean = "://" in baseUrl && azureHost(baseUrl) != null

        /**
         * [input] as a v1 address, or null when it isn't one: a bare resource name (`my-res`), the resource's endpoint
         * (`https://my-res.openai.azure.com`, with or without `/openai` or `/openai/v1`, or a v1 endpoint under it), or a
         * legacy deployment URL, whose deployment comes back too. Only https; a query (`api-version`) is dropped.
         */
        fun parse(input: String): AzureEndpoint? {
            val text = input.trim()
            if (RESOURCE_NAME.matches(text)) return AzureEndpoint(v1("${text.lowercase()}.openai.azure.com"))
            val uri = uri(text)
            val host = uri?.let(::azureHost)
            return if (uri == null || host == null) null else fromPath(host, uri.rawPath.orEmpty().trimEnd('/'))
        }

        /** The address for [host] with a pasted URL's [path]: the v1 root or an endpoint under it, or a legacy deployment's. */
        private fun fromPath(host: String, path: String): AzureEndpoint? {
            val legacy = LEGACY_PATH.matchEntire(path)
            if (legacy != null) {
                val deployment = runCatching { URLDecoder.decode(legacy.groupValues[1], Charsets.UTF_8) }.getOrNull()
                return deployment?.takeIf(::isDeployment)?.let { AzureEndpoint(v1(host), it) }
            }
            val known = path.isEmpty() || path == "/openai" || (path.startsWith(V1_PATH) && path.removePrefix(V1_PATH) in V1_TAILS)
            return if (known) AzureEndpoint(v1(host)) else null
        }

        private fun v1(host: String) = "https://$host$V1_PATH"

        /** Why [input] can't be [parse]d, or null when it can. */
        fun problem(input: String): Problem? = when {
            input.isBlank() -> Problem.EMPTY
            parse(input) != null -> null
            input.trim().startsWith("http://", ignoreCase = true) -> Problem.NOT_HTTPS
            else -> Problem.NOT_AZURE
        }

        /** Whether [name] can be a deployment name (it goes in the request's `model`). */
        fun isDeployment(name: String): Boolean = DEPLOYMENT_NAME.matches(name)

        /** The resource host of [baseUrl] when it's an https Azure address on the default port, else null. */
        private fun azureHost(baseUrl: String): String? = uri(baseUrl.trim())?.let(::azureHost)

        private fun azureHost(uri: URI): String? {
            val https = uri.scheme.equals("https", ignoreCase = true) && uri.rawUserInfo == null && (uri.port == -1 || uri.port == HTTPS_PORT)
            val host = uri.host?.lowercase()?.trimEnd('.')?.takeIf { https }
            val suffix = host?.let { h -> HOST_SUFFIXES.firstOrNull { h.endsWith(it) } }
            return host?.takeIf { suffix != null && RESOURCE_NAME.matches(it.removeSuffix(suffix)) }
        }

        /** [text] as a URI; one without a scheme (`my-res.openai.azure.com/openai`) is read as https. */
        private fun uri(text: String): URI? =
            if (text.isEmpty() || text.any(Char::isWhitespace)) null else runCatching { URI(if ("://" in text) text else "https://$text") }.getOrNull()
    }
}

/**
 * The Azure fields of the provider editor and onboarding: [endpoint] as typed (a resource name or a URL) and
 * [deployment]. The provider stores [baseUrl] and the deployment as its model.
 */
data class AzureForm(val endpoint: String, val deployment: String) {
    val parsed: AzureEndpoint? get() = AzureEndpoint.parse(endpoint)

    val endpointProblem: AzureEndpoint.Problem? get() = AzureEndpoint.problem(endpoint)

    /** Why the deployment can't be used, or null when it can. */
    val deploymentProblem: DeploymentProblem? get() = when {
        deployment.isBlank() -> DeploymentProblem.EMPTY
        !AzureEndpoint.isDeployment(deployment.trim()) -> DeploymentProblem.INVALID
        else -> null
    }

    /** The v1 address to store, or empty while the endpoint isn't one. */
    val baseUrl: String get() = parsed?.baseUrl.orEmpty()

    val valid: Boolean get() = endpointProblem == null && deploymentProblem == null

    /**
     * The form after the endpoint field was changed to [text]. A pasted legacy deployment URL fills both fields: the
     * endpoint becomes the resource's v1 address, the deployment the one the URL named.
     */
    fun withEndpoint(text: String): AzureForm {
        val legacy = AzureEndpoint.parse(text)?.takeIf { it.deployment != null } ?: return copy(endpoint = text)
        return AzureForm(legacy.baseUrl, legacy.deployment.orEmpty())
    }

    enum class DeploymentProblem { EMPTY, INVALID }
}
