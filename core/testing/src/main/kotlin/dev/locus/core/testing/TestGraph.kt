package dev.locus.core.testing

import androidx.datastore.core.DataStore
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.browser.AgentBrowser
import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.data.agent.HelperModel
import dev.locus.core.data.agent.ReviewerModel
import dev.locus.core.data.agent.SentRequests
import dev.locus.core.data.agent.SideQuestions
import dev.locus.core.data.agent.SubagentRunner
import dev.locus.core.data.agent.UserQuestions
import dev.locus.core.data.auth.ChatGptSignIn
import dev.locus.core.data.auth.ProviderAccess
import dev.locus.core.data.integrations.TelegramSetup
import dev.locus.core.data.mcp.LocalMcpServers
import dev.locus.core.data.mcp.McpClients
import dev.locus.core.data.mcp.McpPreference
import dev.locus.core.data.network.ProviderHttpClients
import dev.locus.core.data.mcp.StdioLauncher
import dev.locus.core.data.mcp.McpSignIn
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.LibraryRepository
import dev.locus.core.data.repository.ModelDirectory
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.ToolCatalog
import dev.locus.core.data.repository.UsageLog
import dev.locus.core.data.repository.WorkspaceRepository
import dev.locus.core.data.script.SandboxScriptEngine
import dev.locus.core.remote.SshService
import dev.locus.core.data.tasks.DailySlot
import dev.locus.core.data.tasks.DailySlots
import dev.locus.core.data.tasks.TaskRepository
import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.valuesOrThrow
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.model.AppSettings
import dev.locus.core.ondevice.OnDeviceEngines
import dev.locus.core.ondevice.OnDeviceModels
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestDispatcher
import java.io.File
import java.nio.file.Files
import kotlin.coroutines.ContinuationInterceptor

/**
 * The HTTP clients the app runs on, timeouts and all, for a [TestGraph] that talks to a local server
 * (core/data `WireChat`): [shared] is NetworkModule's, [providers] makes the providers' own from the graph's vault and settings.
 */
class AppHttp(val shared: HttpClient, val providers: (SecretStore, DataStore<AppSettings>) -> ProviderHttpClients)

/**
 * The app's data layer wired as Hilt wires it (see DataModule and the @Inject constructors), with the
 * platform swapped out: an in-memory database and DataStores, a [TestContext] under a temp directory,
 * and an HTTP client whose answers come from [http]. Nothing reaches the network or the device.
 *
 * [scope] stands in for the application scope: pass runTest's backgroundScope so the runner's
 * long-lived collectors end with the test. Then drive it with runCurrent() (or advanceTimeBy):
 * advanceUntilIdle() doesn't wait for work in backgroundScope.
 *
 * [dispatcher] stands in for Dispatchers.IO and Default wherever the app injects them (@IoDispatcher,
 * @DefaultDispatcher). Left null, it is the test dispatcher [scope] runs on (runTest's backgroundScope),
 * so the library, workspace and change reads behind a screen's state run in virtual time: runCurrent()
 * finishes them, and nothing the test waits on races on a real thread. Only a [scope] on a real
 * dispatcher (a plain CoroutineScope over Dispatchers.IO) gets the real IO and Default.
 *
 * The temp directory [root] defaults to is deleted when [scope] ends (runTest's backgroundScope ends with
 * the test), and at the latest when the JVM exits. A [root] passed in is the caller's to delete.
 *
 * A second graph over the same [root] and [database] stands for the app started again after its process died: what
 * was on disk and in the database is there, nothing the first graph held in memory is.
 */
