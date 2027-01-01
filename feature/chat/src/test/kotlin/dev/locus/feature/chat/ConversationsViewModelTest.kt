package dev.locus.feature.chat

import dev.locus.core.database.ScheduledTaskEntity
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Effort
import dev.locus.core.model.ToolGroup
import dev.locus.core.model.SetupItem
import dev.locus.core.model.SshHost
import dev.locus.core.linux.LinuxStatus
import dev.locus.core.data.setup.SetupChecklist
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The home screen: chat list, search, shortcuts' counts and the composer that starts a chat. */
class ConversationsViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    /** runTest that clears the view models at the end, before Main is reset. */
    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        try {
            body()
        } finally {
            host.clear()
        }
    }

    private val other = ScriptedProvider.config.copy(id = "other", name = "Other", model = "other-model")
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config, other), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private class Fixture(val graph: TestGraph, val vm: ConversationsViewModel)

    private fun TestScope.fixture(s: AppSettings = settings): Fixture {
        val g = TestGraph(backgroundScope, s, dispatcher = StandardTestDispatcher(testScheduler))
        val vm = host.add(ConversationsViewModel(g.conversations, g.settingsRepository, g.directory, g.runner, g.library, g.tasks, g.workspaceRepository))
        backgroundScope.launch { vm.uiState.collect {} }
        backgroundScope.launch { vm.composer.collect {} }
        runCurrent()
        return Fixture(g, vm)
    }

    private suspend fun ConversationsViewModel.ready(until: (ConversationsUiState.Ready) -> Boolean = { true }) =
        uiState.first { it is ConversationsUiState.Ready && until(it) } as ConversationsUiState.Ready

    private suspend fun TestGraph.chatWith(text: String): String {
        val id = conversations.create(ScriptedProvider.config.id).id
        conversations.appendUserMessage(id, text)
        return id
    }

    @Test
    fun `with no provider the home says so`() = runTest {
        val s = fixture(AppSettings()).vm.ready()
        assertFalse(s.hasProvider)
        assertNull(s.defaultModel)
        assertTrue(s.rows.isEmpty())
    }

    @Test
    fun `with no provider the chats are still listed, and the composer sends nothing (#551)`() = runTest {
        val f = fixture(AppSettings(autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false))
        val kept = f.graph.chatWith("from before the key was removed")
        val home = f.vm.ready { it.rows.isNotEmpty() }
        assertFalse(home.hasProvider)
        assertEquals(listOf(kept), home.rows.map { it.conversation.id })

        f.vm.setPlanMode(true)
        f.vm.composer.first { it.settings.controls.planMode }
        var opened: String? = null
        f.vm.start("hello") { opened = it }
        runCurrent()
        assertNull(opened)
        assertEquals(1, f.graph.conversations.allOnce().size)
        // The draft's choices stay for when an agent or a model is picked.
        assertTrue(f.vm.composer.first().settings.controls.planMode)
    }

    @Test
    fun `Auto is switched for every chat from the mode sheet, and off brings back the reviewer as it was`() = runTest {
        val f = fixture()
        f.graph.settingsRepository.setReviewerMode(dev.locus.core.model.ReviewerMode.REVIEW_ALL_BUT_READS)
        f.vm.setAuto(true)
        assertTrue(f.vm.composer.first { it.settings.controls.auto }.settings.controls.auto)
        assertEquals(dev.locus.core.model.ReviewerMode.AUTO, f.graph.settingsRepository.current().reviewerMode)
        f.vm.setAuto(false)
        f.vm.composer.first { !it.settings.controls.auto }
        assertEquals(dev.locus.core.model.ReviewerMode.REVIEW_ALL_BUT_READS, f.graph.settingsRepository.current().reviewerMode)
    }

    @Test
    fun `lists chats with their provider and model, hiding ones left empty`() = runTest {
        val f = fixture()
        val used = f.graph.chatWith("hello")
        f.graph.conversations.create(ScriptedProvider.config.id) // opened and left
        f.graph.conversations.setModel(used, "other", "custom-model")

        val s = f.vm.ready { it.rows.singleOrNull()?.model == "custom-model" }
        val row = s.rows.single()
        assertEquals(used, row.conversation.id)
        assertEquals("Other", row.providerName)
        assertFalse(row.running)
        assertEquals("Scripted", s.defaultModel?.providerName)
        assertEquals("test-model", s.defaultModel?.model)
    }

    @Test
    fun `search shows nothing until its results arrive, then only the matches`() = runTest {
        val f = fixture()
        val lisbon = f.graph.chatWith("flights to lisbon")
        f.graph.chatWith("pasta recipe")
        f.vm.ready { it.rows.size == 2 }

        f.vm.search("lisbon")
        runCurrent()
        val pending = f.vm.ready { it.query == "lisbon" }
        assertTrue(pending.searchPending)
        assertTrue(pending.rows.isEmpty())

        advanceTimeBy(250)
        val found = f.vm.ready { it.query == "lisbon" && !it.searchPending }
        assertEquals(listOf(lisbon), found.rows.map { it.conversation.id })
        assertEquals(lisbon, found.hits.keys.single())

        f.vm.search(null)
        assertEquals(2, f.vm.ready { it.query == null }.rows.size)
    }

    @Test
    fun `Locus's own hits show while coding agents' chats are read, and a re-run keeps the whole result`() = runTest {
        val f = fixture()
        val own = f.graph.chatWith("flights to lisbon")
        val agent = f.graph.externalAgents.create("codex-acp", projectId = null, hostId = null)
        val transcript = dev.locus.core.data.acp.ExternalTranscript().user("a map of Lisbon", 1).encode()
        f.graph.database.externalAgentChatDao.setTranscript(agent, transcript, 5)
        f.vm.ready { it.rows.size == 2 }
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        f.graph.database.beforeTranscriptSearch = { gate.await() }

        f.vm.search("lisbon")
        assertEquals(listOf(own), f.vm.ready { it.query == "lisbon" && !it.searchPending }.rows.map { it.conversation.id })
        gate.complete(Unit)
        f.vm.ready { it.rows.size == 2 }

        // Another chat comes: until the search has run again, both stay.
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        val reached = kotlinx.coroutines.CompletableDeferred<Unit>()
        f.graph.database.beforeTranscriptSearch = { reached.complete(Unit); held.await() }
        val third = f.graph.chatWith("lisbon again")
        reached.await()
        runCurrent()
        assertEquals(setOf(own, agent), f.vm.ready().rows.map { it.conversation.id }.toSet())
        held.complete(Unit)
        assertEquals(setOf(own, agent, third), f.vm.ready { it.rows.size == 3 }.rows.map { it.conversation.id }.toSet())
    }

    @Test
    fun `starting from the composer applies its choices to the new chat, then resets`() = runTest {
        val f = fixture()
        f.graph.script(ScriptedProvider.text("Sure."))
        f.vm.setModel("other", " picked-model ")
        f.vm.setEffort(Effort.MAX)
        f.vm.setPlanMode(true)
        f.vm.setToolEnabled(ToolGroup.BROWSER.key, enabled = false)
        val composed = f.vm.composer.first { it.settings.controls.planMode }
        assertEquals("picked-model", composed.settings.controls.model)
        assertTrue(composed.settings.controls.modelOverridden)
        assertEquals("Other", composed.settings.provider?.name)

        var opened: String? = null
        f.vm.start("  plan my week  ") { opened = it }
        runCurrent()
        val id = f.vm.ready { r -> r.rows.any { it.conversation.id == opened } }.rows.first { it.conversation.id == opened }.conversation.id
        val chat = f.graph.conversations.get(id)!!
        assertEquals("other", chat.providerId)
        assertEquals("picked-model", chat.modelOverride)
        assertEquals(Effort.MAX, chat.effort)
        assertTrue(chat.planMode)
        assertEquals(setOf(ToolGroup.BROWSER.key), chat.disabledTools)
        assertEquals("plan my week", f.graph.conversations.history(id).first().userText)

        val reset = f.vm.composer.first { !it.settings.controls.planMode }
        assertEquals("test-model", reset.settings.controls.model)
        assertFalse(reset.settings.controls.effortOverridden)
        assertTrue(reset.settings.controls.disabledTools.isEmpty())
    }

    @Test
    fun `picking the provider's own model stores no override`() = runTest {
        val f = fixture()
        f.graph.script(ScriptedProvider.text("ok"))
        f.vm.setModel("other", "other-model")
        var opened: String? = null
        f.vm.start("hi") { opened = it }
        runCurrent()
        f.vm.ready { r -> r.rows.any { it.conversation.id == opened } }
        assertNull(f.graph.conversations.get(opened!!)!!.modelOverride)
        assertEquals("other", f.graph.conversations.get(opened!!)!!.providerId)
    }

    @Test
    fun `an empty composer starts nothing`() = runTest {
        val f = fixture()
        var opened: String? = null
        f.vm.start("   ") { opened = it }
        runCurrent()
        assertNull(opened)
        assertTrue(f.graph.database.conversationRows.isEmpty())
    }

    @Test
    fun `rename trims and caps titles and ignores blanks, pin and delete apply`() = runTest {
        val f = fixture()
        val id = f.graph.chatWith("hello")
        f.vm.rename(id, "   ")
        f.vm.rename(id, "  " + "t".repeat(200) + "  ")
        f.vm.setPinned(id, true)
        val row = f.vm.ready { it.rows.singleOrNull()?.conversation?.pinned == true }.rows.single()
        assertEquals(120, row.conversation.title.length)

        f.vm.delete(id)
        assertTrue(f.vm.ready { it.rows.isEmpty() }.rows.isEmpty())
    }

    @Test
    fun `home counts what the library and tasks hold, and only a fresh task result`() = runTest {
        val f = fixture()
        f.graph.home.saveMemory("coffee", "Flat white", "Flat white, no sugar.")
        f.graph.home.draftSkill("weekly-report", "Builds the report.", "1. Collect", emptyMap())
        val now = System.currentTimeMillis()
        fun task(id: String, enabled: Boolean, lastRunAt: Long?, summary: String?) =
            ScheduledTaskEntity(id, "Task $id", "p", 60, enabled, 0, lastRunAt, null, summary)
        f.graph.database.scheduledTaskDao.upsert(task("a", true, now - 60_000, " Inbox is empty. "))
        f.graph.database.scheduledTaskDao.upsert(task("b", false, now - 2 * 24 * 3_600_000L, "old news"))
        f.graph.library.refresh()

        // Wait for everything asserted below: a library read from before draftSkill could already show the
        // memory with no draft to review yet.
        val counts = f.vm.ready { it.counts.tasksTotal == 2 && it.counts.memories == 1 && it.counts.toReview == 1 }.counts
        assertEquals(1, counts.tasksActive)
        assertEquals(1, counts.toReview)
        assertEquals(0, counts.skills)
        assertEquals("Inbox is empty.", counts.latestResult?.summary)
        assertEquals("Task a", counts.latestResult?.title)
    }

    @Test
    fun `a task whose last run had no news doesn't replace a real result on the home card`() = runTest {
        val f = fixture()
        val now = System.currentTimeMillis()
        f.graph.database.scheduledTaskDao.upsert(ScheduledTaskEntity("real", "Real", "p", 60, true, 0, now - 120_000, null, "Rain at 3."))
        f.graph.database.scheduledTaskDao.upsert(ScheduledTaskEntity("quiet", "Quiet", "p", 60, true, 0, now - 60_000, null, "Nothing new.", lastNoNews = true))
        val counts = f.vm.ready { it.counts.tasksTotal == 2 }.counts
        assertEquals("Real", counts.latestResult?.title)
        assertEquals("Rain at 3.", counts.latestResult?.summary)
    }

    @Test
    fun `a chat that is running shows even before its first message lands`() = runTest {
        val f = fixture()
        f.graph.script(ScriptedProvider.text("hi"))
        val id = f.graph.conversations.create(ScriptedProvider.config.id).id
        // Wait for the list rather than read uiState.value: it is Ready only once the library has been read.
        // Left empty, the chat is hidden.
        assertTrue(f.vm.ready().rows.none { it.conversation.id == id })
        f.graph.runner.send(id, "hello")
        val done = f.vm.ready { r -> r.rows.any { it.conversation.id == id } && r.rows.none { it.running } }
        assertEquals(id, done.rows.single().conversation.id)
    }

    @Test
    fun `home knows when telegram remote mode is on, and until when`() = runTest {
        val f = fixture()
        backgroundScope.launch { f.vm.remoteModeUntil.collect {} }
        runCurrent()
        assertNull(f.vm.remoteModeUntil.value)

        // An hour from when it was switched on, not compared with the clock after the fact.
        val switchedOn = System.currentTimeMillis()
        f.graph.telegram.setRemoteMode(on = true, durationMs = 60 * 60_000L)
        val until = f.vm.remoteModeUntil.first { it != null }!!
        assertEquals(f.graph.settingsRepository.current().telegramRemote.until, until)
        assertTrue(until >= switchedOn + 60 * 60_000L, "$until vs $switchedOn")

        f.graph.telegram.setRemoteMode(on = false, durationMs = 0)
        assertNull(f.vm.remoteModeUntil.first { it == null })
    }

    // ---- Quick start's setup cards (docs/design/onboarding-quick-start.md)

    private fun TestScope.setupFixture(s: AppSettings): Fixture {
        val g = TestGraph(backgroundScope, s, dispatcher = StandardTestDispatcher(testScheduler))
        val checklist = SetupChecklist(g.settingsRepository, g.linux, g.library)
        val vm = host.add(ConversationsViewModel(g.conversations, g.settingsRepository, g.directory, g.runner, g.library, g.tasks, g.workspaceRepository, checklist = checklist))
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        return Fixture(g, vm)
    }

    /** Linux can't run under Robolectric (no proot), so its card never shows there: it counts as done. */
    private fun Fixture.linuxShows() = graph.linux.status.value.let { it !is LinuxStatus.Unavailable && it != LinuxStatus.Ready }

    private val quickStarted = settings.copy(onboardingDone = true, setupLater = SetupItem.entries.toSet())

    @Test
    fun `after quick start home lists every skipped step, in order`() = runTest {
        val f = setupFixture(quickStarted)
        val s = f.vm.ready { it.setup.isNotEmpty() }
        assertEquals(SetupItem.entries.filter { it != SetupItem.Linux || f.linuxShows() }, s.setup)
        assertEquals(SetupItem.Identity, s.setup.first())
    }

    @Test
    fun `someone upgrading from an older version, or who did the full setup, gets no setup cards`() = runTest {
        // An older version's settings have no setupLater; it decodes to empty.
        val f = setupFixture(settings.copy(onboardingDone = true))
        val s = f.vm.ready()
        assertTrue(s.setup.isEmpty())
        runCurrent()
        assertTrue(f.vm.ready().setup.isEmpty())
    }

    @Test
    fun `an older version's saved settings decode without setup cards`() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val old = """{"providers":[],"onboardingDone":true}"""
        assertTrue(json.decodeFromString(AppSettings.serializer(), old).setupLater.isEmpty())
    }

    @Test
    fun `a step set up elsewhere drops its card and is cleared for good`() = runTest {
        val f = setupFixture(quickStarted)
        f.vm.ready { SetupItem.Ssh in it.setup }
        // Settings → SSH machines.
        f.graph.settingsRepository.saveSshHost(SshHost("h", "box", "10.0.0.2", 22, "me", fingerprint = "SHA256:x"), password = null, privateKey = "KEY", passphrase = null)
        val s = f.vm.ready { SetupItem.Ssh !in it.setup }
        assertTrue(SetupItem.Identity in s.setup)
        // Cleared from settings, so removing the machine later doesn't bring the card back.
        f.graph.settingsRepository.current().let { assertFalse(SetupItem.Ssh in it.setupLater, it.setupLater.toString()) }
        f.graph.settingsRepository.deleteSshHost("h")
        runCurrent()
        assertFalse(SetupItem.Ssh in f.vm.ready().setup)
    }

    @Test
    fun `a connector key saved anywhere drops the connectors card`() = runTest {
        val f = setupFixture(quickStarted)
        f.vm.ready { SetupItem.Connectors in it.setup }
        f.graph.settingsRepository.setIntegrationKey(dev.locus.core.agent.integrations.Integrations.brave.secret, "BSAx9f2Kq7Lm3Np8Rt4Vw6Yz1Ab5Cd0Ef")
        f.vm.ready { SetupItem.Connectors !in it.setup }
    }

    @Test
    fun `dismissing a card shows the next one and is remembered`() = runTest {
        val f = setupFixture(quickStarted)
        f.vm.ready { it.setup.firstOrNull() == SetupItem.Identity }
        f.vm.dismissSetup(SetupItem.Identity)
        val s = f.vm.ready { SetupItem.Identity !in it.setup }
        assertTrue(s.setup.isNotEmpty())
        assertFalse(SetupItem.Identity in f.graph.settingsRepository.current().setupLater)
        // A new Home (the app reopened) reads the same.
        val again = host.add(ConversationsViewModel(f.graph.conversations, f.graph.settingsRepository, f.graph.directory, f.graph.runner, f.graph.library, f.graph.tasks, f.graph.workspaceRepository, checklist = SetupChecklist(f.graph.settingsRepository, f.graph.linux, f.graph.library)))
        backgroundScope.launch { again.uiState.collect {} }
        runCurrent()
        assertFalse(SetupItem.Identity in again.ready().setup)
    }

    @Test
    fun `with every card dismissed home has none`() = runTest {
        val f = setupFixture(quickStarted)
        f.vm.ready { it.setup.isNotEmpty() }
        SetupItem.entries.forEach { f.vm.dismissSetup(it) }
        f.vm.ready { it.setup.isEmpty() }
        assertTrue(f.graph.settingsRepository.current().setupLater.isEmpty())
    }

    // ---- The import card (docs/design/import-chats.md, #324)

    @Test
    fun `an empty home offers the import until it's dismissed, and stays dismissed`() = runTest {
        val f = setupFixture(settings.copy(onboardingDone = true))
        assertTrue(f.vm.ready().offerImport)
        f.vm.dismissImportOffer()
        f.vm.ready { !it.offerImport }
        assertTrue(f.graph.settingsRepository.current().importOfferClosed)
        // A new Home (the app reopened) reads the same.
        val again = host.add(ConversationsViewModel(f.graph.conversations, f.graph.settingsRepository, f.graph.directory, f.graph.runner, f.graph.library, f.graph.tasks, f.graph.workspaceRepository))
        backgroundScope.launch { again.uiState.collect {} }
        runCurrent()
        assertFalse(again.ready().offerImport)
    }

    @Test
    fun `importing chats takes the import card away for good, a chat of one's own hides it`() = runTest {
        val f = setupFixture(settings.copy(onboardingDone = true))
        assertTrue(f.vm.ready().offerImport)
        // A chat made in Locus: Home isn't empty any more, but the offer isn't closed.
        val own = f.graph.conversations.create(null).id
        f.graph.conversations.appendUserMessage(own, "hello")
        f.vm.ready { !it.offerImport }
        assertFalse(f.graph.settingsRepository.current().importOfferClosed)
        f.graph.conversations.delete(own)
        f.vm.ready { it.offerImport }

        val export = """[{"title":"Old chat","create_time":1700000000,"update_time":1700000060,"id":"x1","current_node":"a",""" +
            """"mapping":{"u":{"id":"u","parent":null,"message":{"id":"u","author":{"role":"user"},"content":{"content_type":"text","parts":["hi"]}}},""" +
            """"a":{"id":"a","parent":"u","message":{"id":"a","author":{"role":"assistant"},"content":{"content_type":"text","parts":["hello"]}}}}}]"""
        val file = dev.locus.core.data.chatimport.ExportFile("conversations.json", null) { export.byteInputStream() }
        val importer = dev.locus.core.data.chatimport.ChatImporter(f.graph.conversations)
        importer.import(listOf(file), importer.scan(listOf(file)).plan().ids)
        f.vm.ready { !it.offerImport }
        runCurrent()
        assertTrue(f.graph.settingsRepository.current().importOfferClosed)
        // Deleting the imported chats doesn't bring it back.
        f.graph.conversations.allOnce().forEach { f.graph.conversations.delete(it.id) }
        runCurrent()
        assertFalse(f.vm.ready().offerImport)
    }

    // ---- The backup reminder (docs/design/backup.md, #328)

    @Test
    fun `twenty chats and never a backup offer one until it's dismissed, and it stays dismissed`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val stored = dev.locus.core.testing.InMemoryDataStore(dev.locus.core.model.AutoBackupSettings())
        fun home(): ConversationsViewModel {
            val reminder = dev.locus.core.data.backup.BackupReminder(dev.locus.core.datastore.AutoBackupStore(stored))
            val vm = host.add(ConversationsViewModel(g.conversations, g.settingsRepository, g.directory, g.runner, g.library, g.tasks, g.workspaceRepository, backupReminder = reminder))
            backgroundScope.launch { vm.offerBackup.collect {} }
            return vm
        }
        val vm = home()
        repeat(BACKUP_CHATS - 1) { g.chatWith("chat $it") }
        runCurrent()
        assertFalse(vm.offerBackup.value)
        g.chatWith("one more")
        runCurrent()
        assertTrue(vm.offerBackup.value)

        vm.dismissBackupOffer()
        runCurrent()
        assertFalse(vm.offerBackup.value)
        // A new Home (the app reopened) reads the same.
        val again = home()
        runCurrent()
        assertFalse(again.offerBackup.value)

        // Automatic backups turned on instead: gone as soon as they are.
        stored.updateData { dev.locus.core.model.AutoBackupSettings() }
        runCurrent()
        assertTrue(again.offerBackup.value)
        stored.updateData { it.copy(enabled = true, folderUri = "content://tree/Backups") }
        runCurrent()
        assertFalse(again.offerBackup.value)
    }

    @Test
    fun `linux counts as done once installed or when it can't run on the phone`() {
        val s = AppSettings()
        assertTrue(SetupItem.Linux in SetupChecklist.doneItems(s, LinuxStatus.Ready, emptySet(), 0))
        assertTrue(SetupItem.Linux in SetupChecklist.doneItems(s, LinuxStatus.Unavailable("no proot"), emptySet(), 0))
        assertFalse(SetupItem.Linux in SetupChecklist.doneItems(s, LinuxStatus.NotInstalled, emptySet(), 0))
        assertFalse(SetupItem.Linux in SetupChecklist.doneItems(s, LinuxStatus.Installing("Downloading"), emptySet(), 0))
        assertTrue(SetupItem.Connectors in SetupChecklist.doneItems(s, LinuxStatus.NotInstalled, emptySet(), 1))
        assertEquals(listOf(SetupItem.Identity, SetupItem.Connectors), SetupChecklist.pendingItems(setOf(SetupItem.Connectors, SetupItem.Identity, SetupItem.Ssh), setOf(SetupItem.Ssh)))
    }

    @Test
    fun `linux installed later drops its card`() = runTest {
        val f = setupFixture(settings.copy(onboardingDone = true, setupLater = setOf(SetupItem.Linux, SetupItem.Ssh)))
        f.vm.ready { SetupItem.Ssh in it.setup }
        f.graph.linux.runOnHost { command, _ -> ProcessBuilder("/bin/sh", "-c", command) }
        f.vm.ready { it.setup == listOf(SetupItem.Ssh) }
        assertFalse(SetupItem.Linux in f.graph.settingsRepository.current().setupLater)
    }

    // ---- Home's projects shelf

    private fun project(id: String, updatedAt: Long) = dev.locus.core.model.Project(id, id, "projects/$id", updatedAt = updatedAt)
    private fun chat(id: String, projectId: String?, updatedAt: Long) =
        dev.locus.core.model.Conversation(id, id, "p", "", createdAt = updatedAt, updatedAt = updatedAt, projectId = projectId)

    @Test
    fun `home projects put a waiting approval first, then a working chat, then the most recently active`() {
        val projects = listOf(project("old", 10), project("recent", 50), project("working", 20), project("waiting", 5))
        val chats = listOf(
            chat("c1", "recent", 100), chat("c2", "working", 30), chat("c3", "waiting", 6), chat("c4", "waiting", 7),
            chat("c5", null, 999),
        )
        val shelf = homeProjects(projects, chats, running = setOf("c2", "c3"), approvals = setOf("c3"))
        assertEquals(listOf("waiting", "working", "recent", "old"), shelf.map { it.project.id })
        val waiting = shelf[0]
        assertEquals(2, waiting.chats)
        // The chat waiting for an approval counts as waiting, not also as working.
        assertEquals(1, waiting.approvals)
        assertEquals(0, waiting.running)
        assertEquals(1, shelf[1].running)
    }

    @Test
    fun `a project's last activity is its newest chat, or the project itself when newer`() {
        val shelf = homeProjects(
            listOf(project("a", 10), project("b", 500)),
            listOf(chat("c1", "a", 300), chat("c2", "a", 200), chat("c3", "b", 100)),
            running = emptySet(),
            approvals = emptySet(),
        )
        assertEquals(listOf("b" to 500L, "a" to 300L), shelf.map { it.project.id to it.lastActive })
        assertEquals(listOf(1, 2), shelf.map { it.chats })
    }

    @Test
    fun `an empty chat is listed while it holds a draft`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val drafts = dev.locus.core.data.repository.ChatDrafts(null)
        val vm = host.add(ConversationsViewModel(g.conversations, g.settingsRepository, g.directory, g.runner, g.library, g.tasks, g.workspaceRepository, drafts = drafts))
        backgroundScope.launch { vm.uiState.collect {} }
        val talked = g.chatWith("hi")
        val empty = g.conversations.create(ScriptedProvider.config.id).id
        val moved = g.conversations.create(ScriptedProvider.config.id).id
        // A draft moved to a new chat (docs/design/move-draft.md): nobody wrote in it yet, but it isn't empty.
        drafts.set(moved, "a draft moved here")
        val rows = vm.ready { r -> r.rows.any { it.conversation.id == talked } && r.rows.any { it.conversation.id == moved } }.rows.map { it.conversation.id }
        assertTrue(empty !in rows, rows.toString())
    }

    @Test
    fun `home lists projects with their chat count, leaving out empty chats`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val vm = host.add(ConversationsViewModel(g.conversations, g.settingsRepository, g.directory, g.runner, g.library, g.tasks, g.workspaceRepository, g.projects))
        backgroundScope.launch { vm.projects.collect {} }
        val garden = g.projects.create("garden-app")!!
        val portfolio = g.projects.create("Portfolio site")!!
        // A chat left empty in Portfolio site (opening it marks the project used), then, later, two
        // chats with messages in garden-app and one in no project.
        g.conversations.create(ScriptedProvider.config.id, projectId = portfolio.id)
        // That use is set a millisecond back, so the chats below are later than it even when a fast run
        // makes them all in the same millisecond.
        g.database.projectDao.get(portfolio.id)!!.let { g.database.projectDao.upsert(it.copy(updatedAt = it.updatedAt - 1)) }
        repeat(2) { g.conversations.appendUserMessage(g.conversations.create(ScriptedProvider.config.id, projectId = garden.id).id, "hi $it") }
        g.chatWith("outside")
        val shelf = vm.projects.first { list -> list.size == 2 && list.any { it.chats == 2 } }
        // garden-app was active last.
        assertEquals(listOf("garden-app" to 2, "Portfolio site" to 0), shelf.map { it.project.name to it.chats })
        assertTrue(shelf.all { it.running == 0 && it.approvals == 0 })
    }

    @Test
    fun `the chat list is read by one query while home is collected, and none once it stops (#719)`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val chat = g.chatWith("hello")
        runCurrent()
        assertEquals(0, g.database.listedCollections.get(), "nothing reads the list before home")
        val vm = host.add(ConversationsViewModel(g.conversations, g.settingsRepository, g.directory, g.runner, g.library, g.tasks, g.workspaceRepository, g.projects))
        runCurrent()
        assertEquals(0, g.database.listedCollections.get(), "nothing reads the list before home is collected")

        val home = backgroundScope.launch {
            launch { vm.uiState.collect {} }
            launch { vm.projects.collect {} }
        }
        assertEquals(listOf(chat), vm.ready { it.rows.isNotEmpty() }.rows.map { it.conversation.id })
        runCurrent()
        assertEquals(1, g.database.listedCollections.get(), "home's rows, search, files and projects share one query")

        home.cancel()
        advanceTimeBy(5_001)
        runCurrent()
        assertEquals(0, g.database.listedCollections.get(), "nobody watches the list, so nothing reads it")
    }

    @Test
    fun `a staged delete keeps the list followed after home stops, until it is undone (#719)`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val chat = g.chatWith("hello")
        runCurrent()
        val vm = host.add(ConversationsViewModel(g.conversations, g.settingsRepository, g.directory, g.runner, g.library, g.tasks, g.workspaceRepository, g.projects))
        val home = backgroundScope.launch { vm.uiState.collect {} }
        vm.ready { it.rows.isNotEmpty() }
        runCurrent()
        assertEquals(listOf(chat), vm.stageDelete(listOf(chat)))
        home.cancel()
        advanceTimeBy(5_001)
        runCurrent()
        assertEquals(1, g.database.listedCollections.get(), "a chat deleted elsewhere in the window must still be seen")

        vm.undoDelete(listOf(chat))
        runCurrent()
        assertEquals(0, g.database.listedCollections.get(), "nothing staged and no list on screen: nothing reads it")
    }
}
