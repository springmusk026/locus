package dev.locus.feature.settings

import android.net.Uri
import dev.locus.core.data.backup.BackupEstimate
import dev.locus.core.data.backup.BackupManifest
import dev.locus.core.data.backup.BackupOptions
import dev.locus.core.data.backup.BackupSection
import dev.locus.core.data.backup.RecoveryCopy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * [BackupActions] for [BackupViewModel]'s tests. Every password it is handed is kept, so a test can check the
 * view model wiped it; what each call saw is recorded as text at the time of the call. A gate, when set, holds
 * the call until the test completes it, so in-between states can be seen.
 */
internal class FakeBackupActions : BackupActions {
    val runActive = MutableStateFlow(false)
    override val runActiveFlow = runActive

    var estimateResult: BackupEstimate? = BackupEstimate(baseBytes = 4_096, workspaceBytes = 8_192)

    val backupPasswords = mutableListOf<CharArray>()
    val backupSaw = mutableListOf<String>()
    val backupOptions = mutableListOf<BackupOptions>()
    var backupGate: CompletableDeferred<Unit>? = null

    /** Awaited without cancellation after [backupGate]: the copy into the chosen file, which a cancel doesn't stop. */
    var copyGate: CompletableDeferred<Unit>? = null
    var backupFailure: Exception? = null

    var inspectFailure: Exception? = null

    val verifyPasswords = mutableListOf<CharArray>()
    val verifySaw = mutableListOf<String>()
    var verifyGate: CompletableDeferred<Unit>? = null
    var verifyFailure: Exception? = null

    var restores = 0

    /** What each restore was told about the backup's permissions. */
    val restoredWithPermissions = mutableListOf<Boolean>()
    var restoreGate: CompletableDeferred<Unit>? = null
    var restoreFailure: Exception? = null

    var discards = 0

    /** Whether the backup could be checked for the saved keys. */
    var keysRead = true

    /** The kept copies of earlier backups, as the manager lists them. */
    val recovery = MutableStateFlow<List<RecoveryCopy>>(emptyList())
    val recoverySaves = mutableListOf<Pair<String, Uri>>()
    var recoverySaveGate: CompletableDeferred<Unit>? = null
    var recoverySaveFailure: Exception? = null
    val recoveryDeletes = mutableListOf<RecoveryCopy>()
    var recoveryDeleteFailure: Exception? = null

    override suspend fun estimate(): BackupEstimate = estimateResult ?: error("Couldn't size the workspace")

    override suspend fun backup(
        target: Uri,
        password: CharArray,
        options: BackupOptions,
        onProgress: (Long, Long) -> Unit,
    ): BackupManifest {
        backupPasswords += password
        backupSaw += String(password)
        backupOptions += options
        onProgress(PART, WHOLE)
        backupGate?.await()
        copyGate?.let { gate -> kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.await() } }
        backupFailure?.let { throw it }
        return MANIFEST.copy(keysRead = keysRead)
    }

    override suspend fun inspect(uri: Uri) {
        inspectFailure?.let { throw it }
    }

    override suspend fun verify(uri: Uri, password: CharArray, onProgress: (Long, Long) -> Unit): BackupManifest {
        verifyPasswords += password
        verifySaw += String(password)
        onProgress(PART, WHOLE)
        verifyGate?.await()
        verifyFailure?.let { throw it }
        return MANIFEST
    }

    override suspend fun restoreAndRestart(withPermissions: Boolean) {
        restores++
        restoredWithPermissions += withPermissions
        restoreGate?.await()
        restoreFailure?.let { throw it }
    }

    override fun discardVerified() {
        discards++
    }

    /** When set, [recoveryCopies] throws it on collection (a folder that can't be read). */
    var recoveryListFailure: Exception? = null

    override fun recoveryCopies(): kotlinx.coroutines.flow.Flow<List<RecoveryCopy>> =
        recoveryListFailure?.let { failure -> kotlinx.coroutines.flow.flow { throw failure } } ?: recovery

    override suspend fun saveRecoveryCopy(name: String, target: Uri) {
        recoverySaves += name to target
        recoverySaveGate?.await()
        recoverySaveFailure?.let { throw it }
    }

    /** Deletes it from [recovery], as the manager's list would after a delete. */
    override suspend fun deleteRecoveryCopy(copy: RecoveryCopy): Boolean {
        recoveryDeletes += copy
        recoveryDeleteFailure?.let { throw it }
        recovery.value -= copy
        return true
    }

    companion object {
        const val PART = 10L
        const val WHOLE = 100L
        val MANIFEST = BackupManifest(
            appVersion = "0.0.1-test",
            appVersionCode = 1,
            schemaVersion = 1,
            createdAt = 1_700_000_000_000L,
            sections = listOf(BackupSection("database", files = 1, bytes = 1_024), BackupSection("settings", files = 1, bytes = 512)),
        )
    }
}

/** True when every char of [chars] has been overwritten. */
internal fun wiped(chars: CharArray): Boolean = chars.all { it == '\u0000' }

/** The export password waiting for the save dialog: private, so read by reflection. */
internal fun BackupViewModel.pendingPassword(): CharArray? =
    BackupViewModel::class.java.getDeclaredField("pendingPassword").apply { isAccessible = true }.get(this) as CharArray?
