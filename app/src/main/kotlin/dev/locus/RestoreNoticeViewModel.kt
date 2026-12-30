package dev.locus

import androidx.annotation.PluralsRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.backup.BackupRestoreNotices
import dev.locus.core.data.backup.RestoreNotices
import dev.locus.core.designsystem.UiText
import dev.locus.core.model.SettingsDestination
import dev.locus.core.ui.R as UiR
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Tells the user, once, that a restore didn't finish at startup and was rolled back, that the
 * restored scheduled tasks couldn't be set up again, or that restored connectors miss details a
 * backup without keys left out or wait for a review (docs/design/backup.md). Each record is kept until they dismiss the message.
 */
@HiltViewModel
class RestoreNoticeViewModel internal constructor(private val notices: RestoreNotices) : ViewModel() {
    @Inject constructor(backup: BackupRestoreNotices) : this(notices = backup)

    /** The paragraphs to show, or null when there's nothing to say. */
    private val _message = MutableStateFlow<List<UiText>?>(null)
    val message: StateFlow<List<UiText>?> = _message.asStateFlow()

    private var restoreMessage: UiText? = null
    private var tasksMessage: UiText? = null
    private var connectorsMessage: UiText? = null
    private var waitingMessage: UiText? = null

    /** The page the restore message names (Backup & restore after a rollback), for its link. */
    var destination: SettingsDestination? = null
        private set

    /** Whether the message includes a restore that didn't finish (else it's only about scheduled tasks); for the title. */
    val restoreUnfinished: Boolean get() = restoreMessage != null

    /** Whether the message includes scheduled tasks that are off; for the title. */
    val tasksOff: Boolean get() = tasksMessage != null

    /** Whether the message names restored connectors with details left out; for the title. */
    val connectorsIncomplete: Boolean get() = connectorsMessage != null

    init {
        viewModelScope.launch {
            val failure = runCatching { notices.restoreFailure() }.getOrNull() ?: return@launch
            // Rolled back is true for the vault too: it's swapped in with everything else, and rolled back with it.
            restoreMessage = UiText.Res(if (failure.rolledBack) R.string.app_restore_rolled_back else R.string.app_restore_retrying)
            destination = SettingsDestination.Backup.takeIf { failure.rolledBack }
            show()
        }
        viewModelScope.launch {
            runCatching {
                notices.rescheduleFailures().collect { reason ->
                    if (reason == null) return@collect
                    tasksMessage = UiText.Res(R.string.app_restore_tasks_failed, reason)
                    show()
                }
            }
        }
        viewModelScope.launch {
            runCatching {
                notices.missingConnectors().collect { names ->
                    connectorsMessage = names?.takeIf { it.isNotEmpty() }?.let { connectors(R.plurals.app_restore_connectors_missing, it) }
                    show()
                }
            }
        }
        viewModelScope.launch {
            runCatching {
                notices.waitingConnectors().collect { names ->
                    waitingMessage = names?.takeIf { it.isNotEmpty() }?.let { connectors(R.plurals.app_restore_connectors_waiting, it) }
                    show()
                }
            }
        }
    }

    private fun show() {
        _message.update { listOfNotNull(restoreMessage, tasksMessage, connectorsMessage, waitingMessage).ifEmpty { null } }
    }

    fun dismiss() {
        _message.value = null
        val hadRestore = restoreMessage != null
        val hadTasks = tasksMessage != null
        val hadConnectors = connectorsMessage != null || waitingMessage != null
        restoreMessage = null
        tasksMessage = null
        connectorsMessage = null
        waitingMessage = null
        viewModelScope.launch {
            if (hadRestore) runCatching { notices.dismissRestoreFailure() }
            if (hadTasks) runCatching { notices.dismissRescheduleFailure() }
            if (hadConnectors) runCatching { notices.dismissMissingConnectors() }
        }
    }

    private companion object {
        /** Names shown before "and N more". */
        const val SHOWN_NAMES = 3

        /** [message] about the connectors [names]: "… weren't in the backup: “Brave”, “Zap”. …", a long list cut to [SHOWN_NAMES]. */
        fun connectors(@PluralsRes message: Int, names: List<String>): UiText {
            val quoted = names.take(SHOWN_NAMES).map { UiText.Res(UiR.string.ui_text_action_quote, it) }
            val shown = quoted.reduce { list, name -> UiText.Res(R.string.app_restore_connectors_join, list, name) }
            val more = names.size - SHOWN_NAMES
            val list = if (more > 0) UiText.Plural(R.plurals.app_restore_connectors_more, more, shown, more) else shown
            return UiText.Plural(message, names.size, list)
        }
    }
}
