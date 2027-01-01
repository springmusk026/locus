package dev.locus.core.designsystem

import android.content.res.Resources
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.platform.LocalResources
import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import dev.locus.core.model.ApprovalValue
import java.time.format.TextStyle
import java.util.Locale

/*
 * Approval lines in the app's language (docs/design/localization.md). A tool that asks before it acts
 * says what the call would do in English for the audit log, the safety reviewer and notifications
 * (`Tool.describe`), and hands the same line over as data (`Tool.describeText`); these word it from this
 * module's strings, with the call's own values (paths, commands, hosts) as they are. The English strings
 * are the tools' words exactly (ApprovalLinesResourcesTest, and each tool module's describe tests).
 */

/** The line in the user's language; an argument that is itself a line is worded first. */
fun ApprovalLineText.asString(resources: Resources): String {
    val values = args.map {
        when (it) {
            is ApprovalLineText -> it.asString(resources)
            is ApprovalValue -> it.asString(resources.configuration.locales[0])
            is String -> directionShown(it).let { v -> if (phrase in CODE_VALUES) resources.leftToRight(v) else resources.isolated(v) }
            else -> it
        }
    }.toTypedArray()
    val id = phrase.res()
    return when {
        phrase.plural -> resources.getQuantityString(id, count ?: 0, *values)
        values.isEmpty() -> resources.getString(id)
        else -> resources.getString(id, *values)
    }
}

/** Lines whose values are paths, commands and addresses: those read left to right, also when they start with an Arabic name. */
private val CODE_VALUES = setOf(
    ApprovalPhrase.CREATE_FILE, ApprovalPhrase.OVERWRITE_FILE, ApprovalPhrase.EDIT_FILE, ApprovalPhrase.EDIT_FILE_CHANGES,
    ApprovalPhrase.MOVE, ApprovalPhrase.COPY, ApprovalPhrase.DELETE_TO_TRASH, ApprovalPhrase.MAKE_FOLDER,
    ApprovalPhrase.RUN_COMMAND, ApprovalPhrase.START_SERVICE, ApprovalPhrase.GIT_RESTORE_FILE,
    ApprovalPhrase.SSH_RUN, ApprovalPhrase.SSH_JOB_START, ApprovalPhrase.SFTP_DOWNLOAD, ApprovalPhrase.SFTP_UPLOAD,
    ApprovalPhrase.BROWSER_OPEN, ApprovalPhrase.BROWSER_OPEN_NEW_TAB, ApprovalPhrase.BROWSER_UPLOAD,
    ApprovalPhrase.SUPABASE_SQL, ApprovalPhrase.CLOUDFLARE_PUBLISH, ApprovalPhrase.CLOUDFLARE_PUBLISH_SPA,
    ApprovalPhrase.REASON_CONNECTED_MOVE_OUT, ApprovalPhrase.REASON_CONNECTED_REPLACE, ApprovalPhrase.REASON_CONNECTED_DELETE,
)

/** The value as [locale] writes it: "10 minutos", "周一、周三" for days. */
fun ApprovalValue.asString(locale: Locale): String = when (this) {
    is ApprovalValue.Length -> lengthInWords(seconds, locale)
    is ApprovalValue.Days -> days.joinToString(listComma(locale)) { it.getDisplayName(TextStyle.SHORT, locale) }
}

/** [items] as one line, with the comma of the app's language between them. For words, not for code or package names. */
fun Resources.wordList(items: List<String>): String = items.joinToString(listComma(configuration.locales[0]))

/** What stands between the items of a list in [locale]. */
private fun listComma(locale: Locale): String = when (locale.language) {
    "zh" -> "、"
    "ar" -> "، "
    else -> ", "
}

/** "1 hour, 30 minutes" in [locale]'s own words and plurals. */
private fun lengthInWords(seconds: Int, locale: Locale): String {
    val parts = listOf(seconds / 3600 to MeasureUnit.HOUR, seconds % 3600 / 60 to MeasureUnit.MINUTE, seconds % 60 to MeasureUnit.SECOND)
        .filter { (n, _) -> n > 0 }.ifEmpty { listOf(0 to MeasureUnit.SECOND) }
        .map { (n, unit) -> Measure(n, unit) }
    return MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.WIDE).formatMeasures(*parts.toTypedArray())
}

