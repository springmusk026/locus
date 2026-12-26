package dev.locus.core.agent.integrations

import dev.locus.core.agent.ToolException
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.tools.Workspace
import io.ktor.client.HttpClient
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.security.SecureRandom

/**
 * The hosts a page can be published to from the UI (docs/design/publish.md): the deploy integrations the
 * user set up in Settings → Integrations. [canUnpublish] is true for all three: each publish gets its own
 * site (Netlify), Worker (Cloudflare) or project (Vercel), so removing it removes nothing else.
 */
enum class PublishHost(val id: String, val integration: Integration, val canUnpublish: Boolean = true) {
    NETLIFY("netlify", Integrations.netlify),
    CLOUDFLARE("cloudflare", Integrations.cloudflare),
    VERCEL("vercel", Integrations.vercel),
    ;

    companion object {
        fun byId(id: String): PublishHost? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Where a published page lives: [site] is what an update or unpublish names (a site ID, Worker or project name).
 * [pending]: the deploy the host has taken and is still processing, so the page (or its update) isn't online yet
 * ([SitePublisher.pendingDeploy]); null when it is.
 */
data class PublishedSite(val host: PublishHost, val site: String, val url: String?, val pending: String? = null)

/** What became of a deploy that was still being processed. */
enum class PendingDeploy { PROCESSING, ONLINE, FAILED }

/** A deploy as its host has it: how far it is, and the host's own [reason] when it failed. */
private class Look(val state: PendingDeploy, val reason: String? = null)

private fun netlifyState(state: String?): PendingDeploy = when (state) {
    "ready" -> PendingDeploy.ONLINE
    "error" -> PendingDeploy.FAILED
    else -> PendingDeploy.PROCESSING
}

/**
 * A Vercel deployment's state (docs/design/publish.md, "Vercel's states"). `READY` is only built: production serves it once
 * its substate leaves `STAGED`. A `BLOCKED` one waits for someone's access in Vercel, so it doesn't come online by itself.
 */
private fun vercelLook(deployment: JsonObject): Look = when (deployment.field("readyState") ?: deployment.field("status")) {
    "READY" -> Look(if (deployment.field("readySubstate") == "STAGED") PendingDeploy.PROCESSING else PendingDeploy.ONLINE)
    "ERROR", "CANCELED", "BLOCKED" -> Look(PendingDeploy.FAILED, deployment.field("errorMessage") ?: deployment.field("readyStateReason"))
    else -> Look(PendingDeploy.PROCESSING)
}

/** The most of a host's own reason a failed publish shows, in characters. */
private const val MAX_REASON = 300

/**
 * Publishes a folder the app built (a chat or an artifact as a static page) through the same deploy code
 * the agent's tools use (`netlifyDeployFolder`, `CloudflareDeployStatic.deploy`, `vercelDeployFolder`), so
 * there is one HTTP path per provider. It's the user's own action in the UI: no tool, no approval card,
 * nothing in any chat's tool list.
 *
 * - Netlify: a production deploy to a site of its own, `https://NAME.netlify.app`.
 * - Cloudflare: a static-assets Worker of its own (tagged `locus-static`), `https://NAME.SUBDOMAIN.workers.dev`.
 * - Vercel: a production deployment of a project of its own with no framework; the URL is the project's
 *   production domain (`/v9/projects/{name}/domains?production=true`), which Vercel's default Standard
 *   Protection leaves public. A generated deployment URL would ask visitors to sign in to Vercel.
 */
class SitePublisher(
    http: HttpClient,
    private val secrets: SecretResolver,
    /** Between two looks at a deploy the host is still processing. */
    private val pause: suspend () -> Unit = { delay(LOOK_EVERY_MS) },
) {
    private val netlify = NetlifyApi(http, secrets)
    private val cloudflare = CloudflareApi(http, secrets)
    private val vercel = VercelApi(http, secrets)

    /** The hosts with a key saved, in a fixed order. */
    suspend fun configured(): List<PublishHost> =
        PublishHost.entries.filter { !secrets.resolve(it.integration.secret).isNullOrBlank() }

    /** [publish] on Netlify; one it's still processing after [watched] is [PublishedSite.pending]. */
    private suspend fun toNetlify(files: SiteFolder, site: String, update: Boolean, onSite: suspend (PublishedSite, Boolean) -> Unit): PublishedSite {
        val d = netlifyDeployFolder(netlify, files, site, production = true, createSite = !update, title = "Published from Locus") { id, url ->
            onSite(PublishedSite(PublishHost.NETLIFY, id, url), true)
        }
        val published = PublishedSite(PublishHost.NETLIFY, d.siteId, d.url, pending = d.deployId)
        val state = watched(published, Look(netlifyState(d.state), d.reason), onSite)
        return if (state == PendingDeploy.ONLINE) published.copy(pending = null) else published
    }

    /**
     * [publish] on Vercel, the same way: it makes the deployment at once and builds it afterwards. The address is asked for
     * last, when Vercel is most likely to have given one, and also for a page that is still pending; it's never guessed.
     */
    private suspend fun toVercel(files: SiteFolder, site: String, onSite: suspend (PublishedSite, Boolean) -> Unit): PublishedSite {
        val (created, _) = vercelDeployFolder(vercel, site, production = true, redeploy = null, folder = files, framework = "static") { there ->
            onSite(PublishedSite(PublishHost.VERCEL, site, null), there)
        }
        val deploy = created.field("id") ?: throw ToolException("Unexpected response from Vercel.")
        val state = watched(PublishedSite(PublishHost.VERCEL, site, null, pending = deploy), vercelLook(created), onSite)
        return PublishedSite(PublishHost.VERCEL, site, vercelProductionUrl(site), pending = deploy.takeIf { state != PendingDeploy.ONLINE })
    }

    /**
     * Watches [site]'s [PublishedSite.pending] deploy, [first] when it was made, until it ended or for [LOOKS] looks. One
     * the host gave up on throws with its reason, cut to [MAX_REASON].
     */
    private suspend fun watched(site: PublishedSite, first: Look, onSite: suspend (PublishedSite, Boolean) -> Unit): PendingDeploy {
        var now = first
        var looks = 0
        // Kept before the first look: the app may be ended while it waits.
        if (now.state == PendingDeploy.PROCESSING) onSite(site, true)
        while (now.state == PendingDeploy.PROCESSING && looks++ < LOOKS) {
            pause()
            // Everything is uploaded: a look that fails says nothing about the page.
            now = lookedAt(site) ?: continue
        }
        if (now.state == PendingDeploy.FAILED) {
            val reason = now.reason?.trim()?.takeIf { it.isNotEmpty() }?.let { ": ${it.take(MAX_REASON)}" } ?: "."
            throw ToolException("${site.host.integration.name} couldn't put the page online$reason")
        }
        return now.state
    }

    /**
     * [site]'s [PublishedSite.pending] deploy as its host has it now, a failed one when it's gone (itself, or its site);
     * null when the host can't say within [LOOK_MS], or the id isn't one of that host's.
     */
    private suspend fun lookedAt(site: PublishedSite): Look? = withTimeoutOrNull(LOOK_MS) {
        val deploy = site.pending.orEmpty()
        try {
            when {
                site.host == PublishHost.NETLIFY && NetlifyApi.DEPLOY_ID.matches(deploy) ->
                    netlify.call(HttpMethod.Get, "/deploys/$deploy").asObj()?.let { Look(netlifyState(it.field("state")), it.field("error_message")) }
                site.host == PublishHost.VERCEL && VercelApi.DEPLOYMENT_ID.matches(deploy) ->
                    vercel.call(HttpMethod.Get, "/v13/deployments/$deploy").asObj()?.let(::vercelLook)
                else -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            Look(PendingDeploy.FAILED).takeIf { e.isNotFound }
        }
    }

    /** What became of [site]'s [PublishedSite.pending] deploy; still processing when the host can't be asked now. */
    suspend fun pendingDeploy(site: PublishedSite): PendingDeploy = lookedAt(site)?.state ?: PendingDeploy.PROCESSING

    /**
     * Deploys every file under [folder] to [site] on [host]: a new site when [update] is false (its name is
     * [site]), or the existing one it names. Throws [ToolException] with a message for the user, also when a
     * file holds a key shape or one of the [vault]'s values ([SiteSafety], the deploy tools' guard).
     *
     * [onSite] gets the site as soon as there is, or is about to be, one on the host: what comes after may still
     * fail or be cut short, and the caller then knows what to update or remove. It gets it again with `there` false
     * when the host didn't make it, and with [PublishedSite.pending] once a deploy is up but still processing.
     */
    suspend fun publish(
        host: PublishHost,
        folder: File,
        site: String,
        update: Boolean,
        vault: Collection<String> = emptyList(),
        onSite: suspend (site: PublishedSite, there: Boolean) -> Unit = { _, _ -> },
    ): PublishedSite {
        val files = collect(folder, vault)
        return when (host) {
            PublishHost.NETLIFY -> toNetlify(files, site, update, onSite)
            PublishHost.CLOUDFLARE -> {
                if (!CloudflareDeployStatic.WORKER_NAME.matches(site)) throw ToolException("Not a valid Worker name: $site")
                val d = CloudflareDeployStatic.deploy(cloudflare, site, spa = false, folder = files) { onSite(PublishedSite(host, site, null), true) }
                d.url ?: throw ToolException(
                    "Cloudflare took the page, but the account has no workers.dev subdomain yet, so it has no public address. " +
                        "Open Workers & Pages in the Cloudflare dashboard once (it sets one up), then publish again.",
                )
                PublishedSite(host, site, d.url)
            }
            PublishHost.VERCEL -> toVercel(files, site, onSite)
        }
    }

    /**
     * Removes what [publish] made: the Netlify site, the Cloudflare Worker (only one tagged `locus-static`) or
     * the Vercel project. One that is already gone counts as removed.
     */
    suspend fun unpublish(published: PublishedSite) {
        when (published.host) {
            PublishHost.NETLIFY -> {
                if (!NetlifyApi.UUID.matches(published.site)) throw ToolException("Not a Netlify site ID: ${published.site}")
                goneIsFine { netlify.call(HttpMethod.Delete, "/sites/${published.site}") }
            }
            PublishHost.CLOUDFLARE -> {
                if (!CloudflareDeployStatic.WORKER_NAME.matches(published.site)) throw ToolException("Not a valid Worker name: ${published.site}")
                val account = cloudflare.accountId()
                val existing = cloudflare.call(HttpMethod.Get, "/accounts/$account/workers/scripts")["result"].objects()
                    .firstOrNull { it.field("id") == published.site } ?: return
                val tags = (existing["tags"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                if (CloudflareDeployStatic.TAG !in tags) {
                    throw ToolException("The Worker ${published.site} wasn't made by Locus any more, so Locus won't delete it. Remove it in the Cloudflare dashboard.")
                }
                goneIsFine { cloudflare.call(HttpMethod.Delete, "/accounts/$account/workers/scripts/${published.site}") }
            }
            PublishHost.VERCEL -> {
                if (!VERCEL_PROJECT.matches(published.site)) throw ToolException("Not a Vercel project name: ${published.site}")
                goneIsFine { vercel.call(HttpMethod.Delete, "/v9/projects/${published.site}") }
            }
        }
    }

    /** The project's production domain, preferring its `*.vercel.app` one; null while Vercel hasn't assigned one. */
    private suspend fun vercelProductionUrl(project: String): String? {
        val domains = runCatching {
            vercel.call(HttpMethod.Get, "/v9/projects/$project/domains", mapOf("production" to true)).asObj()?.get("domains").objects()
        }.getOrDefault(emptyList())
        val names = domains.mapNotNull { it.field("name") }
        return (names.firstOrNull { it.endsWith(".vercel.app") } ?: names.firstOrNull())?.let { "https://$it" }
    }

    private suspend fun goneIsFine(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: ToolException) {
            if (!e.isNotFound) throw e
        }
    }

    companion object {
        /** Netlify and Vercel have a page this small online within seconds; past half a minute it's left as not finished. */
        private const val LOOK_EVERY_MS = 2_000L
        internal const val LOOKS = 15
        private const val LOOK_MS = 10_000L

        private val VERCEL_PROJECT = Regex("^[a-z0-9][a-z0-9-]{0,99}$")
        private val random = SecureRandom()

        /**
         * A new site's name: `locus-`, the title in lowercase ASCII letters and digits (at most 30), and six
         * random characters, so it's readable, never taken by an earlier publish, and valid on all three hosts
         * (Netlify and Cloudflare: 63 characters of a-z, 0-9 and dashes; Vercel: 100).
         */
        fun newSiteName(title: String, suffix: String = randomSuffix()): String {
            val slug = title.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(30).trim('-')
            return listOf("locus", slug, suffix).filter { it.isNotEmpty() }.joinToString("-")
        }

        private fun randomSuffix(): String {
            val alphabet = "abcdefghijkmnpqrstuvwxyz23456789"
            return (1..6).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
        }

        /** Every file under [folder], through the same collector (limits and secret guard) the deploy tools use. */
        internal fun collect(folder: File, vault: Collection<String> = emptyList()): SiteFolder {
            val parent = folder.canonicalFile.parentFile ?: throw ToolException("Nothing to publish.")
            return collectSiteFiles(Workspace(parent, File(parent, ".publish-trash")), folder.name, vault = vault)
        }
    }
}

/** The host's 404, as the deploy tools' clients word it. */
private val Exception.isNotFound: Boolean get() = this is ToolException && message?.startsWith("Not found") == true

private fun JsonArray?.orEmpty(): List<kotlinx.serialization.json.JsonElement> = this ?: emptyList()
