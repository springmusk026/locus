package dev.locus.core.model

import java.net.URI

/**
 * Claude on a cloud platform, spoken through the Anthropic Messages adapter (format [ApiFormat.ANTHROPIC_MESSAGES]).
 * Which platform a provider uses follows from its stored address, as Azure's does ([AzureEndpoint]): no new wire format.
 *
 * - [Bedrock]: "Claude in Amazon Bedrock" on the `bedrock-mantle` endpoint, the Messages API at
 *   `https://bedrock-mantle.{region}.api.aws/anthropic/v1/messages` with SSE streaming and the Claude API's body; model
 *   ids carry an `anthropic.` prefix (https://platform.claude.com/docs/en/build-with-claude/claude-in-amazon-bedrock).
 *   The models served only on `bedrock-runtime` go to its Messages API at the same path ([Bedrock.endpoint], #785).
 * - [Vertex]: "Claude Models on Google Cloud (Google managed)", `…/v1/projects/{project}/locations/{location}/publishers/
 *   anthropic/models/{model}:streamRawPredict`, the model in the URL and `anthropic_version` in the body
 *   (https://platform.claude.com/docs/en/build-with-claude/claude-models-on-google-cloud/google-managed).
 */
sealed interface AnthropicCloud {
    /**
     * Amazon Bedrock in [region] (`us-east-1`). The provider stores the `bedrock-mantle` address ([baseUrl]); each
     * request goes where its model is served ([endpoint]).
     */
    data class Bedrock(val region: String) : AnthropicCloud {
        val baseUrl: String get() = "https://bedrock-mantle.$region.api.aws/anthropic"
        val host: String get() = "bedrock-mantle.$region.api.aws"

        /**
         * Where a request for platform model id [model] goes: `bedrock-runtime` for the models AWS serves only there
         * ([RUNTIME_MODELS], by Claude API id), `bedrock-mantle` for every other one. Both take the Messages API at
         * `/anthropic/v1/messages`. The one place this choice is made. A typed id may be in capitals, carry a `-v1:0`
         * version, or be the ARN of an inference profile that ends in the id.
         */
        fun endpoint(model: String): BedrockEndpoint =
            if (apiModel(model) in RUNTIME_MODELS) {
                BedrockEndpoint("bedrock-runtime.$region.amazonaws.com", BEDROCK_RUNTIME_SERVICE, runtime = true)
            } else {
                BedrockEndpoint(host, BEDROCK_SERVICE, runtime = false)
            }
    }

    /**
     * One Bedrock endpoint of the Messages API: its [host], the SigV4 [service] requests to it are signed for, and
     * whether it's `bedrock-runtime` ([runtime]: a Bedrock API key goes as `x-api-key` there).
     */
    data class BedrockEndpoint(val host: String, val service: String, val runtime: Boolean) {
        val url: String get() = "https://$host$MESSAGES_PATH"

        /**
         * The command that sets the account's data retention mode to `aws_review` in [region] for this endpoint: "The two
         * endpoints keep separate account settings" (https://docs.aws.amazon.com/bedrock/latest/userguide/data-retention.html,
         * read 2026-12-23), and the AWS CLI's command sets only `bedrock-runtime`'s.
         */
        fun retentionCommand(region: String): String =
            if (runtime) {
                "aws bedrock put-account-data-retention --mode aws_review --region $region"
            } else {
                "curl -X PUT https://$host/v1/data_retention -H \"x-api-key: \$BEDROCK_API_KEY\" " +
                    "-H \"Content-Type: application/json\" -d '{\"mode\": \"aws_review\"}'"
            }
    }

    /** Google Cloud's Agent Platform (Vertex AI): [project] and [location] (`global`, `us`, `eu` or a region). */
    data class Vertex(val project: String, val location: String) : AnthropicCloud {
        val baseUrl: String get() = "https://${vertexHost(location)}/v1/projects/$project/locations/$location/publishers/anthropic/models"
    }

