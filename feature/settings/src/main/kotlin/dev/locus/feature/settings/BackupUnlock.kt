package dev.locus.feature.settings

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.lock.AppLock
import dev.locus.core.ui.lockMessage
import dev.locus.core.ui.rememberUnlock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Where on Backup & restore the unlock was asked for, so a message about it shows there. */
internal enum class BackupUnlockPlace { Manual, Automatic }

/**
 * The unlock before a backup is made or set up (docs/design/app-lock.md, "Backups"): with a locked chat it asks as
 * opening that chat does, and what was asked for runs once the user has unlocked. Backing out, or a lockout, leaves
 * everything as it was.
 */
@Stable
internal class BackupUnlock(private val scope: CoroutineScope, private val needed: suspend () -> Boolean, private val ask: () -> Unit) {
    private var waiting: (() -> Unit)? = null

    /** Where the unlock was last asked for. */
    var place by mutableStateOf(BackupUnlockPlace.Manual)
        private set

    fun run(place: BackupUnlockPlace, action: () -> Unit) {
        scope.launch {
            if (needed()) {
                this@BackupUnlock.place = place
                waiting = action
                ask()
            } else {
                action()
            }
        }
    }

    fun unlocked() {
        waiting?.also { waiting = null }?.invoke()
    }

    fun declined() {
        waiting = null
    }
}

/** What Backup & restore says when an unlock didn't work: the message, and the [place] it was asked from. */
internal data class BackupUnlockProblem(val place: BackupUnlockPlace, @param:StringRes val message: Int)

/** [BackupUnlock] over the device unlock the locked chats use, and why the last one failed. */
@Composable
internal fun rememberBackupUnlock(appLock: AppLock): Pair<BackupUnlock, BackupUnlockProblem?> {
    val scope = rememberCoroutineScope()
    val holder = remember { mutableStateOf<BackupUnlock?>(null) }
    val prompt = rememberUnlock(
        appLock,
        stringResource(R.string.settings_backup_unlock),
        onSucceeded = { holder.value?.unlocked() },
        onCancel = { holder.value?.declined() },
    )
    val unlock = remember(appLock, prompt, scope) {
        BackupUnlock(scope, { appLock.loaded().lockedChatsNeedAuth }, prompt.launcher::launch)
    }.also { holder.value = it }
    return unlock to lockMessage(prompt.outcome)?.let { BackupUnlockProblem(unlock.place, it) }
}