/**
 * [summary] (an approval's line, then why it asks, if it says) with its first part, [line]'s English,
 * in the user's language, and each line of why it asks that is one of [reasons]' English, in the user's
 * language too. A part is said as it is when there's no data for it or the summary doesn't have its
 * English, so the card never shows something other than what was asked.
 */
fun localizedApprovalSummary(resources: Resources, summary: String, line: ApprovalLineText?, reasons: List<ApprovalLineText> = emptyList()): String {
    val (head, rest) = if (line != null && summary.startsWith(line.english)) line.asString(resources) to summary.removePrefix(line.english) else null to summary
    // Why it asks: each reason Locus worded as data, where the summary has its English as a line of its own.
    val lines = rest.split("\n").map { l -> reasons.firstOrNull { it.english == l }?.asString(resources) ?: directionShown(l) }
    return (head ?: "") + lines.joinToString("\n")
}

/**
 * An approval's words apart, in the user's language: what the call does ([action], the tool's own words) and why it asks
 * ([reasons], Locus's), so a surface can give each its own text and never cut one by joining it to the other.
 */
data class ApprovalWords(val action: String, val reasons: List<String>)

/**
 * [summary] split at [why] (its end, word for word) where that is known, else at the end of [line]'s English; each part
 * worded as [localizedApprovalSummary] does. With neither, all of it is the action: a tool's own lines must not pass for
 * Locus's reasons.
 */
fun approvalWords(resources: Resources, summary: String, line: ApprovalLineText?, reasons: List<ApprovalLineText> = emptyList(), why: String? = null): ApprovalWords {
    val action = when {
        !why.isNullOrEmpty() && summary.endsWith("\n$why") -> summary.removeSuffix("\n$why")
        line != null && (summary == line.english || summary.startsWith(line.english + "\n")) -> line.english
        else -> summary
    }
    val rest = summary.removePrefix(action).removePrefix("\n")
    val words = if (rest.isEmpty()) emptyList() else localizedApprovalSummary(resources, rest, null, reasons).split("\n").filter { it.isNotBlank() }
    return ApprovalWords(localizedApprovalSummary(resources, action, line), words)
}

/** [localizedApprovalSummary] in the composition's resources, so it follows a language change. */
@Composable
@ReadOnlyComposable
fun localizedApprovalSummary(summary: String, line: ApprovalLineText?, reasons: List<ApprovalLineText> = emptyList()): String =
    localizedApprovalSummary(LocalResources.current, summary, line, reasons)

/** The string (a plural for a plural phrase) for each [ApprovalPhrase]; ApprovalLinesResourcesTest checks every one has one. */
internal fun ApprovalPhrase.res(): Int = APPROVAL_RES.getValue(this)