    companion object {
        /** The Bedrock Messages API's SigV4 service name (the docs' `--aws-sigv4 "aws:amz:{region}:bedrock-mantle"`). */
        const val BEDROCK_SERVICE = "bedrock-mantle"

        /**
         * `bedrock-runtime`'s SigV4 service name (AWS's endpoints page signs its invoke samples with
         * `--aws-sigv4 "aws:amz:us-east-1:bedrock"`). That it's the same for runtime's `/anthropic` route is inferred.
         */
        const val BEDROCK_RUNTIME_SERVICE = "bedrock"

        /** The path of the Messages API on both Bedrock endpoints. */
        const val MESSAGES_PATH = "/anthropic/v1/messages"

        /**
         * Claude API ids of the models AWS serves on `bedrock-runtime` only, not on `bedrock-mantle` (AWS's model
         * endpoint availability page, https://docs.aws.amazon.com/bedrock/latest/userguide/models-endpoint-availability.html,
         * read 2026-12-23).
         */
        val RUNTIME_MODELS = setOf("claude-opus-5-6", "claude-sonnet-5-6", "claude-fable-5-2", "claude-mythos-5-2")

        /** The Vertex location the docs recommend: any region with capacity, no regional premium. */
        const val VERTEX_DEFAULT_LOCATION = "global"

        /** AWS regions: `us-east-1`, `eu-central-2`, `ap-southeast-4`, `us-gov-west-1`. */
        private val AWS_REGION = Regex("^[a-z]{2}(-[a-z]+)+-\\d{1,2}$")

        /** Google Cloud project ids: 6 to 30 lowercase letters, digits and hyphens, starting with a letter. */
        private val GCP_PROJECT = Regex("^[a-z][a-z0-9-]{4,28}[a-z0-9]$")

        /** Vertex locations: `global`, the `us`/`eu` multi-regions, or a region such as `us-east5` or `europe-west1`. */
        private val GCP_REGION = Regex("^[a-z]+-[a-z]+\\d{1,2}$")
        private val MULTI_REGIONS = setOf("us", "eu")

        private val BEDROCK_HOST = Regex("^bedrock-mantle\\.([a-z0-9-]+)\\.api\\.aws$")
        private val VERTEX_PATH = Regex("^/v1/projects/([^/]+)/locations/([^/]+)/publishers/anthropic/models$")

        /** Cross-region inference-profile prefixes in front of a Bedrock model id (`us.anthropic.claude-…`); [ModelNames] strips them too. */
        internal val GEO_PREFIXES = listOf("global.", "us.", "eu.", "jp.", "au.", "apac.", "in.")
        private const val BEDROCK_MODEL_PREFIX = "anthropic."
        private val BEDROCK_VERSION = Regex("""-v\d+(:\d+)?$""")

        /**
         * The documented model ids, for the model list (neither platform serves the Models API). The models served on
         * `bedrock-runtime` only come last, with the `global.` prefix they need in most regions (a bare id there is a 400,
         * "… with on-demand throughput isn't supported"; Anthropic's Bedrock page lists `global.` and `us.` for them),
         * and Opus 5.6 and Fable 5.2 also need the account's data retention set to `aws_review`
         * (https://docs.aws.amazon.com/bedrock/latest/userguide/data-retention.html, read 2026-12-23). A new Bedrock
         * provider still starts on the preset's `anthropic.claude-opus-5-5`. Mythos 5.2 isn't listed: it's limited to
         * Project Glasswing.
         */
        val BEDROCK_MODELS = listOf(
            "anthropic.claude-fable-5-1", "anthropic.claude-fable-5", "anthropic.claude-opus-5-5", "anthropic.claude-opus-5",
            "anthropic.claude-opus-4-8", "anthropic.claude-opus-4-7", "anthropic.claude-sonnet-5-5", "anthropic.claude-sonnet-5",
            "anthropic.claude-haiku-5-5", "anthropic.claude-haiku-4-5",
            "global.anthropic.claude-opus-5-6", "global.anthropic.claude-sonnet-5-6", "global.anthropic.claude-fable-5-2",
        )

        /** Vertex serves Claude Opus 5.6 and Sonnet 5.6 too (https://platform.claude.com/docs/en/about-claude/models/overview, read 2026-12-22). */
        val VERTEX_MODELS = listOf(
            "claude-opus-5-6", "claude-sonnet-5-6", "claude-fable-5-2", "claude-fable-5-1", "claude-fable-5", "claude-opus-5-5", "claude-opus-5", "claude-opus-4-8",
            "claude-opus-4-7", "claude-opus-4-6", "claude-sonnet-5-5", "claude-sonnet-5", "claude-sonnet-4-6", "claude-haiku-5-5",
            "claude-haiku-4-5@20251001",
        )

        /**
         * Each listed model's context window in tokens, by its Claude API id ([canonicalModel], without a date), so a
         * model picked from the list stores its window and a chat on it compacts before it overflows. From Anthropic's
         * models overview, "All models" table (https://platform.claude.com/docs/en/about-claude/models/overview), read
         * 2026-12-20 (Opus 5.6 and Sonnet 5.6 read 2026-12-22), and AWS's Opus 5.5 model card
         * (https://docs.aws.amazon.com/bedrock/latest/userguide/model-card-anthropic-claude-opus-5.html).
         */
        private val CONTEXT_WINDOWS = mapOf(
            "claude-opus-5-6" to 1_000_000, "claude-sonnet-5-6" to 1_000_000,
            "claude-fable-5-2" to 1_000_000, "claude-fable-5-1" to 1_000_000, "claude-fable-5" to 1_000_000,
            "claude-opus-5-5" to 1_000_000, "claude-opus-5" to 1_000_000, "claude-opus-4-8" to 1_000_000,
            "claude-opus-4-7" to 1_000_000, "claude-opus-4-6" to 1_000_000,
            "claude-sonnet-5-5" to 1_000_000, "claude-sonnet-5" to 1_000_000, "claude-sonnet-4-6" to 1_000_000,
            "claude-haiku-5-5" to 1_000_000, "claude-haiku-4-5" to 200_000,
        )

        /**
         * The window assumed for a Claude id the table doesn't have: 200,000, the smallest window of a current Claude
         * model (Claude Haiku 4.5, same overview), so an unknown model compacts early rather than overflows.
         */
        const val FALLBACK_CONTEXT_WINDOW = 200_000

        private val DATE_SUFFIX = Regex("-\\d{8}$")

        /** The platform [baseUrl] points at, or null for Anthropic's own API and any other host. */
        fun parse(baseUrl: String): AnthropicCloud? {
            val uri = runCatching { URI(baseUrl.trim().trimEnd('/')) }.getOrNull()
            val https = uri != null && uri.scheme.equals("https", ignoreCase = true) && uri.rawUserInfo == null && uri.port == -1 && uri.rawQuery == null
            val host = uri?.host?.lowercase()?.takeIf { https }
            return if (uri == null || host == null) null else bedrock(host, uri.rawPath.orEmpty()) ?: vertex(host, uri.rawPath.orEmpty())
        }

        private fun bedrock(host: String, path: String): Bedrock? =
            BEDROCK_HOST.matchEntire(host)?.groupValues?.get(1)?.takeIf { isAwsRegion(it) && path == "/anthropic" }?.let(::Bedrock)

        private fun vertex(host: String, path: String): Vertex? = VERTEX_PATH.matchEntire(path)
            ?.let { Vertex(it.groupValues[1], it.groupValues[2]) }
            ?.takeIf { isGcpProject(it.project) && isVertexLocation(it.location) && vertexHost(it.location) == host }

        fun isAwsRegion(text: String): Boolean = AWS_REGION.matches(text)

        fun isGcpProject(text: String): Boolean = GCP_PROJECT.matches(text)

        fun isVertexLocation(text: String): Boolean = text == VERTEX_DEFAULT_LOCATION || text in MULTI_REGIONS || GCP_REGION.matches(text)

        /** The host for a Vertex [location]: global, a multi-region (`aiplatform.us.rep.googleapis.com`) or a region. */
        fun vertexHost(location: String): String = when (location) {
            VERTEX_DEFAULT_LOCATION -> "aiplatform.googleapis.com"
            in MULTI_REGIONS -> "aiplatform.$location.rep.googleapis.com"
            else -> "$location-aiplatform.googleapis.com"
        }

        /**
         * The Claude API's id for a platform model id, for capability lookups (effort, thinking, compaction tables):
         * `us.anthropic.claude-opus-4-8` and `anthropic.claude-opus-4-8` → `claude-opus-4-8`, and Vertex's
         * `claude-haiku-4-5@20251001` → `claude-haiku-4-5-20251001`. Anything else comes back as it is.
         */
        fun canonicalModel(id: String): String {
            val text = id.trim()
            val geo = GEO_PREFIXES.firstOrNull { text.startsWith(it + BEDROCK_MODEL_PREFIX) }
            val bare = text.removePrefix(geo.orEmpty()).removePrefix(BEDROCK_MODEL_PREFIX)
            return bare.replace('@', '-')
        }

        /**
         * The Claude API's undated id for any documented form of a platform model id: [canonicalModel], also of an
         * inference profile's ARN, with Bedrock's version (`-v1`, `-v1:0`) and a snapshot date (`@20251001`) left out.
         */
        fun apiModel(id: String): String =
            canonicalModel(id.substringAfterLast('/').lowercase()).replace(BEDROCK_VERSION, "").replace(DATE_SUFFIX, "")

        /**
         * The documented context window of platform model [id] (`us.anthropic.claude-opus-5-5`, `claude-haiku-4-5@20251001`),
         * or null when [CONTEXT_WINDOWS] doesn't have it.
         */
        fun documentedContextWindow(id: String): Int? = CONTEXT_WINDOWS[canonicalModel(id).lowercase().replace(DATE_SUFFIX, "")]

        /** [id]'s documented window, else [FALLBACK_CONTEXT_WINDOW]: what a Bedrock or Vertex chat with no saved window uses. */
        fun contextWindow(id: String): Int = documentedContextWindow(id) ?: FALLBACK_CONTEXT_WINDOW
    }
}

