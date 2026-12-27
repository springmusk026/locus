package dev.locus.core.data.publish

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.integrations.PendingDeploy
import dev.locus.core.agent.integrations.PublishHost
import dev.locus.core.agent.integrations.PublishedSite
import dev.locus.core.agent.integrations.SitePublisher
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.valuesToSend
import dev.locus.core.datastore.SecretStore
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One page the user published (docs/design/publish.md). [source] says what it was made from
 * (`chat:<id>` or `artifact:<chat id>:<content key>`), so publishing the same thing again offers to
 * update it. [host] is a [PublishHost.id]; [site] what an update or unpublish names. [unfinished]: the site is made but
 * the publish didn't end (yet, or it failed or Locus was stopped), so the page may or may not be online.
 */
@Serializable
data class PublishedPage(
    val id: String,
    val host: String,
    val site: String,
    val url: String?,
    val title: String,
    val kind: Kind,
    val source: String,
    val publishedAt: Long,
    val updatedAt: Long = publishedAt,
    val unfinished: Boolean = false,
    /** The deploy its host was still processing when Locus last looked ([PublishedSite.pending]); null when there's none. */
    val pending: String? = null,
) {
    @Serializable
    enum class Kind { CHAT, ARTIFACT }

    val publishHost: PublishHost? get() = PublishHost.byId(host)
}

/**
 * The published pages, newest first, in a small JSON file of their own (`files/published-pages.json`)
 * rather than Room or the settings: a list of links, no schema to migrate. A file that can't be read
 * counts as empty; it holds no secrets (addresses and titles only).
 */
class PublishedPagesFile(private val file: File, private val clock: () -> Long = System::currentTimeMillis) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mutex = Mutex()
    private val state = MutableStateFlow(read())

    val pages: StateFlow<List<PublishedPage>> = state.asStateFlow()

    /** Adds [site], just made for a page whose publish goes on, as [PublishedPage.unfinished]; [record] with it finishes it. */
    suspend fun start(site: PublishedSite, title: String, kind: PublishedPage.Kind, source: String): PublishedPage = mutex.withLock {
        val page = PublishedPage(UUID.randomUUID().toString(), site.host.id, site.site, site.url, title.take(MAX_TITLE), kind, source, clock(), unfinished = true)
        write(listOf(page) + state.value)
        page
    }

    /** Adds [site] as a new page, or (with [existing]) records the update of that page. */
    suspend fun record(site: PublishedSite, title: String, kind: PublishedPage.Kind, source: String, existing: PublishedPage? = null): PublishedPage =
        mutex.withLock {
            val now = clock()
            val page = existing?.copy(url = site.url ?: existing.url, title = title.take(MAX_TITLE), updatedAt = now, unfinished = site.pending != null, pending = site.pending)
                ?: PublishedPage(
                    UUID.randomUUID().toString(), site.host.id, site.site, site.url, title.take(MAX_TITLE), kind, source, now,
                    unfinished = site.pending != null, pending = site.pending,
                )
            write(listOf(page) + state.value.filterNot { it.id == page.id })
            page
        }

    /** [page]'s host has [deploy] and still processes it: unfinished, and known by it when Locus is ended before it's done. */
    suspend fun processing(page: PublishedPage, deploy: String) = put(page.copy(unfinished = true, pending = deploy))

    /** Writes [page] over the one listed with its id; nothing when it was removed meanwhile. */
    suspend fun put(page: PublishedPage) = mutex.withLock { write(state.value.map { if (it.id == page.id) page else it }) }

    /** [page]'s pending deploy ended: it's [online], or its publish is left unfinished. Nothing when it was published again meanwhile. */
    suspend fun ended(page: PublishedPage, online: Boolean) = mutex.withLock {
        write(state.value.map { if (it.id == page.id && it.pending == page.pending) it.copy(unfinished = !online, pending = null) else it })
    }

    suspend fun remove(id: String) = mutex.withLock { write(state.value.filterNot { it.id == id }) }

    private fun read(): List<PublishedPage> =
        runCatching { if (file.exists()) json.decodeFromString(LIST, file.readText()) else emptyList() }.getOrDefault(emptyList())

    private fun write(pages: List<PublishedPage>) {
        val kept = pages.sortedByDescending { it.updatedAt }.take(MAX_PAGES)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(json.encodeToString(LIST, kept))
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
        }
        state.value = kept
    }

    private companion object {
        const val MAX_PAGES = 200
        const val MAX_TITLE = 200
        val LIST = ListSerializer(PublishedPage.serializer())
    }
}

