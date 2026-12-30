package dev.locus.feature.browser

import android.text.format.Formatter
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.locus.core.browser.BrowserState
import dev.locus.core.browser.LoginOffer
import dev.locus.core.browser.PendingDialog
import dev.locus.core.browser.RefusedDownload
import dev.locus.core.browser.Transfers
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusFeedback
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.ProseField
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.fill
import dev.locus.core.model.SiteOrigin
import dev.locus.core.ui.ApprovalDetailsSheet
import dev.locus.core.ui.SaveLoginSheet

/** "Save this login?" after the user signed in themselves (docs/design/browser.md, "Saved logins"). */
@Composable
internal fun LoginOfferSheet(offer: LoginOffer?, actions: BrowserActions, feedback: LocusFeedback) {
    SheetFor(offer) {
        val loginMessage = stringResource(if (it.isUpdate) R.string.browser_feedback_login_updated else R.string.browser_feedback_login_saved)
        SaveLoginSheet(
            host = SiteOrigin.host(it.origin),
            username = it.username,
            isUpdate = it.isUpdate,
            onSave = { user -> actions.saveLogin(user) { feedback.show(loginMessage, Tone.Live) } },
            onNever = actions.neverSaveLogin,
            onDismiss = actions.dismissLogin,
            saveFailed = it.saveFailed,
        )
    }
}

/** Hand back to Locus, with an optional note for it. */
@Composable
internal fun HandBackSheet(note: String, onNoteChange: (String) -> Unit, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    ConfirmSheet(
        title = stringResource(R.string.browser_handback_title),
        message = stringResource(R.string.browser_handback_message),
        confirmLabel = stringResource(R.string.browser_handback_confirm),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        content = {
            ProseField(
                note, onNoteChange,
                label = stringResource(R.string.browser_handback_note),
                placeholder = stringResource(R.string.browser_handback_note_placeholder),
                maxLines = 4,
            )
        },
    )
}

/**
 * The approval card's Details, over the page. Only while that request still waits: answered in the
 * chat or the notification, it goes from the run state and the sheet goes with it.
 */
@Composable
internal fun ApprovalDetails(ui: BrowserUi, sheets: BrowserSheetState) {
    val callId = sheets.detailsFor
    val request = ui.approvals.firstOrNull { it.key == callId }
    if (callId != null && request == null) LaunchedEffect(callId) { sheets.detailsFor = null }
    SheetFor(request) { ApprovalDetailsSheet(it, onDismiss = { sheets.detailsFor = null }) }
}

/** The page's tabs: switch to one or close it. */
@Composable
internal fun TabsSheet(state: BrowserState, actions: BrowserActions, onDismiss: () -> Unit) {
    LocusSheet(title = stringResource(R.string.browser_tabs_title), subtitle = stringResource(R.string.browser_tabs_subtitle), onDismiss = onDismiss) {
        JoinedList {
            state.tabs.forEachIndexed { i, tab ->
                val current = i == state.activeTab
                // The tab on show is the user's own choice, so it has the accent's colour, and a check says it.
                piece(color = if (current) ({ Tone.Brand.fill() }) else null) {
                    ListRow(
                        tab.title.ifBlank { stringResource(R.string.browser_tabs_untitled) },
                        titleMaxLines = 2,
                        subtitle = displayAddress(tab.url),
                        onClick = { actions.selectTab(i); onDismiss() },
                        leading = { Icon(if (current) LocusIcons.Check else LocusIcons.Globe, contentDescription = if (current) stringResource(R.string.browser_tabs_current) else null) },
                        trailing = { IconButton(onClick = { actions.closeTab(i) }) { Icon(LocusIcons.Close, contentDescription = stringResource(R.string.browser_tabs_close)) } },
                        strong = true,
                    )
                }
            }
        }
    }
}

/**
 * A page's confirm() or prompt(), which pauses it; the agent can answer it too. Swiping the sheet
 * away answers Cancel, as the page's own dialog would. Titled by the frame that asked, as Chrome does:
 * "An embedded page at ads.example says" for another site inside the page, never the active tab's
 * address (#569).
 */
@Composable
internal fun PageDialogSheet(dialog: PendingDialog, answer: String, onAnswerChange: (String) -> Unit, actions: BrowserActions) {
    ConfirmSheet(
        title = when {
            dialog.embedded && dialog.from.isNotEmpty() -> stringResource(R.string.browser_dialog_title_embedded, dialog.from)
            dialog.embedded -> stringResource(R.string.browser_dialog_title_embedded_unknown)
            else -> stringResource(R.string.browser_dialog_title, dialog.from.ifBlank { stringResource(R.string.browser_dialog_this_page) })
        },
        message = dialog.message,
        confirmLabel = stringResource(R.string.browser_dialog_ok),
        onConfirm = { actions.answerDialog(true, answer) },
        onDismiss = { actions.answerDialog(false, null) },
        content = if (dialog.type == "prompt") {
            { ProseField(answer, onAnswerChange, singleLine = true, label = stringResource(R.string.browser_dialog_answer)) }
        } else {
            null
        },
    )
}

/** What to tell the user about a download that wasn't saved. */
@Composable
internal fun refusedDownloadMessage(refused: RefusedDownload): String = when (refused.reason) {
    RefusedDownload.Reason.NO_WRITE -> stringResource(R.string.browser_download_refused_no_write, refused.file)
    RefusedDownload.Reason.TOO_BIG -> stringResource(
        R.string.browser_download_refused_too_big,
        refused.file,
        Formatter.formatShortFileSize(LocalContext.current, Transfers.MAX_DOWNLOAD_BYTES),
    )
    RefusedDownload.Reason.LIMIT -> stringResource(R.string.browser_download_refused_limit, refused.file)
}

/** Clearing the browser's data, with its progress and a failure shown next to Try again. */
@Composable
internal fun ClearDataSheet(clearing: Boolean, error: String?, sheets: BrowserSheetState, actions: BrowserActions, feedback: LocusFeedback) {
    val clearedMessage = stringResource(R.string.browser_feedback_data_cleared)
    val clearFailedMessage = stringResource(R.string.browser_clear_failed)
    ConfirmSheet(
        title = stringResource(R.string.browser_clear_title),
        message = stringResource(R.string.browser_clear_message),
        confirmLabel = stringResource(R.string.browser_clear_confirm),
        tone = Tone.Critical,
        busy = clearing,
        error = error,
        onDismiss = { sheets.confirmClear = false },
        onConfirm = {
            sheets.clearing = true
            sheets.clearError = null
            actions.clearData { cleared ->
                sheets.clearing = false
                val failed = clearFailedMessage
                when {
                    cleared -> {
                        sheets.confirmClear = false
                        feedback.show(clearedMessage, Tone.Live)
                    }
                    // Still open: say so where the user is looking, next to Try again.
                    sheets.confirmClear -> sheets.clearError = failed
                    else -> feedback.show(failed, Tone.Critical)
                }
            }
        },
    )
}