/** The Amazon Bedrock fields of the provider editor and onboarding: the AWS [region]. */
data class BedrockForm(val region: String) {
    enum class Problem { EMPTY, INVALID }

    val problem: Problem? get() = when {
        region.isBlank() -> Problem.EMPTY
        !AnthropicCloud.isAwsRegion(region.trim()) -> Problem.INVALID
        else -> null
    }

    /** The address to store, or empty while the region isn't valid. */
    val baseUrl: String get() = if (problem == null) AnthropicCloud.Bedrock(region.trim()).baseUrl else ""

    val valid: Boolean get() = problem == null

    companion object {
        /** The form for a saved provider's [baseUrl]; empty when it isn't a Bedrock address. */
        fun of(baseUrl: String): BedrockForm = BedrockForm((AnthropicCloud.parse(baseUrl) as? AnthropicCloud.Bedrock)?.region.orEmpty())
    }
}

/** The Google Vertex AI fields of the provider editor and onboarding: the Cloud [project] id and the [location]. */
data class VertexForm(val project: String, val location: String = AnthropicCloud.VERTEX_DEFAULT_LOCATION) {
    enum class Problem { EMPTY, INVALID }

    val projectProblem: Problem? get() = when {
        project.isBlank() -> Problem.EMPTY
        !AnthropicCloud.isGcpProject(project.trim()) -> Problem.INVALID
        else -> null
    }