/**
 * Publish to your own host: which deploy integrations are set up, the vault values to keep out of a
 * page, a fresh folder to build a page in, the deploy itself ([SitePublisher], the same code the
 * deploy tools run) and the list of published pages. No Locus server is involved.
 */
@Singleton
class PublishService(
    private val publisher: SitePublisher,
    private val store: PublishedPagesFile,
    private val workRoot: File,
    private val keyNames: Flow<Set<String>>,
    /** The vault's values. Throws [dev.locus.core.data.repository.KeysClosedException] when they can't be read: then no page is built or published. */
    private val vault: suspend () -> Collection<String>,
    /** Where a deploy runs, so one that started ends and is recorded when the user leaves Locus. */
    private val scope: CoroutineScope,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        http: HttpClient,
        resolver: SecretResolver,
        secrets: SecretStore,
        settings: SettingsRepository,
        @ApplicationScope scope: CoroutineScope,
    ) : this(
        SitePublisher(http, resolver),
        PublishedPagesFile(File(context.filesDir, "published-pages.json")),
        File(context.cacheDir, "publish"),
        settings.integrationKeys,
        secrets::valuesToSend,
        scope,
    )

    /** The deploy integrations with a key saved, in a fixed order. */
    val hosts: Flow<List<PublishHost>> = keyNames.map { keys -> PublishHost.entries.filter { it.integration.secret in keys } }

    val pages: StateFlow<List<PublishedPage>> = store.pages

    suspend fun vaultValues(): Collection<String> = vault()

    /** An empty folder for one page's files; earlier ones (over an hour old) are cleared first. */
    suspend fun newSiteFolder(): File = withContext(Dispatchers.IO) {
        val cutoff = System.currentTimeMillis() - 60 * 60 * 1000L
        workRoot.listFiles().orEmpty().filter { it.lastModified() < cutoff }.forEach { it.deleteRecursively() }
        File(File(workRoot, UUID.randomUUID().toString()), "site").apply { mkdirs() }
    }

    /**
     * Deploys [folder] to [host] (a new site named from [title]) or, with [existing], to that page's site,
     * and records it. Throws [dev.locus.core.agent.ToolException] with a message for the user.
     *
     * It runs to its end when the caller is cancelled. A new site is in [pages] from the moment it's made, as
     * [PublishedPage.unfinished] until the publish is done, so whatever comes between, the user can finish or unpublish it.
     * One its host is still processing is given back unfinished too, until [checkPending] finds it online.
     */
    suspend fun publish(host: PublishHost, folder: File, title: String, kind: PublishedPage.Kind, source: String, existing: PublishedPage?): PublishedPage =
        scope.async {
            // As it's listed now: what [checkPending] found since the sheet opened counts.
            val before = existing?.takeIf { it.host == host.id }?.let { old -> store.pages.value.firstOrNull { it.id == old.id } ?: old }
            var page = before
            try {
                val site = withContext(Dispatchers.IO) {
                    publisher.publish(host, folder, page?.site ?: SitePublisher.newSiteName(title), update = page != null, vault = vault()) { made, there ->
                        val listed = page
                        val deploy = made.pending
                        when {
                            listed == null -> if (there) page = store.start(made, title, kind, source)
                            // There's nothing on the host to finish or remove.
                            !there -> if (before == null) store.remove(listed.id)
                            deploy != null -> store.processing(listed, deploy)
                        }
                    }
                }
                store.record(site, title, kind, source, page)
            } catch (e: ToolException) {
                // Also when the host gave up on the deploy while it was watched: the page is as it was before it.
                page?.let { store.put(it) }
                throw e
            }
        }.await()

    /** Looks again at the pages whose host was still processing them: one that's online is finished. */
    suspend fun checkPending() = store.pages.value.filter { it.pending != null }.forEach { page ->
        val host = page.publishHost ?: return@forEach
        val now = withContext(Dispatchers.IO) { publisher.pendingDeploy(PublishedSite(host, page.site, page.url, page.pending)) }
        if (now != PendingDeploy.PROCESSING) store.ended(page, online = now == PendingDeploy.ONLINE)
    }

    /** Removes the page from its host, then from the list. */
    suspend fun unpublish(page: PublishedPage) {
        val host = page.publishHost ?: return store.remove(page.id)
        withContext(Dispatchers.IO) { publisher.unpublish(PublishedSite(host, page.site, page.url)) }
        store.remove(page.id)
    }

    /** Forgets a page without touching the host (for one the user removed on the provider's site). */
    suspend fun forget(page: PublishedPage) = store.remove(page.id)
}
