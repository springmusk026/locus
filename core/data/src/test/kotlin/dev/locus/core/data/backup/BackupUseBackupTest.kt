package dev.locus.core.data.backup

import dev.locus.core.datastore.resealSettingsFile
import dev.locus.core.model.AppSettings
import dev.locus.core.model.BackupRules
import dev.locus.core.model.BackupUse
import dev.locus.core.model.IntegrityKey
import dev.locus.core.model.ModelRef
import dev.locus.core.model.ProjectPolicy
import dev.locus.core.model.ToolPolicy
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Projects' and chats' backup choices (#850) are in the settings file, which every backup carries: a restore, sealed
 * again with this phone's key, keeps them, so a project or chat restored with its id keeps its choice.
 */
class BackupUseBackupTest {
    @get:Rule val tmp = TemporaryFolder()

    private val password = "correct horse battery staple".toCharArray()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** The phone's sealing key, as the Keystore's would be. */
    private class Key : IntegrityKey {
        override fun mac(data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(ByteArray(32) { 7 }, "HmacSHA256")) }.doFinal(data)
        override fun createdThisRun() = false
    }

    private class Phone(val root: File) {
        val db = File(root, "databases/locus.db")
        val settings = File(root, "files/datastore/settings.json")
        val agentHome = File(root, "files/agent-home")
        val workspace = File(root, "files/workspace")
        val vault = File(root, "files/datastore/secrets.enc")
        val restore = PendingRestore(File(root, "no_backup/restore"), db, settings, agentHome, workspace, vault)
    }

    private fun phone(name: String, settings: AppSettings): Phone {
        val p = Phone(tmp.newFolder(name))
        val bytes = ByteArray(4096)
        "SQLite format 3\u0000".encodeToByteArray().copyInto(bytes)
        bytes[63] = 15
        p.db.parentFile.mkdirs()
        p.db.writeBytes(bytes)
        p.settings.parentFile.mkdirs()
        p.settings.writeText(json.encodeToString(AppSettings.serializer(), settings))
        File(p.agentHome, "memory").mkdirs()
        return p
    }

    @Test
    fun `the choices survive a backup and a restore, sealed again on this phone`() = runBlocking {
        val chosen = AppSettings(
            fallbackModels = listOf(ModelRef("o", "gpt-x")),
            projectBackupUse = BackupRules.with(mapOf("garden" to BackupUse.NONE), "taxes", BackupUse.SAME_PROVIDER),
            chatBackupUse = mapOf("chat-1" to BackupUse.NONE),
            // A sealed field beside them, so the restore really seals.
            projectPolicies = mapOf("garden" to ProjectPolicy(toolPolicies = mapOf("run_command" to ToolPolicy.DENY))),
        )
        val source = phone("source", chosen)
        val snapshot = File(tmp.newFolder(), "locus.db").also { source.db.copyTo(it) }
        val plan = BackupArchive.plan(BackupSources(snapshot, source.settings, source.agentHome, source.workspace, null))
        val out = ByteArrayOutputStream()
        val manifest = BackupManifest(appVersion = "0.2.0", appVersionCode = 2, schemaVersion = 15, createdAt = 1, sections = plan.sections, contentVersion = BackupArchive.CONTENT_VERSION)
        BackupCrypto.encrypt(out, password, iterations = 10_000).use { BackupArchive.write(it, plan, manifest) }
        val target = phone("target", AppSettings())

        val opened = BackupCrypto.open(ByteArrayInputStream(out.toByteArray()))
        BackupArchive.extract(BackupCrypto.decrypt(opened, BackupCrypto.unlock(opened, password)), target.restore.staged, maxSchema = 15, checkDatabase = NO_DATABASE_CHECK)
        // What BackupManager does before the swap: the restored settings are sealed with this phone's key.
        resealSettingsFile(File(target.restore.staged, BackupArchive.SETTINGS_ENTRY), Key())
        target.restore.markReady()
        assertTrue(target.restore.apply())

        val restored = json.decodeFromString(AppSettings.serializer(), target.settings.readText())
        assertEquals(chosen.projectBackupUse, restored.projectBackupUse)
        assertEquals(chosen.chatBackupUse, restored.chatBackupUse)
        assertTrue(restored.policySeal.isNotEmpty(), "sealed on this phone")
    }
}