class TestGraph(
    val scope: CoroutineScope,
    settings: AppSettings = AppSettings(),
    val root: File = newRoot(),
    dispatcher: CoroutineDispatcher? = scope.coroutineContext[ContinuationInterceptor] as? TestDispatcher,
    /**
     * A real HTTP engine instead of the scripted one (the benchmark harness, `:bench`, which talks to a
     * real provider and local fixture servers). With it, [http] and [requests] are unused.
     */
    realEngine: (() -> HttpClientEngine)? = null,
    /** The app's own HTTP clients ([AppHttp]) instead of ones over an engine. With them, [http] and [requests] are unused. */
    appHttp: AppHttp? = null,
    /** The database; another graph's, to start over the same storage. */
    val database: FakeDatabase = FakeDatabase(),
    /**
     * Counts this graph's writes and stops them at one ([Steps], docs/TESTING.md, "Stopped at every step"): every DAO
     * and [settingsStore] go through it. Null: nothing is counted.
     */
    private val steps: Steps? = null,
    /** The DAOs the graph runs on, when they aren't [database]'s: the real ones over a file ([RoomFile]). [database] is unused then. */
    storage: LocusDaos = database,
    /** The vault's key; open unless a test closes it. */
    vault: dev.locus.core.datastore.VaultAccess = dev.locus.core.datastore.VaultAccess.AlwaysOpen,
) {
    private val daos: LocusDaos = steps?.watch(storage) ?: storage

    init {
        if (ownedRoots.remove(root)) scope.coroutineContext[Job]?.invokeOnCompletion { root.deleteRecursively() }
    }

    /** What @IoDispatcher gives in the app. */
    val io: CoroutineDispatcher = dispatcher ?: Dispatchers.IO

    /** What @DefaultDispatcher gives in the app. */
    val compute: CoroutineDispatcher = dispatcher ?: Dispatchers.Default

    /** Answers every HTTP request; replace it to script a provider. Unscripted requests get a 404. */
    var http: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = { respond("", HttpStatusCode.NotFound) }

    /**
     * Requests made so far, oldest first. Thread-safe: the engine runs [http] outside its own lock, so
     * requests made together (every provider's model list at once) are recorded from several threads.
     */
    val requests: MutableList<HttpRequestData> = java.util.concurrent.CopyOnWriteArrayList()

    /**
     * The scripted engine answers on [dispatcher] when one is given, like everything else here. On its
     * default (a real IO thread) a reply would race the test's virtual clock: while it's in flight the
     * run pacer ([runner]) keeps the scheduler busy, so virtual time runs on and timeouts that wrap a
     * request (the safety reviewer's, an approval's) can fire before a reply that took no time at all.
     */
    private val engine: () -> HttpClientEngine = realEngine ?: {
        MockEngine(
            MockEngineConfig().apply {
                dispatcher?.let { this.dispatcher = it }
                addHandler { request -> requests += request; http(request) }
            },
        )
    }

    val httpClient = appHttp?.shared ?: HttpClient(engine()) { expectSuccess = false }

    val context = TestContext(root)
    val settingsStore = InMemoryDataStore(settings, steps, "settings")
    val secretStore = InMemoryDataStore(emptyMap<String, String>())
    val secrets = SecretStore(secretStore, vault = vault)

    val home = AgentHome(File(context.filesDir, "agent-home"))
    /** Connected folders over plain directories ([FakeFolderGrants]). */
    val folderGrants = FakeFolderGrants()
    val connectedFolders = dev.locus.core.data.folders.ConnectedFolderRepository(settingsStore, folderGrants, scope = null, io = io)
    val workspace = Workspace(File(context.filesDir, "workspace"), File(context.filesDir, "workspace-trash"), connectedFolders = connectedFolders)

    /** As DataModule provides it: connectors only ever see the `connector:` namespace. */
    val secretResolver = SecretResolver { name -> secrets.get(SecretStore.connectorSecret(name)) }

    val chatGpt = ChatGptSignIn(context, secrets, httpClient)
    /** Providers with network settings get their own client over the same scripted [http]. */
    val providerClients = appHttp?.providers?.invoke(secrets, settingsStore) ?: ProviderHttpClients.withEngine(httpClient, secrets, settingsStore, engine)
    /** Default-network switches; call `available` with a new network to end streams in flight. */
    val networkSwitches = dev.locus.core.llm.NetworkSwitches()
    /** Where failed responses' bodies go (Settings → About & privacy → Diagnostics). */
    val diagnosticsLog = dev.locus.core.datastore.DiagnosticsLog(File(context.filesDir, "diagnostics"))
    /** Rate limits, limit hits and balances for Usage & limits. */
    val providerLimits = dev.locus.core.data.usage.ProviderLimits(context, scope, providerClients, secrets)
    val access = ProviderAccess(
        secrets, chatGpt, providerClients, networkSwitches, dev.locus.core.data.diagnostics.ProviderErrorLog(diagnosticsLog), providerLimits,
        dev.locus.core.data.repository.AttachmentFiles(workspace),
    )
    val settingsRepository = SettingsRepository(settingsStore, secrets, access, chatGpt, scope, io)
    val mcpSignIn = McpSignIn(context, secrets, httpClient)
    val linux = LinuxEnvironment(context)
    /** Linux install, repair and removal; installs run inline in [scope] rather than as a WorkManager job. */
    val linuxSetup = dev.locus.core.data.linux.LinuxSetup(dev.locus.core.data.linux.EnvironmentLinuxOps(linux), scope, background = null)

    /** Starts local MCP servers; Linux isn't installed in tests, so replace it to run a fake one. */
    var stdioLauncher: StdioLauncher = StdioLauncher { linux.startPiped(it.command, it.env); error("unreachable") }
    val localMcp = LocalMcpServers({ stdioLauncher.launch(it) }, secretResolver, scope, linux.redactor)
    /** Which address each connector key was saved for, in the vault. */
    val keyOrigins = dev.locus.core.data.mcp.ConnectorKeyOrigins(secrets, home, io)
    /** The approved MCP tool definitions, in [settingsStore]. */
    val mcpPins = dev.locus.core.data.mcp.McpToolPinStore(settingsStore, daos.conversationDao)
    /** Pictures MCP servers returned, kept per chat and swept after deletes, in [context]'s files. */
    val connectorImages = dev.locus.core.data.mcp.ConnectorImages(
        File(context.filesDir, dev.locus.core.data.mcp.ConnectorImages.DIR),
        dev.locus.core.data.mcp.KeptPictureRows.of(daos.conversationDao, daos.messageDao),
    )

    /** Files and links MCP servers return, saved in [workspace]'s `inbox/connectors/`. */
    val mcpFiles = dev.locus.core.data.mcp.McpFiles(workspace)

    /** Reads MCP pictures' sizes and prepares them; nothing decodes on the JVM, so tests that need it set their own. */
    var pictureDecoder: dev.locus.core.data.mcp.PictureDecoder = dev.locus.core.data.mcp.PictureDecoder.NONE
    private val currentDecoder = object : dev.locus.core.data.mcp.PictureDecoder {
        override fun size(bytes: ByteArray) = pictureDecoder.size(bytes)
        override fun prepare(bytes: ByteArray, mimeType: String) = pictureDecoder.prepare(bytes, mimeType)
    }
    val mcp = McpClients(
        home, secretResolver, mcpSignIn, localMcp, okhttp3.OkHttpClient(), keyOrigins, mcpPins,
        dev.locus.core.data.mcp.McpPictures(
            currentDecoder,
            connectorImages,
            mcpFiles,
        ),
    )
    val mcpPreference = McpPreference(home, secrets, settingsStore, mcp)
    val projects = dev.locus.core.data.repository.ProjectRepository(daos.projectDao, daos.conversationDao, home, settingsRepository, workspace, io)
    /**
     * Whether a chat starting on a model is chat only. Null (the default): the app's own rule, from what
     * [directory] knows of the model. Tests set their own to start chats on a model that can't use tools.
     */
    var chatOnlyRule: dev.locus.core.data.repository.ChatOnlyRule? = null
    /** The window a new chat's prompt is sized for. Null (the default): the app's own rule, from what [directory] knows. */
    var chatWindowRule: dev.locus.core.data.repository.ChatWindowRule? = null
    /** What browser steps' pages looked like (docs/design/browser.md, "The page as it was"), shared by the browser and the chats. */
    val browserPages = dev.locus.core.browser.BrowserPages(context)
    /** The agent's follow-ups (docs/design/scheduled-runs.md), kept in memory, with the runs they ask for recorded. */
    val followUpWork = FakeFollowUpWork()
    var followUpClock: () -> Long = System::currentTimeMillis
    val followUps = dev.locus.core.data.tasks.FollowUpPlans(null, followUpWork, { followUpClock() }, { java.time.ZoneOffset.UTC })
    val conversations = ConversationRepository(
        daos.conversationDao, daos.messageDao, daos.auditDao, settingsRepository, home, mcpPreference, projects,
        // Read at each use: the directory is made below, and tests may swap the rule.
        chatOnlyRule = { p, m -> (chatOnlyRule ?: dev.locus.core.data.repository.ModelChatOnlyRule(settingsRepository, directory)).startsChatOnly(p, m) },
        browserPages = browserPages,
        externalChats = daos.externalAgentChatDao,
        windowRule = { p, m -> (chatWindowRule ?: dev.locus.core.data.repository.ModelChatWindowRule(settingsRepository, directory)).contextWindow(p, m) },
        connectorImages = connectorImages,
        replyPictures = dev.locus.core.data.mcp.ReplyPictureStore(currentDecoder, connectorImages),
        followUps = followUps,
    )
    val library = LibraryRepository(home, secrets, mcp, mcpSignIn, linux, httpClient, secretResolver, context, io, daos.conversationDao, daos.projectDao, keyOrigins, scope)
    val ssh = SshService(dev.locus.core.data.repository.SavedSshMachines(settingsRepository))
    /** Saved site logins, in the vault (docs/design/browser.md, "Saved logins"). */
    val siteLogins = dev.locus.core.data.logins.SiteLoginStore(secrets)
    val browser = AgentBrowser(context, workspace, siteLogins, browserPages)
    /** The network model downloads use: offline, so no test reaches Hugging Face. */
    val modelNetwork: dev.locus.core.ondevice.gguf.ModelNetwork = object : dev.locus.core.ondevice.gguf.ModelNetwork {
        override suspend fun <T> get(url: io.ktor.http.Url, headers: Map<String, String>, block: suspend (dev.locus.core.ondevice.gguf.ModelNetwork.Response) -> T): T =
            throw java.net.UnknownHostException(url.host)
        override suspend fun refusal(url: io.ktor.http.Url): String? = null
    }
    val onDeviceModels = OnDeviceModels(context, modelNetwork)
    /** The phone's heat, battery and network; set it to drive Battery & heat decisions. */
    val conditions = dev.locus.core.llm.FixedDeviceConditions()
    val ggufModels = dev.locus.core.ondevice.gguf.GgufModels(context, onDeviceModels)
    /** The on-device crash guard: a fake exit history that never names a cause; tests set its files directly. */
    val crashGuard = dev.locus.core.ondevice.NativeCrashGuard(java.io.File(context.filesDir, "ondevice-guard"), { _, _ -> dev.locus.core.ondevice.ExitCause.UNKNOWN }, { 1 })
    val onDevice = OnDeviceEngines(context, onDeviceModels, conditions, ggufModels, crashGuard, dev.locus.core.data.repository.AttachmentFiles(workspace))
    val usage = UsageLog(daos.usageEventDao)
    val helper = HelperModel(access, settingsRepository, usage, daos.conversationDao, daos.projectDao)
    val reviewer = ReviewerModel(access, helper, usage, secrets)
    /** Library → Memory → Tidy up (docs/design/memory-approval.md). */
    val memoryTidy = dev.locus.core.data.repository.MemoryTidyRepository(home, helper, settingsRepository, access, daos.projectDao, library, io)
    /** Library → Memory → Suggest memories from imported chats (docs/design/import-chats.md). */
    val memorySuggest by lazy { dev.locus.core.data.repository.MemorySuggestRepository(home, helper, settingsRepository, conversations, memoryTidy, io) }
    /** WorkManager for tasks, in memory. */
    val taskWork = FakeTaskWork()

    /** The reach-me outbox's worker, recorded instead of scheduled. */
    val outboxWork = FakeOutboxWork()

    /** Whether the outbox finds the phone online (a Retry sends now) or not (it waits for the network). */
    @Volatile var online: Boolean = true

    /** The reach-me outbox's clock; tests move it to make a queued result due. */
    @Volatile var outboxClock: () -> Long = System::currentTimeMillis

    /** Results a reach-me channel didn't take, sent again (docs/design/reach-me-channels.md, "Outbox"), over [http]. */
    val outbox = dev.locus.core.data.outbox.ReachMeOutbox(
        daos.reachMeOutboxDao, daos.scheduledTaskDao, httpClient, secretResolver, secrets::valuesOrThrow, outboxWork,
        clock = { outboxClock() }, online = { online },
    )
    val tasks = TaskRepository(
        daos.scheduledTaskDao, daos.triggerEventDao, taskWork, secrets,
        // The time of day the fake was asked for, as the real one records it.
        DailySlots { id -> taskWork.timesOfDay[id]?.let { DailySlot(it, null) } },
        dev.locus.core.data.tasks.TaskResultNotices { taskWork.resultsSeen += it },
        outbox,
    )

    /** remind_me's alarms and notifications, recorded instead of set (docs/design/phone-integrations.md). */
    val reminderAlarms = FakeReminderAlarms()
    val reminderNotifier = FakeReminderNotifier()
    val reminders = dev.locus.core.data.device.Reminders(settingsRepository, reminderAlarms, reminderNotifier)
    val workspaceRepository = WorkspaceRepository(context, workspace, io)
    val fileReads = dev.locus.core.agent.tools.FileReads()
    val changes = dev.locus.core.data.repository.ChangeRepository(daos.fileChangeDao, workspace, fileReads, io)
    val telegram = TelegramSetup(httpClient, secrets, settingsRepository)
    val reachMe = dev.locus.core.data.integrations.ReachMeSetup(httpClient, secrets)
    val email = dev.locus.core.data.integrations.EmailSetup(httpClient, secrets)
    val deferred = dev.locus.core.data.agent.DeferredWork(scope, conditions, settingsRepository)
    val directory = ModelDirectory(settingsRepository, httpClient, context, scope, deferred, onDeviceModels, ggufModels, daos.conversationDao, daos.projectDao)

    /** Remote execution for projects linked to an SSH machine (docs/design/remote-execution.md). */
    val remote = dev.locus.core.data.remote.RemoteExecution(settingsRepository, ssh, workspace, changes, secrets, context)

    private lateinit var subagentRunner: SubagentRunner
    val questions = UserQuestions { subagentRunner }
    val tools = ToolCatalog(
        workspace, httpClient, browser, linux, home, secretResolver, mcp, ssh, settingsRepository, context,
        SandboxScriptEngine(context), conversations, { subagentRunner }, questions, fileReads, changes, secrets, remote,
        followUps = followUps,
    )
    val subagents = SubagentRunner(scope, access, conversations, settingsRepository, tools, helper, home, workspace, usage, directory).also { subagentRunner = it }

    val sentRequests = SentRequests(secrets, conversations, settingsRepository, directory)

    val receipts = dev.locus.core.data.repository.TaskReceiptRepository(
        daos.taskRunDao, daos.receiptDao, conversations, changes, settingsRepository, directory, io, projects,
    )

    /** The clock proposals are stamped and expired by; tests move it to make one expire. */
    var proposalClock: Long = 1_000_000L

    /** Needs you's proposals (docs/design/needs-you.md), on [proposalClock]. */
    val proposals = dev.locus.core.data.needsyou.ProposalRepository(daos.proposalDao, { proposalClock }, { java.util.UUID.randomUUID().toString() })

    /**
     * Created on first use: its init starts recovery and helper tracking in [scope].
     *
     * While a run (or a scheduled run) is going, a pacer wakes every 66 ms in [scope], as the runner's stream ticker once did for the
     * whole turn. With a test dispatcher, virtual time then moves in small steps while a run waits on work on a
     * real thread (the file tools' IO), instead of jumping straight to the next far timeout (a scheduled run's
     * limit, a parked approval's expiry) and firing it before that work is back.
     */
    val runner: AgentRunner by lazy(::newRunner)

    /** The runner a new process would have over what's stored: starting it again runs its startup recovery again. */
    fun newRunner(): AgentRunner =
        AgentRunner(context, scope, access, conversations, settingsRepository, tools, library, onDevice, helper, reviewer, subagents, sentRequests, questions, usage, directory, receipts, projects, deferred, changes, proposals)
            .also { r ->
                steps?.let { countFileWrites(r, it) }
                scope.launch { paceWhileRunning(r) }
            }

    /**
     * The runner saves queued messages and half-written replies on threads of their own; here each save is a step instead,
     * made on the caller's thread. By reflection: the fields are private, and the app has no use for a way in.
     */
    private fun countFileWrites(runner: AgentRunner, steps: Steps) {
        for ((field, name) in mapOf("queue" to "queued messages file", "halves" to "half reply file")) {
            val store = AgentRunner::class.java.getDeclaredField(field).apply { isAccessible = true }.get(runner)
            val writer: (Runnable) -> Unit = { save -> steps.background(name) { save.run() } }
            store.javaClass.getDeclaredField("writer").apply { isAccessible = true }.set(store, writer)
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun paceWhileRunning(runner: AgentRunner) =
        runner.states.map { all -> all.values.any { it.running || it.scheduled } }.distinctUntilChanged().collectLatest { running ->
            while (running) delay(PACE_MS)
        }

    /** Coding agents' turns and their reported cost (docs/design/external-agents.md, "After a turn"). */
    val agentTurns = dev.locus.core.data.acp.AgentTurns(daos.taskRunDao)

    /** The full text of agent-chat items shortened for storage, under [root]. */
    val fullTexts = dev.locus.core.data.acp.ExternalFullTexts(File(root, "agent-full-texts"), io)

    /** The coding agents' running turns, as [externalAgents] reports them. */
    val externalRuns = dev.locus.core.data.agent.ExternalRuns(context)

    /** External coding agents (docs/design/external-agents.md); nothing runs until a chat opens. */
    val externalAgents: dev.locus.core.data.acp.ExternalAgents by lazy {
        val runs = externalRuns
        dev.locus.core.data.acp.ExternalAgents(
            linux, ssh, settingsRepository, projects, daos.conversationDao, daos.externalAgentChatDao, workspace, changes, runs,
            dev.locus.core.data.acp.AgentSignIns(linux, runs, scope), dev.locus.core.data.acp.AgentQuotas(linux, context, scope), scope, conversations,
            dev.locus.core.data.acp.ExternalQueueStore(File(root, "external-queue"), io),
            dev.locus.core.data.acp.AgentChatTitles(daos.conversationDao, settingsRepository, helper), agentTurns,
            fullTexts, networkSwitches, dev.locus.core.data.acp.KeptStore(File(root, "kept-agents"), io),
            dev.locus.core.data.acp.MachineAgents(ssh, settingsRepository, runs, scope),
            dev.locus.core.data.acp.AgentBriefs(settingsRepository, projects, secrets),
            dev.locus.core.data.acp.AgentAuto(settingsRepository, reviewer, helper, directory, secrets),
        )
    }

    /** What [temporaryChats] deletes with, set before its first use; null: [chatDeleter] with none of the test's own stores. */
    var temporaryChatDeleter: dev.locus.core.data.repository.ChatDeleter? = null

    /** Deletes temporary chats when they're left (docs/design/temporary-chats.md). */
    val temporaryChats: dev.locus.core.data.repository.TemporaryChats by lazy {
        dev.locus.core.data.repository.TemporaryChats(
            daos.conversationDao, daos.messageDao, conversations, runner, scope, temporaryChatDeleter ?: chatDeleter(),
        )
    }

    /**
     * Deletes chats with everything kept beside them, its notes in [context]'s no-backup folder as in the app; a note's
     * file is a step. [drafts], [quotes], [appLock] and [shareCopies] are the test's own.
     */
    fun chatDeleter(
        drafts: dev.locus.core.data.repository.ChatDrafts? = null,
        quotes: dev.locus.core.data.repository.QuoteDrafts? = null,
        appLock: dev.locus.core.data.lock.AppLock? = null,
        shareCopies: dev.locus.core.data.export.ShareCopies? = null,
        notices: dev.locus.core.data.attention.ChatNotices? = null,
        changes: dev.locus.core.data.repository.ChangeRepository = this.changes,
        external: dev.locus.core.data.acp.ExternalAgents? = null,
    ) = dev.locus.core.data.repository.ChatDeleter(
        conversations, runner, browser = null, drafts, external, appLock, shareCopies, quotes, deleteNotes, notices, changes, workspace, io,
    )

    /** The chat deletes under way, on the disk. */
    val deleteNotes = dev.locus.core.data.repository.ChatDeleteNotes(
        File(context.noBackupFilesDir, dev.locus.core.data.repository.ChatDeleteNotes.DIR), io,
        change = { write -> if (steps == null) write() else steps.file("delete note", write) },
    )

    /** Without its time limit: on virtual time a request in flight would hit it at once. */
    val sideQuestions: SideQuestions by lazy { SideQuestions(scope, access, conversations, settingsRepository, tools, usage, runner, directory).also { it.timeoutMs = null } }

    /** The update check's Android side, WorkManager and cache, in memory (docs/design/updates.md). */
    val updatePlatform = FakeUpdatePlatform(File(root, "updates"))
    val updateWork = FakeUpdateWork()
    val updateCache = InMemoryUpdateCache()

    /** A GitHub release build of 0.1.4 (APK code 53) unless [build] says otherwise; GitHub answers through [http]. */
    fun updates(build: dev.locus.core.data.updates.UpdateBuild = FakeUpdatePlatform.RELEASE_BUILD, now: () -> Long = System::currentTimeMillis) =
        dev.locus.core.data.updates.Updates(
            settingsRepository, dev.locus.core.data.updates.ReleaseSource(httpClient, now), updateCache, updateWork, updatePlatform, build, scope, io, "dev.locus", now,
        )

    /**
     * The store-update coordinator as the Play build makes it when the store installed Locus ([store]
     * given), or as every other build does (null). Nothing runs while [busy] is false.
     */
    fun storeUpdates(store: dev.locus.core.data.updates.StoreUpdates? = null, busy: kotlinx.coroutines.flow.MutableStateFlow<Boolean> = kotlinx.coroutines.flow.MutableStateFlow(false)) =
        dev.locus.core.data.updates.StoreUpdateCoordinator(store, { busy.value }, busy, { true }, updateCache, scope)

    /**
     * Imports one read-only chat through the real importer, from a minimal export of [source]
     * (docs/design/import-chats.md): [turns] alternate user and assistant, starting with the user.
     * Returns its Locus id.
     */
    suspend fun importChat(
        source: dev.locus.core.model.ChatImportSource,
        sourceId: String,
        title: String,
        turns: List<String>,
        createdAt: Long = 1_700_000_000_000L,
        updatedAt: Long = createdAt,
    ): String {
        fun str(s: String) = kotlinx.serialization.json.JsonPrimitive(s).toString()
        fun iso(t: Long) = str(java.time.Instant.ofEpochMilli(t).toString())
        val json = when (source) {
            dev.locus.core.model.ChatImportSource.CLAUDE -> {
                val messages = turns.mapIndexed { i, text ->
                    """{"uuid":"$sourceId-m$i","sender":"${if (i % 2 == 0) "human" else "assistant"}","text":${str(text)},"created_at":${iso(createdAt + i)}}"""
                }
                """[{"uuid":"$sourceId","name":${str(title)},"created_at":${iso(createdAt)},"updated_at":${iso(updatedAt)},"chat_messages":[${messages.joinToString(",")}]}]"""
            }
            dev.locus.core.model.ChatImportSource.CHATGPT -> {
                val nodes = turns.mapIndexed { i, text ->
                    val parent = if (i == 0) "null" else "\"n${i - 1}\""
                    val children = if (i == turns.lastIndex) "[]" else "[\"n${i + 1}\"]"
                    """"n$i":{"id":"n$i","parent":$parent,"children":$children,"message":{"id":"n$i","author":{"role":"${if (i % 2 == 0) "user" else "assistant"}"},""" +
                        """"create_time":${(createdAt + i) / 1000.0},"content":{"content_type":"text","parts":[${str(text)}]}}}"""
                }
                """[{"id":"$sourceId","title":${str(title)},"create_time":${createdAt / 1000.0},"update_time":${updatedAt / 1000.0},""" +
                    """"current_node":"n${turns.lastIndex}","mapping":{${nodes.joinToString(",")}}}]"""
            }
        }
        val bytes = json.toByteArray()
        val file = dev.locus.core.data.chatimport.ExportFile("conversations.json", bytes.size.toLong()) { bytes.inputStream() }
        val importer = dev.locus.core.data.chatimport.ChatImporter(conversations)
        val plan = importer.scan(listOf(file)).plan()
        importer.import(listOf(file), plan.ids)
        return dev.locus.core.model.ImportedChats.chatId(source, sourceId)
    }

    private companion object {
        /** Temp directories [newRoot] made that no graph has taken over yet, and that the exit hook must still delete. */
        val ownedRoots: MutableSet<File> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        val created: MutableSet<File> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        init {
            Runtime.getRuntime().addShutdownHook(Thread { created.forEach { it.deleteRecursively() } })
        }

        fun newRoot(): File = Files.createTempDirectory("locus-test").toFile().also { ownedRoots += it; created += it }

        /** The runner's stream interval (StreamCoalescer.DEFAULT_INTERVAL_MS). */
        const val PACE_MS = 66L
    }
}
