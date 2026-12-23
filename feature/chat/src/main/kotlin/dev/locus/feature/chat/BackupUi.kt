package dev.locus.feature.chat

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.RunFailure
import dev.locus.core.data.agent.RunNote
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.RadioRow
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.SettingsLink
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.joinSentences
import dev.locus.core.model.BackupLimit
import dev.locus.core.model.BackupUse
import dev.locus.core.model.SettingsDestination
import androidx.compose.foundation.layout.padding

// Which backup models a project's or a chat's runs may use (docs/design/fallbacks.md, "Per project and chat"):
// the banner's words when that's why a reply failed, the chat's sheet, and the rows the project editor shares.

/** Why a failed run had fewer backups ([BackupLimit]), then what to do, in the user's language. */
internal fun backupLimitInWords(resources: Resources, limit: BackupLimit): String =
    resources.joinSentences(listOf(backupReason(resources, limit), resources.getString(if (limit.byChat) R.string.chat_backup_next_chat else R.string.chat_backup_next_project)))

/** [backupLimitInWords] for a banner whose advice already says what to try: the reason, and where to change it. */
internal fun backupLimitShortInWords(resources: Resources, limit: BackupLimit): String =
    resources.joinSentences(listOf(backupReason(resources, limit), resources.getString(if (limit.byChat) R.string.chat_backup_change_chat else R.string.chat_backup_change_project)))

private fun backupReason(resources: Resources, limit: BackupLimit): String = resources.getString(
    when {
        limit.use == BackupUse.SAME_PROVIDER && limit.byChat -> R.string.chat_backup_same_chat
        limit.use == BackupUse.SAME_PROVIDER -> R.string.chat_backup_same_project
        limit.byChat -> R.string.chat_backup_off_chat
        else -> R.string.chat_backup_off_project
    },
)

/**
 * The run's error as the failure banner shows it ([runErrorInWords]). When the banner's advice already says what to
 * try ([adviceShown]: "Another model can carry on…"), the backup setting's sentence keeps only its reason and where
 * to change it, so the banner doesn't say it twice.
 */
internal fun bannerErrorInWords(resources: Resources, error: String, failure: RunFailure?, note: RunNote?, adviceShown: Boolean): String {
    val text = runErrorInWords(resources, error, failure, note)
    val limit = failure?.backupLimit?.takeIf { adviceShown } ?: return text
    return text.replace(backupLimitInWords(resources, limit), backupLimitShortInWords(resources, limit))
}

/** The delete confirmation's message: with one more sentence when the project limits backup models. */
internal fun projectDeleteMessage(resources: Resources, folder: String, use: BackupUse): String {
    val body = resources.getString(R.string.chat_projecteditor_delete_body, folder)
    return if (use == BackupUse.LIST) body else resources.joinSentences(listOf(body, resources.getString(R.string.chat_projecteditor_delete_backups)))
}

/** The banner's way to the setting that left backups out: the chat's sheet, or its project's editor. */
internal fun backupLimitActionRes(limit: BackupLimit): Int = if (limit.byChat) R.string.chat_backup_action_chat else R.string.chat_backup_action_project

/** A choice's name: "Use my list", "Same provider only", "None". */
internal val BackupUse.labelRes: Int get() = when (this) {
    BackupUse.LIST -> R.string.chat_backup_use_list
    BackupUse.SAME_PROVIDER -> R.string.chat_backup_use_same
    BackupUse.NONE -> R.string.chat_backup_use_none
}

/** A choice's one-line explanation. */
internal val BackupUse.hintRes: Int get() = when (this) {
    BackupUse.LIST -> R.string.chat_backup_use_list_hint
    BackupUse.SAME_PROVIDER -> R.string.chat_backup_use_same_hint
    BackupUse.NONE -> R.string.chat_backup_use_none_hint
}

/**
 * What one chat's backup sheet shows: its own choice ([BackupUse.LIST]: it follows its project, or the list outside
 * projects), its [project]'s (null outside projects) and whether any backup model is set up at all.
 */
@Immutable
internal data class ChatBackupChoice(val own: BackupUse, val project: BackupUse?, val noBackups: Boolean) {
    /** A chat can narrow its project's choice, never widen it: [use] is offered unless it's looser. "Same as project" always is. */
    fun allows(use: BackupUse): Boolean = project == null || use == BackupUse.LIST || use.ordinal >= project.ordinal
}

/** How the + sheet's row reads the chat's choice: "Same as project" in a project chat that follows it. */
@Composable
internal fun chatBackupSummary(choice: ChatBackupChoice): String =
    if (choice.own == BackupUse.LIST && choice.project != null) stringResource(R.string.chat_backup_use_project) else stringResource(choice.own.labelRes)

/**
 * The three choices as radio rows ([RadioRow] reads each as one control with its state): [title] and [hint] name
 * each, [enabled] says which may be picked.
 */
@Composable
internal fun BackupUseRows(
    selected: BackupUse,
    onPick: (BackupUse) -> Unit,
    title: @Composable (BackupUse) -> String = { stringResource(it.labelRes) },
    hint: @Composable (BackupUse) -> String = { stringResource(it.hintRes) },
    enabled: (BackupUse) -> Boolean = { true },
) {
    CardGroup {
        BackupUse.entries.forEachIndexed { i, use ->
            if (i > 0) GroupDivider()
            RadioRow(title(use), selected = use == selected, onSelect = { onPick(use) }, subtitle = hint(use), subtitleMaxLines = 4, titleMaxLines = 2, enabled = enabled(use))
        }
    }
}

/**
 * One chat's backups, in the composer's options: in a project chat the default is "Same as project", and choices
 * looser than the project's can't be picked, with why. Hidden for on-device and coding-agent chats, which use none.
 */
@Composable
internal fun ChatBackupSheet(choice: ChatBackupChoice, onPick: (BackupUse) -> Unit, onDismiss: () -> Unit) {
    val project = choice.project
    LocusSheet(title = stringResource(R.string.chat_backup_title), subtitle = stringResource(R.string.chat_backup_subtitle), onDismiss = onDismiss) {
        BackupUseRows(
            selected = choice.own,
            onPick = onPick,
            title = { use -> stringResource(if (use == BackupUse.LIST && project != null) R.string.chat_backup_use_project else use.labelRes) },
            hint = { use ->
                when {
                    // Only a project that allows none is stricter than an option shown here.
                    !choice.allows(use) -> stringResource(R.string.chat_backup_off_project)
                    use == BackupUse.LIST && project != null -> stringResource(R.string.chat_backup_use_project_hint, stringResource(project.labelRes))
                    else -> stringResource(use.hintRes)
                }
            },
            enabled = choice::allows,
        )
        if (choice.noBackups) SettingsLink(SettingsDestination.Models, Modifier.padding(top = Spacing.sm), hint = stringResource(R.string.chat_backup_none_set))
        SectionNote(stringResource(R.string.chat_backup_chat_note), Modifier.padding(top = Spacing.sm))
        SectionNote(stringResource(R.string.chat_backup_keys_note), Modifier.padding(top = Spacing.xs))
    }
}
