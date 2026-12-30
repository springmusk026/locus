package dev.locus.core.data.backup

import dev.locus.core.datastore.SecretStore
import kotlinx.serialization.json.Json
import dev.locus.core.testing.TestVault
import android.app.Application
import dev.locus.core.datastore.DataStoreFiles
import dev.locus.core.data.tasks.triggers.TriggerState
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The app's own [BackupManager], over a real database, settings, vault and files ([BackupPhone]): what a backup made on
 * one phone brings to another, and that a file it can't use changes nothing (#874).
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class BackupRoundTripTest {
    @get:Rule val tmp = TemporaryFolder()

    private val idleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val idle by lazy { TestGraph(idleScope) }
    private val phones = mutableListOf<BackupPhone>()

    @After
    fun close() {
        phones.forEach { phone ->
            phone.close()
            phone.root.deleteRecursively()
        }
        idleScope.cancel()
    }

    private fun phone(disk: PhoneDisk, owner: String = "this phone") = BackupPhone(disk, idle, owner = owner).also { phones += it }

    private fun emptyDisk() = PhoneDisk(Files.createTempDirectory("locus-empty").toFile())

    /** The app closed and opened again. */
    private suspend fun BackupPhone.reopened(owner: String): BackupPhone = phone(end(), owner).also { it.start() }

    private fun noSeals(files: Map<String, String>) = files.filterKeys { !it.endsWith(".seal") }

    @Test
    fun `a backup brings every table, setting, key and file to an empty phone`(): Unit = runBlocking {
        val old = phone(UsedPhone("Ada").disk(idle, "old phone"), "old phone").also { it.start() }
        val before = old.contents()
        assertEquals(ExportedSchema.columns.keys - before.tables.keys, emptySet(), "every table is compared")
        assertEquals(emptyList(), before.tables.filterKeys { it in ExportedSchema.columns && !it.endsWith("_fts") }.filterValues { it.size < 2 }.keys.toList(), "and holds something")
        val manifest = old.backUp()
        assertEquals(listOf("database", "settings", "agent-home", "workspace", "vault"), manifest.sections.map { it.name })
        assertEquals(before, old.contents(), "a backup changes nothing on the phone it is made on")

        val new = phone(emptyDisk(), "new phone").also { it.start() }
        assertEquals(manifest, new.check(old.picked).copy(permissions = BackupPermissions()))
        new.confirm(withPermissions = true)
        assertTrue(new.contents().tables.getValue("conversations").isEmpty(), "nothing changes before the restart")
        val restored = new.reopened("new phone")
        val after = restored.contents()

        // What a restore changes on purpose, table by table: nothing waiting is run or sent again (docs/design/backup.md).
        val expected = before.tables.toMutableMap()
        expected["proposals"] = before.tables.getValue("proposals").map { it.replace("status=PENDING", "status=STALE") }
        expected["reach_me_outbox"] = emptyList()
        expected["scheduled_tasks"] = before.tables.getValue("scheduled_tasks").map { row -> STATE.replace(row) { "triggerStateJson=" } }
        val tables = after.tables + ("scheduled_tasks" to after.tables.getValue("scheduled_tasks").map { row -> STATE.replace(row) { "triggerStateJson=" } })
        for (table in expected.keys + tables.keys) assertEquals(expected[table], tables[table], table)
        val state = STATE.findAll(after.tables.getValue("scheduled_tasks").joinToString("\n")).map { it.groupValues[1] }.single { it != "NULL" }
        assertEquals("<time>", TriggerState.fromJson(state).cursor, "the trigger starts over from the restore")

        // A connector whose tools the user never approved waits for that.
        val pins = before.settings.mcpToolPins.awaiting(setOf("weather"))
        assertEquals(before.settings.copy(policySeal = "", endpointSeal = "", mcpToolPins = pins), after.settings.copy(policySeal = "", endpointSeal = ""))
        assertEquals(before.vault, after.vault)
        assertEquals(noSeals(before.agentHome), noSeals(after.agentHome))
        assertEquals(before.workspace, after.workspace)
        assertEquals(emptyMap(), after.beside, "what described the old phone's database and workspace stays there")
        assertEquals(before.scheduled, after.scheduled, "the tasks run on the new phone")
        // Sealed with the new phone's own keys: nothing is held back as changed outside Locus.
        assertEquals(emptyList(), restored.sealAlerts)
        assertNotEquals(before.settings.policySeal, after.settings.policySeal)
        assertNull(restored.manager.restoreFailure())
        assertEquals(emptyList(), restored.leftovers())
        assertEquals(after, restored.reopened("new phone").contents(), "and it stays so")
        assertEquals(emptyList(), phones.flatMap { it.escaped })
    }

    @Test
    fun `a backup without keys and workspace leaves the other phone's own, and holds none of the first one's`(): Unit = runBlocking {
        val old = phone(UsedPhone("Ada").disk(idle)).also { it.start() }
        val before = old.contents()
        val manifest = old.backUp(BackupOptions())
        assertFalse(manifest.includesVault || manifest.includesWorkspace)

        val other = phone(UsedPhone("Bob").disk(idle)).also { it.start() }
        val bobs = other.contents()
        other.check(old.picked)
        val staged = File(other.context.noBackupFilesDir, "restore")
        assertEquals(emptyList(), staged.walkTopDown().filter { f -> f.isFile && f.readBytes().decodeToString().let { "Ada-provider-key" in it || "Ada-weather-key" in it } }.toList())
        other.confirm(withPermissions = true)
        val after = other.reopened("this phone").contents()
        assertEquals(before.tables.getValue("messages"), after.tables.getValue("messages"))
        assertEquals(noSeals(before.agentHome), noSeals(after.agentHome))
        // Beside Bob's keys, only that each connector key has had its address looked up.
        assertEquals(bobs.vault + (SecretStore.CONNECTOR_ORIGINS_MIGRATED to "1"), after.vault)
        assertEquals(bobs.workspace, after.workspace)
        assertEquals(bobs.beside.filterKeys { it == "project.json" }, after.beside, "the workspace stayed, and so does what describes it")
    }

    @Test
    fun `a damaged, shortened or foreign file, or a wrong password, is refused before anything changes`(): Unit = runBlocking {
        QuickPasswords().during {
            // Over 1 MB, so there is more than one encrypted segment to damage or lose.
            val old = phone(UsedPhone("Ada", pictureBytes = 1_300_000).disk(idle)).also { it.start() }
            old.backUp()
            val good = old.picked.readBytes()
            val phone = phone(UsedPhone("Bob").disk(idle)).also { it.start() }
            val before = phone.contents()

            suspend fun refused(what: String, bytes: ByteArray, vararg errors: BackupError, password: String? = null) {
                val file = tmp.newFile().apply { writeBytes(bytes) }
                val e = assertFailsWith<BackupException>(what) { phone.check(file, password?.toCharArray() ?: BackupPhone.password()) }
                assertTrue(e.error in errors, "$what: ${e.error}")
                assertFailsWith<IllegalStateException>("$what: nothing to confirm") { phone.confirm() }
                assertEquals(before, phone.contents(), what)
                assertEquals(emptyList(), phone.leftovers(), what)
                assertFalse(phone.manager.busy(), what)
            }

            refused("wrong password", good, BackupError.WrongPassword, password = "a long backup passwore")
            refused("no password", good, BackupError.WrongPassword, password = "")
            refused("empty file", ByteArray(0), BackupError.NotABackup)
            refused("another file", ByteArray(5_000) { it.toByte() }, BackupError.NotABackup)
            refused("bytes added", good + ByteArray(100), BackupError.Damaged)
            val anywhere = arrayOf(BackupError.NotABackup, BackupError.Damaged, BackupError.WrongPassword, BackupError.NewerFormat)
            // Each part of the front of the file, then all through it.
            val places = listOf(0, 7, 9, 11, 12, 20, 60, 100, 150, 200, 250, 300, 400) + (1..12).map { good.size / 13 * it } + listOf(1 shl 20, good.size - 17, good.size - 1)
            for (at in places) refused("byte $at changed", good.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }, *anywhere)
            for (size in places.filter { it > 0 }) refused("cut to $size bytes", good.copyOf(size), *anywhere)
            // Cut where a segment ends: every byte left is authentic. The first one is shorter by what comes before it.
            refused("cut after the first segment", good.copyOf(1 shl 20), BackupError.Damaged)

            // The same phone still takes the good file, so none of this was refused for another reason.
            phone.check(tmp.newFile().apply { writeBytes(good) })
            assertEquals(before, phone.contents())
            phone.leavePreview()
        }
    }

    @Test
    fun `a phone with nowhere to put the temporary copy keeps the earlier backup`(): Unit = runBlocking {
        val phone = phone(UsedPhone("Ada").disk(idle)).also { it.start() }
        phone.picked.writeText("an earlier backup")
        // A file where the cache was: no snapshot, no archive.
        val cache = phone.context.cacheDir.also { it.deleteRecursively() }
        cache.writeText("")
        val before = phone.contents()
        assertTrue(phone.asked { backUp() }.isFailure)
        assertEquals("an earlier backup", phone.picked.readText())
        assertEquals(before, phone.contents())
        assertTrue(File(phone.context.filesDir, "datastore/${DataStoreFiles.SECRETS}").isFile)
    }

    private companion object {
        /** A trigger's state, the last-but-some column of a task's row: a JSON object without nesting, or NULL. */
        val STATE = Regex("""triggerStateJson=(\{[^}]*\}|NULL)""")
    }

    @Test
    fun `a backup without keys is made while they can't be read, says so, and keeps that out of the file`(): Unit = runBlocking {
        val vault = TestVault(open = false)
        val old = BackupPhone(UsedPhone("Ada").disk(idle), idle, vaultKey = vault).also { phones += it }
        old.start()
        val unread = old.backUp(BackupOptions())
        assertFalse(unread.keysRead)
        val json = Json.encodeToString(BackupManifest.serializer(), unread)
        assertFalse("keysRead" in json, json)
        assertEquals(unread.sections, phone(emptyDisk(), "new phone").also { it.start() }.check(old.picked).sections)

        vault.setOpen(true)
        assertTrue(old.backUp(BackupOptions()).keysRead)
    }
}