    val locationProblem: Problem? get() = when {
        location.isBlank() -> Problem.EMPTY
        !AnthropicCloud.isVertexLocation(location.trim()) -> Problem.INVALID
        else -> null
    }

    /** The address to store, or empty while a field isn't valid. */
    val baseUrl: String get() = if (valid) AnthropicCloud.Vertex(project.trim(), location.trim()).baseUrl else ""

    val valid: Boolean get() = projectProblem == null && locationProblem == null

    companion object {
        /** The form for a saved provider's [baseUrl]; a blank project and the default location when it isn't a Vertex address. */
        fun of(baseUrl: String): VertexForm {
            val v = AnthropicCloud.parse(baseUrl) as? AnthropicCloud.Vertex
            return if (v == null) VertexForm("") else VertexForm(v.project, v.location)
        }
    }
}

/**
 * The cloud fields of the provider editor and onboarding for a [kind]: Bedrock's [region], or Vertex's [project] and
 * [location]. The provider stores [baseUrl]; its one secret holds the credential ([CloudSecrets]).
 */
data class CloudForm(
    val kind: CloudKind,
    val region: String = "",
    val project: String = "",
    val location: String = AnthropicCloud.VERTEX_DEFAULT_LOCATION,
) {
    val bedrock: BedrockForm get() = BedrockForm(region)
    val vertex: VertexForm get() = VertexForm(project, location)

    /** The address to store, or empty while a field isn't valid. */
    val baseUrl: String get() = if (kind == CloudKind.BEDROCK) bedrock.baseUrl else vertex.baseUrl

    val valid: Boolean get() = if (kind == CloudKind.BEDROCK) bedrock.valid else vertex.valid

    /** Whether a typed credential can be saved: a Vertex key that looks like JSON must be a usable service-account key. */
    fun credentialOk(key: String): Boolean = kind == CloudKind.BEDROCK || CloudSecrets.vertexKeyProblem(key) == null

    companion object {
        /** The form for a provider at [baseUrl] (blank fields when it isn't one of [kind]'s addresses). */
        fun of(kind: CloudKind, baseUrl: String): CloudForm = when (kind) {
            CloudKind.BEDROCK -> CloudForm(kind, region = BedrockForm.of(baseUrl).region)
            CloudKind.VERTEX -> VertexForm.of(baseUrl).let { CloudForm(kind, project = it.project, location = it.location) }
        }
    }
}