private val APPROVAL_RES: Map<ApprovalPhrase, Int> = mapOf(
    ApprovalPhrase.CREATE_FILE to R.plurals.designsystem_approval_create_file,
    ApprovalPhrase.OVERWRITE_FILE to R.plurals.designsystem_approval_overwrite_file,
    ApprovalPhrase.EDIT_FILE to R.string.designsystem_approval_edit_file,
    ApprovalPhrase.EDIT_FILE_CHANGES to R.plurals.designsystem_approval_edit_file_changes,
    ApprovalPhrase.MOVE to R.string.designsystem_approval_move,
    ApprovalPhrase.COPY to R.string.designsystem_approval_copy,
    ApprovalPhrase.DELETE_TO_TRASH to R.string.designsystem_approval_delete_to_trash,
    ApprovalPhrase.MAKE_FOLDER to R.string.designsystem_approval_make_folder,
    ApprovalPhrase.REMEMBER to R.string.designsystem_approval_remember,
    ApprovalPhrase.REMEMBER_PROFILE to R.string.designsystem_approval_remember_profile,
    ApprovalPhrase.FORGET to R.string.designsystem_approval_forget,
    ApprovalPhrase.DRAFT_PROVIDER to R.string.designsystem_approval_draft_provider,
    ApprovalPhrase.DRAFT_PROVIDER_AT to R.string.designsystem_approval_draft_provider_at,
    ApprovalPhrase.RUN_COMMAND to R.string.designsystem_approval_run_command,
    ApprovalPhrase.START_SERVICE to R.string.designsystem_approval_start_service,
    ApprovalPhrase.COMMIT to R.string.designsystem_approval_commit,
    ApprovalPhrase.COMMIT_ALL_CHANGES to R.string.designsystem_approval_commit_all_changes,
    ApprovalPhrase.GIT_RESTORE_FILE to R.string.designsystem_approval_git_restore_file,
    ApprovalPhrase.SSH_RUN to R.string.designsystem_approval_ssh_run,
    ApprovalPhrase.SSH_JOB_START to R.string.designsystem_approval_ssh_job_start,
    ApprovalPhrase.SSH_JOB_STOP to R.string.designsystem_approval_ssh_job_stop,
    ApprovalPhrase.SFTP_DOWNLOAD to R.string.designsystem_approval_sftp_download,
    ApprovalPhrase.SFTP_UPLOAD to R.string.designsystem_approval_sftp_upload,
    ApprovalPhrase.BROWSER_OPEN to R.string.designsystem_approval_browser_open,
    ApprovalPhrase.BROWSER_OPEN_NEW_TAB to R.string.designsystem_approval_browser_open_new_tab,
    ApprovalPhrase.BROWSER_CLICK to R.string.designsystem_approval_browser_click,
    ApprovalPhrase.BROWSER_TYPE to R.string.designsystem_approval_browser_type,
    ApprovalPhrase.BROWSER_TYPE_SUBMIT to R.string.designsystem_approval_browser_type_submit,
    ApprovalPhrase.BROWSER_CHOOSE to R.string.designsystem_approval_browser_choose,
    ApprovalPhrase.BROWSER_FILL_FIELDS to R.plurals.designsystem_approval_browser_fill_fields,
    ApprovalPhrase.BROWSER_PRESS to R.string.designsystem_approval_browser_press,
    ApprovalPhrase.BROWSER_TAP_NAMED to R.string.designsystem_approval_browser_tap_named,
    ApprovalPhrase.BROWSER_TAP to R.string.designsystem_approval_browser_tap,
    ApprovalPhrase.BROWSER_TYPE_NAMED to R.string.designsystem_approval_browser_type_named,
    ApprovalPhrase.BROWSER_TYPE_NAMED_SUBMIT to R.string.designsystem_approval_browser_type_named_submit,
    ApprovalPhrase.BROWSER_TYPE_FIELD to R.string.designsystem_approval_browser_type_field,
    ApprovalPhrase.BROWSER_TYPE_FIELD_SUBMIT to R.string.designsystem_approval_browser_type_field_submit,
    ApprovalPhrase.BROWSER_CHOOSE_NAMED to R.string.designsystem_approval_browser_choose_named,
    ApprovalPhrase.BROWSER_CHOOSE_ON to R.string.designsystem_approval_browser_choose_on,
    ApprovalPhrase.BROWSER_PRESS_NAMED to R.string.designsystem_approval_browser_press_named,
    ApprovalPhrase.BROWSER_PRESS_ON to R.string.designsystem_approval_browser_press_on,
    ApprovalPhrase.BROWSER_DIALOG_ACCEPT to R.string.designsystem_approval_browser_dialog_accept,
    ApprovalPhrase.BROWSER_DIALOG_CANCEL to R.string.designsystem_approval_browser_dialog_cancel,
    ApprovalPhrase.BROWSER_UPLOAD to R.string.designsystem_approval_browser_upload,
    ApprovalPhrase.BROWSER_LOGIN to R.string.designsystem_approval_browser_login,
    ApprovalPhrase.BROWSER_LOGIN_THIS_PAGE to R.string.designsystem_approval_browser_login_this_page,
    ApprovalPhrase.EMAIL_SEND to R.string.designsystem_approval_email_send,
    ApprovalPhrase.EMAIL_SEND_CC to R.string.designsystem_approval_email_send_cc,
    ApprovalPhrase.EMAIL_NO_SUBJECT to R.string.designsystem_approval_email_no_subject,
    ApprovalPhrase.EMAIL_REPLY_SUBJECT to R.string.designsystem_approval_email_reply_subject,
    ApprovalPhrase.EMAIL_INVALID_ADDRESSES to R.string.designsystem_approval_email_invalid_addresses,
    ApprovalPhrase.GITHUB_CREATE_ISSUE to R.string.designsystem_approval_github_create_issue,
    ApprovalPhrase.GITHUB_COMMENT to R.string.designsystem_approval_github_comment,
    ApprovalPhrase.GITHUB_CREATE_PR to R.string.designsystem_approval_github_create_pr,
    ApprovalPhrase.VERCEL_DEPLOY_PRODUCTION to R.string.designsystem_approval_vercel_deploy_production,
    ApprovalPhrase.VERCEL_DEPLOY_PREVIEW to R.string.designsystem_approval_vercel_deploy_preview,
    ApprovalPhrase.VERCEL_REDEPLOY_PRODUCTION to R.string.designsystem_approval_vercel_redeploy_production,
    ApprovalPhrase.VERCEL_REDEPLOY_PREVIEW to R.string.designsystem_approval_vercel_redeploy_preview,
    ApprovalPhrase.VERCEL_ENV_SET to R.string.designsystem_approval_vercel_env_set,
    ApprovalPhrase.NETLIFY_DEPLOY_PRODUCTION to R.string.designsystem_approval_netlify_deploy_production,
    ApprovalPhrase.NETLIFY_DEPLOY_DRAFT to R.string.designsystem_approval_netlify_deploy_draft,
    ApprovalPhrase.NETLIFY_ENV_SET to R.string.designsystem_approval_netlify_env_set,
    ApprovalPhrase.RENDER_DEPLOY to R.string.designsystem_approval_render_deploy,
    ApprovalPhrase.RENDER_DEPLOY_CLEAR_CACHE to R.string.designsystem_approval_render_deploy_clear_cache,
    ApprovalPhrase.RENDER_DEPLOY_AT to R.string.designsystem_approval_render_deploy_at,
    ApprovalPhrase.RENDER_DEPLOY_AT_CLEAR_CACHE to R.string.designsystem_approval_render_deploy_at_clear_cache,
    ApprovalPhrase.RENDER_ENV_SET to R.string.designsystem_approval_render_env_set,
    ApprovalPhrase.RENDER_RESUME to R.string.designsystem_approval_render_resume,
    ApprovalPhrase.RENDER_SUSPEND to R.string.designsystem_approval_render_suspend,
    ApprovalPhrase.SUPABASE_SQL to R.string.designsystem_approval_supabase_sql,
    ApprovalPhrase.SUPABASE_FUNCTION_DEPLOY to R.string.designsystem_approval_supabase_function_deploy,
    ApprovalPhrase.CLOUDFLARE_DNS_SET to R.string.designsystem_approval_cloudflare_dns_set,
    ApprovalPhrase.CLOUDFLARE_DNS_DELETE to R.string.designsystem_approval_cloudflare_dns_delete,
    ApprovalPhrase.CLOUDFLARE_PAGES_DEPLOY_BRANCH to R.string.designsystem_approval_cloudflare_pages_deploy_branch,
    ApprovalPhrase.CLOUDFLARE_PAGES_DEPLOY_PRODUCTION to R.string.designsystem_approval_cloudflare_pages_deploy_production,
    ApprovalPhrase.CLOUDFLARE_PUBLISH to R.string.designsystem_approval_cloudflare_publish,
    ApprovalPhrase.CLOUDFLARE_PUBLISH_SPA to R.string.designsystem_approval_cloudflare_publish_spa,
    ApprovalPhrase.READ_CALENDAR_DAYS to R.plurals.designsystem_approval_read_calendar_days,
    ApprovalPhrase.READ_CALENDAR_DAYS_QUERY to R.plurals.designsystem_approval_read_calendar_days_query,
    ApprovalPhrase.PICK_CONTACT to R.string.designsystem_approval_pick_contact,
    ApprovalPhrase.PICK_CONTACT_REASON to R.string.designsystem_approval_pick_contact_reason,
    ApprovalPhrase.PICK_PHOTOS to R.plurals.designsystem_approval_pick_photos,
    ApprovalPhrase.PICK_PHOTOS_REASON to R.plurals.designsystem_approval_pick_photos_reason,
    ApprovalPhrase.ADD_TO_CALENDAR to R.string.designsystem_approval_add_to_calendar,
    ApprovalPhrase.CHANGE_EVENT to R.string.designsystem_approval_change_event,
    ApprovalPhrase.DELETE_EVENT to R.string.designsystem_approval_delete_event,
    ApprovalPhrase.CANCEL_REMINDER to R.string.designsystem_approval_cancel_reminder,
    ApprovalPhrase.SET_FOLLOW_UP to R.string.designsystem_approval_set_follow_up,
    ApprovalPhrase.ASK_CLOCK_TIMER to R.string.designsystem_approval_ask_clock_timer,
    ApprovalPhrase.ASK_CLOCK_ALARM to R.string.designsystem_approval_ask_clock_alarm,
    ApprovalPhrase.ASK_CLOCK_ALARM_DAYS to R.string.designsystem_approval_ask_clock_alarm_days,
    ApprovalPhrase.ASK_MUSIC to R.string.designsystem_approval_ask_music,
    ApprovalPhrase.ASK_MUSIC_ANY to R.string.designsystem_approval_ask_music_any,
    ApprovalPhrase.ASK_NAVIGATION to R.string.designsystem_approval_ask_navigation,
    ApprovalPhrase.REASON_SOURCES_MORE to R.string.designsystem_approval_reason_sources_more,
    ApprovalPhrase.REASON_TAINT_KEEPS to R.string.designsystem_approval_reason_taint_keeps,
    ApprovalPhrase.REASON_TAINT_SCHEDULES to R.string.designsystem_approval_reason_taint_schedules,
    ApprovalPhrase.REASON_TAINT_FOLLOW_UP to R.string.designsystem_approval_reason_taint_follow_up,
    ApprovalPhrase.REASON_FIRST_FOLLOW_UP to R.string.designsystem_approval_reason_first_follow_up,
    ApprovalPhrase.REASON_TAINT_OPENS_CHOSEN to R.string.designsystem_approval_reason_taint_opens_chosen,
    ApprovalPhrase.REASON_TAINT_OPENS_HOST to R.string.designsystem_approval_reason_taint_opens_host,
    ApprovalPhrase.REASON_TAINT_PAGE_HOST to R.string.designsystem_approval_reason_taint_page_host,
    ApprovalPhrase.REASON_TAINT_OUTWARD to R.string.designsystem_approval_reason_taint_outward,
    ApprovalPhrase.REASON_TAINT_OFF_PHONE to R.string.designsystem_approval_reason_taint_off_phone,
    ApprovalPhrase.REASON_TAINT_NETWORK_COMMAND to R.string.designsystem_approval_reason_taint_network_command,
    ApprovalPhrase.REASON_TAINT_UNREADABLE_COMMAND to R.string.designsystem_approval_reason_taint_unreadable_command,
    ApprovalPhrase.REASON_NETWORK_URL to R.string.designsystem_approval_reason_network_url,
    ApprovalPhrase.REASON_NETWORK_INLINE to R.string.designsystem_approval_reason_network_inline,
    ApprovalPhrase.REASON_NETWORK_SERVER to R.string.designsystem_approval_reason_network_server,
    ApprovalPhrase.REASON_PRIVATE_OPENS_CHOSEN to R.string.designsystem_approval_reason_private_opens_chosen,
    ApprovalPhrase.REASON_PRIVATE_OPENS_HOST to R.string.designsystem_approval_reason_private_opens_host,
    ApprovalPhrase.REASON_PRIVATE_HOST_NAME to R.string.designsystem_approval_reason_private_host_name,
    ApprovalPhrase.REASON_PRIVATE_HEADERS to R.string.designsystem_approval_reason_private_headers,
    ApprovalPhrase.REASON_TYPING_PRIVATE to R.string.designsystem_approval_reason_typing_private,
    ApprovalPhrase.REASON_CONNECTOR_DESTRUCTIVE to R.string.designsystem_approval_reason_connector_destructive,
    ApprovalPhrase.REASON_CONNECTOR_OUTWARD to R.string.designsystem_approval_reason_connector_outward,
    ApprovalPhrase.REASON_CONNECTOR_WRITE to R.string.designsystem_approval_reason_connector_write,
    ApprovalPhrase.REASON_CONNECTED_MOVE_OUT to R.string.designsystem_approval_reason_connected_move_out,
    ApprovalPhrase.REASON_CONNECTED_REPLACE to R.string.designsystem_approval_reason_connected_replace,
    ApprovalPhrase.REASON_CONNECTED_DELETE to R.string.designsystem_approval_reason_connected_delete,
    ApprovalPhrase.REASON_EMAIL_SEND to R.string.designsystem_approval_reason_email_send,
    ApprovalPhrase.REASON_CLOUDFLARE_PUBLISH to R.string.designsystem_approval_reason_cloudflare_publish,
    ApprovalPhrase.REASON_NETLIFY_PRODUCTION to R.string.designsystem_approval_reason_netlify_production,
    ApprovalPhrase.REASON_NETLIFY_DRAFT to R.string.designsystem_approval_reason_netlify_draft,
    ApprovalPhrase.REASON_VERCEL_PRODUCTION to R.string.designsystem_approval_reason_vercel_production,
    ApprovalPhrase.REASON_VERCEL_PREVIEW to R.string.designsystem_approval_reason_vercel_preview,
    ApprovalPhrase.REASON_RENDER_DEPLOY to R.string.designsystem_approval_reason_render_deploy,
    ApprovalPhrase.REASON_RENDER_RESUME to R.string.designsystem_approval_reason_render_resume,
    ApprovalPhrase.REASON_RENDER_SUSPEND to R.string.designsystem_approval_reason_render_suspend,
    ApprovalPhrase.REASON_SUPABASE_SQL_DESTRUCTIVE to R.string.designsystem_approval_reason_supabase_sql_destructive,
    ApprovalPhrase.REASON_SUPABASE_SQL to R.string.designsystem_approval_reason_supabase_sql,
    ApprovalPhrase.REASON_SUPABASE_FUNCTION to R.string.designsystem_approval_reason_supabase_function,
    ApprovalPhrase.REASON_SUPABASE_FUNCTION_OPEN to R.string.designsystem_approval_reason_supabase_function_open,
    ApprovalPhrase.REASON_DNS_CHANGE to R.string.designsystem_approval_reason_dns_change,
    ApprovalPhrase.REASON_DNS_DELETE to R.string.designsystem_approval_reason_dns_delete,
    ApprovalPhrase.REASON_PAGES_DEPLOY_LIVE to R.string.designsystem_approval_reason_pages_deploy_live,
    ApprovalPhrase.REASON_PAGES_DEPLOY to R.string.designsystem_approval_reason_pages_deploy,
    ApprovalPhrase.REASON_CALENDAR_INVITES to R.string.designsystem_approval_reason_calendar_invites,
    ApprovalPhrase.REASON_CALENDAR_DELETE to R.string.designsystem_approval_reason_calendar_delete,
    ApprovalPhrase.REASON_CLOCK_HELPER to R.string.designsystem_approval_reason_clock_helper,
    ApprovalPhrase.REASON_START_HELPER to R.string.designsystem_approval_reason_start_helper,
    ApprovalPhrase.REASON_BROWSER_LONG_QUERY to R.string.designsystem_approval_reason_browser_long_query,
    ApprovalPhrase.REASON_BROWSER_UPLOAD to R.string.designsystem_approval_reason_browser_upload,
    ApprovalPhrase.ROW_CALENDAR to R.string.designsystem_approval_row_calendar,
    ApprovalPhrase.ROW_EVENT to R.string.designsystem_approval_row_event,
    ApprovalPhrase.ROW_APPLIES_TO to R.string.designsystem_approval_row_applies_to,
    ApprovalPhrase.ROW_NEW_TITLE to R.string.designsystem_approval_row_new_title,
    ApprovalPhrase.ROW_NEW_TIME to R.string.designsystem_approval_row_new_time,
    ApprovalPhrase.ROW_NEW_PLACE to R.string.designsystem_approval_row_new_place,
    ApprovalPhrase.ROW_NEW_NOTES to R.string.designsystem_approval_row_new_notes,
    ApprovalPhrase.ROW_NEW_REPEAT to R.string.designsystem_approval_row_new_repeat,
    ApprovalPhrase.ROW_INVITES to R.string.designsystem_approval_row_invites,
    ApprovalPhrase.ROW_DELETES to R.string.designsystem_approval_row_deletes,
    ApprovalPhrase.ROW_WHEN to R.string.designsystem_approval_row_when,
    ApprovalPhrase.ROW_REPEATS to R.string.designsystem_approval_row_repeats,
    ApprovalPhrase.ROW_WHERE to R.string.designsystem_approval_row_where,
    ApprovalPhrase.ROW_GUESTS to R.string.designsystem_approval_row_guests,
    ApprovalPhrase.ROW_TITLE to R.string.designsystem_approval_row_title,
    ApprovalPhrase.ROW_NOTES to R.string.designsystem_approval_row_notes,
    ApprovalPhrase.ROW_REMINDER to R.string.designsystem_approval_row_reminder,
    ApprovalPhrase.ROW_MACHINE to R.string.designsystem_approval_row_machine,
    ApprovalPhrase.ROW_TO to R.string.designsystem_approval_row_to,
    ApprovalPhrase.ROW_CC to R.string.designsystem_approval_row_cc,
    ApprovalPhrase.ROW_SUBJECT to R.string.designsystem_approval_row_subject,
    ApprovalPhrase.ROW_MESSAGE to R.string.designsystem_approval_row_message,
    ApprovalPhrase.ROW_TEXT to R.string.designsystem_approval_row_text,
    ApprovalPhrase.ROW_FILE to R.string.designsystem_approval_row_file,
    ApprovalPhrase.ROW_PAGE_WORDS to R.string.designsystem_approval_row_page_words,
    ApprovalPhrase.ROW_VALUE_NO_TITLE to R.string.designsystem_approval_row_value_no_title,
    ApprovalPhrase.ROW_VALUE_CLEARED to R.string.designsystem_approval_row_value_cleared,
    ApprovalPhrase.ROW_VALUE_EMPTY to R.string.designsystem_approval_row_value_empty,
    ApprovalPhrase.ROW_VALUE_NOT_SHOWN to R.string.designsystem_approval_row_value_not_shown,
    ApprovalPhrase.ROW_VALUE_EVENT to R.string.designsystem_approval_row_value_event,
    ApprovalPhrase.ROW_VALUE_EVERY_OCCURRENCE to R.string.designsystem_approval_row_value_every_occurrence,
    ApprovalPhrase.ROW_VALUE_EVERY_OCCURRENCE_GOES to R.string.designsystem_approval_row_value_every_occurrence_goes,
    ApprovalPhrase.ROW_VALUE_CALENDAR_LATER to R.string.designsystem_approval_row_value_calendar_later,
    ApprovalPhrase.ROW_VALUE_AT_START to R.string.designsystem_approval_row_value_at_start,
    ApprovalPhrase.ROW_VALUE_MINUTES_BEFORE to R.string.designsystem_approval_row_value_minutes_before,
)
