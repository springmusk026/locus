package dev.locus.feature.chat

import dev.locus.core.designsystem.wordList
import dev.locus.core.ui.providerName
import android.content.res.Resources
import dev.locus.core.agent.AgentLoop
import dev.locus.core.agent.BudgetLimit
import dev.locus.core.agent.BudgetMeter
import dev.locus.core.agent.BudgetReached
import dev.locus.core.agent.ContextOverflowText
import dev.locus.core.agent.LikelyCause
import dev.locus.core.agent.RunBudget
import dev.locus.core.agent.RunFailure
import dev.locus.core.agent.TaskReceipts
import dev.locus.core.agent.ToolLoop
import dev.locus.core.agent.ToolProgress
import dev.locus.core.data.agent.RunNote
import dev.locus.core.data.agent.RunState
import dev.locus.core.llm.ChatGptErrors
import dev.locus.core.llm.LlmErrorText
import dev.locus.core.model.BackupLimit
import dev.locus.core.model.ChargedPart
import dev.locus.core.model.CheckState
import dev.locus.core.model.ModelNames
import dev.locus.core.model.ReceiptCost
import dev.locus.core.model.ReceiptModel
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskReceipt
import dev.locus.core.model.Verification
import dev.locus.core.model.worstEnd
import dev.locus.core.ondevice.OnDeviceFormat
import dev.locus.core.ondevice.TurnSpeed
import java.time.Instant
import java.time.ZoneId
import dev.locus.core.designsystem.DateSkeleton
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.formatDateTime
import dev.locus.core.designsystem.joinSentences
import dev.locus.core.designsystem.usdEstimate
import dev.locus.core.designsystem.usdText

/*
 * What the chat shows while the agent works and when it stops, in the user's language
 * (docs/design/localization.md). core/llm, core/agent and core/data keep writing the English (the run's
 * strings, exports, logs and Diagnostics); they also hand over the same text as data (LlmErrorText,
 * ContextOverflowText, RunNote, BudgetReached, TaskReceipt), which these word from this module's
 * strings. The English strings are the core's words exactly (RunTextUiTest).
 */

// ---- Provider errors and run failures --------------------------------------------------------------

/**
 * A provider's error in the user's language. [withIds] keeps the request id that an unexplained failure
 * names; the banner leaves it to Details.
 */
internal fun llmErrorInWords(resources: Resources, text: LlmErrorText, withIds: Boolean = true): String {
    // The provider each non-ChatGPT message names first is its saved name: a preset's ("Custom") is translated.
    val v = if (text.kind.name.startsWith("CHATGPT_") || text.values.isEmpty()) text.values else listOf(resources.providerName(text.values[0])) + text.values.drop(1)
    fun s(id: Int, vararg args: Any) = resources.getString(id, *args)
    return when (text.kind) {
        LlmErrorText.Kind.PROVIDER_WORDS -> s(R.string.chat_error_provider_words, v[0], v[1], v[2])
        LlmErrorText.Kind.BAD_REQUEST -> s(R.string.chat_error_bad_request, v[0])
        LlmErrorText.Kind.KEY_REFUSED -> s(R.string.chat_error_key_refused, v[0])
        LlmErrorText.Kind.FORBIDDEN -> s(R.string.chat_error_forbidden, v[0])
        LlmErrorText.Kind.NOT_FOUND -> s(R.string.chat_error_not_found, v[0])
        LlmErrorText.Kind.TIMED_OUT -> s(R.string.chat_error_timed_out, v[0])
        LlmErrorText.Kind.TOO_LARGE -> s(R.string.chat_error_too_large, v[0])
        LlmErrorText.Kind.HEADERS_TOO_LARGE -> s(R.string.chat_error_headers_too_large, v[0], v[1])
        LlmErrorText.Kind.RATE_LIMITED -> s(R.string.chat_error_rate_limited, v[0])
        LlmErrorText.Kind.INTERNAL_ERROR -> s(R.string.chat_error_internal, v[0])
        LlmErrorText.Kind.BAD_GATEWAY -> s(R.string.chat_error_bad_gateway, v[0])
        LlmErrorText.Kind.UNAVAILABLE -> s(R.string.chat_error_unavailable, v[0])
        LlmErrorText.Kind.GATEWAY_TIMEOUT -> s(R.string.chat_error_gateway_timeout, v[0])
        LlmErrorText.Kind.GATEWAY_UNREACHABLE -> s(R.string.chat_error_gateway_unreachable, v[0], v[1])
        LlmErrorText.Kind.GATEWAY_CONNECT_TIMEOUT -> s(R.string.chat_error_gateway_connect_timeout, v[0])
        LlmErrorText.Kind.GATEWAY_MODEL_TIMEOUT -> s(R.string.chat_error_gateway_model_timeout, v[0])
        LlmErrorText.Kind.OVERLOADED -> s(R.string.chat_error_overloaded, v[0])
        LlmErrorText.Kind.SERVER_ERROR -> s(R.string.chat_error_server_error, v[0], v[1])
        LlmErrorText.Kind.STATUS_TITLE -> s(R.string.chat_error_status_title, v[0], v[1], v[2])
        LlmErrorText.Kind.STATUS -> s(R.string.chat_error_status, v[0], v[1])
        LlmErrorText.Kind.BILLING -> s(R.string.chat_error_billing, v[0], v[1])
        LlmErrorText.Kind.BILLING_NO_DETAIL -> s(R.string.chat_error_billing, v[0], s(R.string.chat_error_out_of_credit))
        LlmErrorText.Kind.DAILY_QUOTA -> s(R.string.chat_error_daily_quota, v[0], v[1])
        LlmErrorText.Kind.DAILY_QUOTA_NO_DETAIL -> s(R.string.chat_error_daily_quota, v[0], s(R.string.chat_error_daily_quota_reached))
        LlmErrorText.Kind.CHATGPT_LIMIT -> {
            val limit = s(R.string.chat_error_chatgpt_limit, ChatGptErrors.USAGE_URL)
            resetTime(resources, text.resetsAt)?.let { resources.joinSentences(listOf(limit, s(R.string.chat_error_chatgpt_resets, it))) } ?: limit
        }
        LlmErrorText.Kind.CHATGPT_NOT_INCLUDED -> s(R.string.chat_error_chatgpt_not_included)
        LlmErrorText.Kind.CHATGPT_OUT_OF_CREDIT -> s(R.string.chat_error_chatgpt_out_of_credit)
        LlmErrorText.Kind.CHATGPT_USAGE_UNAVAILABLE -> s(R.string.chat_error_chatgpt_usage_unavailable)
        LlmErrorText.Kind.CHATGPT_NOT_ELIGIBLE -> s(R.string.chat_error_chatgpt_not_eligible)
        LlmErrorText.Kind.CHATGPT_UNSUPPORTED -> s(R.string.chat_error_chatgpt_unsupported)
        LlmErrorText.Kind.CHATGPT_UNSUPPORTED_PARAM -> s(R.string.chat_error_chatgpt_unsupported_param, v[0])
        LlmErrorText.Kind.CHATGPT_UNSUPPORTED_MESSAGE -> s(R.string.chat_error_chatgpt_unsupported_message, v[0])
        LlmErrorText.Kind.CHATGPT_UNSUPPORTED_PARAM_MESSAGE -> s(R.string.chat_error_chatgpt_unsupported_param_message, v[0], v[1])
        LlmErrorText.Kind.CHATGPT_SIGN_IN_REFUSED -> s(R.string.chat_error_chatgpt_sign_in_refused)
        LlmErrorText.Kind.CHATGPT_SIGN_IN_REFUSED_DETAIL -> s(R.string.chat_error_chatgpt_sign_in_refused_detail, v[0])
        LlmErrorText.Kind.CHATGPT_ROUTE_NOT_SUPPORTED -> s(R.string.chat_error_chatgpt_route_not_supported)
        LlmErrorText.Kind.CHATGPT_OVERLOADED -> s(R.string.chat_error_chatgpt_overloaded)
        LlmErrorText.Kind.CHATGPT_OVERLOADED_MESSAGE -> s(R.string.chat_error_chatgpt_overloaded_message, v[0])
        LlmErrorText.Kind.CHATGPT_SERVER_ERROR -> s(R.string.chat_error_chatgpt_server_error)
        LlmErrorText.Kind.CHATGPT_TOO_MANY_REQUESTS -> s(R.string.chat_error_chatgpt_too_many_requests)
        LlmErrorText.Kind.RESPONSE_FAILED_CODE -> s(R.string.chat_error_response_failed_code, v[0], v[1])
        LlmErrorText.Kind.CHATGPT_REFUSED_DETAIL -> s(R.string.chat_error_chatgpt_refused_detail, v[0])
        LlmErrorText.Kind.CHATGPT_REFUSED -> s(R.string.chat_error_chatgpt_refused)
        LlmErrorText.Kind.CHATGPT_PLAN_UNAVAILABLE_DETAIL -> s(R.string.chat_error_chatgpt_plan_unavailable_detail, v[0])
        LlmErrorText.Kind.CHATGPT_PLAN_UNAVAILABLE -> s(R.string.chat_error_chatgpt_plan_unavailable)
        LlmErrorText.Kind.UNEXPLAINED -> s(R.string.chat_error_unexplained, v[0])
        LlmErrorText.Kind.UNEXPLAINED_WITH_ID -> if (withIds) s(R.string.chat_error_unexplained_with_id, v[0], v[1]) else s(R.string.chat_error_unexplained, v[0])
        LlmErrorText.Kind.MODEL_SWITCHED_OFF, LlmErrorText.Kind.MODEL_PLANNED_OFF_DAY, LlmErrorText.Kind.MODEL_PLANNED_OFF -> retiredModelInWords(resources, text, v)
        LlmErrorText.Kind.REASONING_ONLY, LlmErrorText.Kind.EMPTY_REPLY, LlmErrorText.Kind.OUTPUT_LIMIT_NO_ANSWER, LlmErrorText.Kind.SCHEMA_FAILED, LlmErrorText.Kind.UNKNOWN_STOP,
        LlmErrorText.Kind.DATA_RETENTION, LlmErrorText.Kind.BEDROCK_PROFILE_NEEDED, LlmErrorText.Kind.BEDROCK_DATA_RETENTION, LlmErrorText.Kind.VERTEX_DATA_SHARING,
        LlmErrorText.Kind.FIELD_REFUSED, LlmErrorText.Kind.FIELD_NO_VALUE, LlmErrorText.Kind.FIELD_OWNED, LlmErrorText.Kind.EMPTY_CONTENT_REFUSED -> replyErrorInWords(resources, text.kind, v)
        LlmErrorText.Kind.IMPORTED_MODEL_DELETED, LlmErrorText.Kind.MODEL_BEING_DELETED, LlmErrorText.Kind.MODEL_NOT_RESPONDING, LlmErrorText.Kind.MODEL_TOO_LARGE, LlmErrorText.Kind.MODEL_OUT_OF_MEMORY, LlmErrorText.Kind.MODEL_ARCH_UNSUPPORTED, LlmErrorText.Kind.MODEL_FILE_DAMAGED -> onDeviceErrorInWords(resources, text.kind, v)
    }
}

/** An on-device model that can't answer in this chat: deleted, being deleted, held by a stopped reply, too large, or one llama.cpp couldn't load ([v] as its kind lists them, its name first). */
private fun onDeviceErrorInWords(resources: Resources, kind: LlmErrorText.Kind, v: List<String>): String = when (kind) {
    LlmErrorText.Kind.IMPORTED_MODEL_DELETED -> resources.getString(R.string.chat_error_imported_model_deleted)
    LlmErrorText.Kind.MODEL_BEING_DELETED -> resources.getString(R.string.chat_error_model_being_deleted)
    LlmErrorText.Kind.MODEL_NOT_RESPONDING -> resources.getString(R.string.chat_error_model_not_responding)
    LlmErrorText.Kind.MODEL_OUT_OF_MEMORY -> resources.getString(R.string.chat_error_model_out_of_memory, v[0], v[1])
    LlmErrorText.Kind.MODEL_ARCH_UNSUPPORTED -> resources.getString(R.string.chat_error_model_arch_unsupported, v[0], v[1])
    LlmErrorText.Kind.MODEL_FILE_DAMAGED -> resources.getString(R.string.chat_error_model_file_damaged, v[0])
    else -> resources.getString(R.string.chat_error_model_too_large, v[0], v[1], v[2])
}

/**
 * A reply that couldn't be used, a model its account must set up first (data retention, a Bedrock inference
 * profile, Vertex data sharing), or a field the user added to the provider's requests: [v] names the model (or provider) first.
 */
private fun replyErrorInWords(resources: Resources, kind: LlmErrorText.Kind, v: List<String>): String = when (kind) {
    LlmErrorText.Kind.REASONING_ONLY -> resources.getString(R.string.chat_error_reasoning_only, v[0])
    LlmErrorText.Kind.EMPTY_CONTENT_REFUSED -> resources.getString(R.string.chat_error_empty_content_refused, v[0], v[1])
    LlmErrorText.Kind.EMPTY_REPLY -> resources.getString(R.string.chat_error_empty_reply, v[0])
    LlmErrorText.Kind.OUTPUT_LIMIT_NO_ANSWER -> resources.getString(R.string.chat_error_output_limit_no_answer, v[0])
    LlmErrorText.Kind.SCHEMA_FAILED -> resources.getString(R.string.chat_error_schema_failed, v[0])
    LlmErrorText.Kind.UNKNOWN_STOP -> resources.getString(R.string.chat_error_unknown_stop, v[0], v[1])
    LlmErrorText.Kind.BEDROCK_PROFILE_NEEDED -> resources.getString(R.string.chat_error_bedrock_profile_needed, v[0])
    LlmErrorText.Kind.BEDROCK_DATA_RETENTION -> resources.getString(R.string.chat_error_bedrock_data_retention, v[0], v[1], v[2])
    LlmErrorText.Kind.VERTEX_DATA_SHARING -> resources.getString(R.string.chat_error_vertex_data_sharing, v[0], v[1])
    LlmErrorText.Kind.FIELD_REFUSED -> resources.getString(R.string.chat_error_field_refused, v[0], v[1], v[2])
    LlmErrorText.Kind.FIELD_NO_VALUE -> resources.getString(R.string.chat_error_field_no_value, v[0], v[1])
    LlmErrorText.Kind.FIELD_OWNED -> resources.getString(R.string.chat_error_field_owned, v[0], v[1])
    else -> resources.getString(R.string.chat_error_data_retention, v[0])
}

/** When a ChatGPT usage limit resets, as core/llm says it (a time today, else a date and time), in the user's language. */
internal fun resetTime(resources: Resources, resetsAt: Long?, zone: ZoneId = ZoneId.systemDefault(), now: Long = System.currentTimeMillis()): String? {
    val at = resetsAt?.takeIf { it > 0 }?.let(Instant::ofEpochSecond) ?: return null
    val time = at.atZone(zone)
    val sameDay = time.toLocalDate() == Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    // Only Resources here, so the hour follows the language (9:00 AM, 09:00) rather than the phone's 12/24-hour switch.
    return formatDateTime(at.toEpochMilli(), if (sameDay) DateSkeleton.TIME else DateSkeleton.DAY_MONTH_TIME, resources.configuration.locales[0], zone)
}

/** The run's message when the chat no longer fit the model, in the user's language. */
internal fun overflowInWords(resources: Resources, o: ContextOverflowText): String {
    val what = resources.getString(if (o.summarised) R.string.chat_error_overflow_after_summary else R.string.chat_error_overflow, o.model)
    return resources.joinSentences(listOf(what, resources.getString(R.string.chat_error_overflow_next))) + "\n\n" + resources.getString(R.string.chat_error_overflow_provider_said, o.providerSaid)
}

/**
 * The run's error as the banner and Details say it: in the user's language when core gave it as data
 * ([RunFailure.text], [RunFailure.overflow], [RunState.errorNote]) and the error still starts with
 * its English; else as it came. Ids go to the Details table either way ([failureMessageInWords]).
 */
internal fun runErrorInWords(resources: Resources, error: String, failure: RunFailure?, note: RunNote? = null, inWords: Boolean = true): String {
    // The backup setting's sentence core adds after the error (core/data TurnBackups) is worded from the data instead.
    val limit = failure?.backupLimit
    val own = limit?.let { error.replace(BackupLimit.SEPARATOR + it.english, "") } ?: error
    val worded = failure?.overflow?.let { it.english to overflowInWords(resources, it) }
        ?: failure?.text?.let { it.english to llmErrorInWords(resources, it, withIds = !inWords) }
        ?: note?.let { it.english to runNoteInWords(resources, it) }
    val shown = backupsSkippedInWords(
        resources,
        if (worded != null && own.startsWith(worded.first)) worded.second + own.removePrefix(worded.first) else own,
    ).let { text -> limit?.let { text + BackupLimit.SEPARATOR + backupLimitInWords(resources, it) } ?: text }
    return if (inWords) failureMessageInWords(resources, shown) else shown
}

/**
 * The backups a failed run passed over, which core adds after the error ([AgentLoop.BACKUPS_SKIPPED]: "Backup
 * models skipped: Groq (gpt-oss): no vision."), in the user's language; [text] as it is when it doesn't end so.
 */
internal fun backupsSkippedInWords(resources: Resources, text: String): String {
    val at = text.lastIndexOf(AgentLoop.BACKUPS_SKIPPED)
    if (at < 0 || !text.endsWith(".")) return text
    val items = text.substring(at + AgentLoop.BACKUPS_SKIPPED.length, text.length - 1).split("; ")
    return text.substring(0, at) + resources.getString(R.string.chat_run_backups_skipped, skippedModelsInWords(resources, items))
}

/**
 * Backups passed over, each "model: why" as core says it ([dev.locus.core.llm.Fit.reason]), in the user's
 * language: the model's name as it is, the reasons from the chat's words for what a model lacks. An item
 * whose reasons aren't the ones core writes is kept as it came.
 */
internal fun skippedModelsInWords(resources: Resources, items: List<String>): String =
    items.map { item ->
        val cut = item.lastIndexOf(": ")
        val reasons = if (cut > 0) lacksInWords(resources, item.substring(cut + 2)) else null
        if (reasons == null) item else resources.getString(R.string.chat_run_skipped_model, item.substring(0, cut), reasons)
    }.reduce { all, next -> resources.getString(R.string.chat_run_skipped_join, all, next) }

/** [RunFailure.advice] in the user's language: what a repeat or a usage limit probably means, and what to try. */
internal fun failureAdviceInWords(resources: Resources, f: RunFailure): String? = when {
    f.cause == LikelyCause.REQUEST -> {
        val times = if (f.occurrences == 2) resources.getString(R.string.chat_failure_advice_twice) else resources.getQuantityString(R.plurals.chat_failure_advice_times, f.occurrences, f.occurrences)
        val first = if (f.contextLarge) {
            val n = f.contextTokens ?: 0
            resources.getString(R.string.chat_failure_advice_repeat_large, times, if (n >= 1_000) "${n / 1_000}k" else "$n")
        } else {
            resources.getString(R.string.chat_failure_advice_repeat, times)
        }
        val next = resources.getString(
            when {
                f.suggestCompact && f.suggestSwitchModel -> R.string.chat_failure_advice_compact_or_switch
                f.suggestSwitchModel -> R.string.chat_failure_advice_switch
                else -> R.string.chat_failure_advice_details
            },
        )
        resources.joinSentences(listOf(first, next))
    }
    f.cause == LikelyCause.USAGE_LIMIT -> resources.getString(R.string.chat_failure_advice_usage_limit)
    f.repeated && f.cause == LikelyCause.TRANSIENT -> resources.getString(R.string.chat_failure_advice_transient_repeat)
    else -> null
}

// ---- The runner's progress lines and notices --------------------------------------------------------

/** A [RunNote] in the user's language. */
internal fun runNoteInWords(resources: Resources, note: RunNote): String = when (note) {
    RunNote.Summarising -> resources.getString(R.string.chat_run_summarising)
    is RunNote.Compacting -> resources.getString(if (note.overflow) R.string.chat_run_compacting_overflow else R.string.chat_run_compacting)
    is RunNote.Compacted -> resources.getQuantityString(R.plurals.chat_run_compacted, note.messages, note.messages)
    is RunNote.CompactionFailed -> resources.getString(R.string.chat_run_compaction_failed, note.shownReason ?: resources.getString(R.string.chat_run_unknown_error))
    is RunNote.CompactNowFailed -> resources.getString(R.string.chat_run_compact_now_failed, "${note.reason}")
    is RunNote.Retrying -> when {
        note.waitSeconds != null -> resources.getString(
            if (note.dropped) R.string.chat_run_retrying_dropped_wait else R.string.chat_run_retrying_busy_wait,
            note.waitSeconds!!.toInt(),
            note.attempt,
        )
        else -> resources.getString(if (note.dropped) R.string.chat_run_retrying_dropped else R.string.chat_run_retrying_busy, note.attempt)
    }
    RunNote.WaitingForNetwork -> resources.getString(R.string.chat_run_waiting_network)
    is RunNote.FellBack -> {
        val switching = if (note.skipped.isEmpty()) {
            resources.getString(R.string.chat_run_fell_back, note.from, note.to)
        } else {
            resources.getString(R.string.chat_run_fell_back_skipped, note.from, note.to, skippedModelsInWords(resources, note.skipped))
        }
        note.unconfirmed?.let { resources.joinSentences(listOf(switching, resources.getString(R.string.chat_run_not_confirmed, it))) } ?: switching
    }
    is RunNote.Refused -> note.detail?.let { resources.getString(R.string.chat_run_refused_detail, it) } ?: resources.getString(R.string.chat_run_refused)
    is RunNote.StepLimit -> resources.getQuantityString(R.plurals.chat_run_step_limit, note.steps, note.steps)
    is RunNote.ToolLoopStopped -> toolLoopInWords(resources, note.loop)
    is RunNote.BudgetStopped -> resources.joinSentences(listOf(budgetReachedInWords(resources, note.reached), resources.getString(R.string.chat_run_budget_go_on)))
    RunNote.BranchUnfinished -> resources.getString(R.string.chat_run_branch_unfinished)
    RunNote.ClosedMidTask -> resources.getString(R.string.chat_run_closed_mid_task)
    is RunNote.BackgroundRefused -> resources.getString(if (note.helper) R.string.chat_run_background_helper else R.string.chat_run_background_queued)
    RunNote.WakeBudgetSpent -> resources.getString(R.string.chat_run_wake_budget_spent)
    RunNote.ToolGone -> resources.getString(R.string.chat_run_tool_gone)
    RunNote.BusyNotStarted -> resources.getString(R.string.chat_run_busy_not_started)
    is RunNote.CutOff -> resources.getString(if (note.paused) R.string.chat_run_cut_off_paused else R.string.chat_run_cut_off)
    RunNote.NoProvider -> resources.getString(R.string.chat_run_no_provider)
    is RunNote.ProviderNotReady -> note.problem.text.asString(resources)
    is RunNote.CompareFailed -> resources.getString(R.string.chat_run_compare_failed, note.model, note.shownReason ?: resources.getString(R.string.chat_run_unknown_error))
    is RunNote.LessonsSaved ->resources.getQuantityString(R.plurals.chat_run_lessons_saved, note.count, note.count)
    is RunNote.LessonsQueued -> resources.getQuantityString(R.plurals.chat_run_lessons_queued, note.count, note.count)
    is RunNote.PlanRunDone -> resources.getString(R.string.chat_run_plan_run_done, note.model, note.chat)
    is RunNote.PlanRunUnavailable -> resources.getString(
        R.string.chat_run_plan_run_unavailable,
        note.model,
        note.reasonText?.asString(resources)?.lineSequence()?.firstOrNull() ?: note.shownReason ?: resources.getString(R.string.chat_run_unknown_error),
    )
    RunNote.SummarisingFrom -> resources.getString(R.string.chat_run_summarising_from)
    is RunNote.SummariseFailed -> resources.getString(R.string.chat_run_summarise_failed, note.shownReason ?: resources.getString(R.string.chat_run_unknown_error))
    RunNote.SummaryStale -> resources.getString(R.string.chat_run_summary_stale)
    RunNote.SummarySaved -> resources.getString(R.string.chat_run_summary_saved)
    RunNote.TakingOver -> resources.getString(R.string.chat_run_taking_over)
    is RunNote.TookOver -> resources.getString(if (note.message) R.string.chat_run_took_over_message else R.string.chat_run_took_over)
    is RunNote.Rewound -> resources.joinSentences(
        listOfNotNull(
            resources.getString(R.string.chat_run_rewound),
            note.restored.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.chat_run_rewound_restored, it, it) },
            note.skipped.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.chat_run_rewound_skipped, it, it) },
            note.incomplete.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.chat_changes_undo_incomplete, it, it) },
        ),
    )
}

/** Why the run stopped a looping model ([ToolLoop.message]) in the user's language. */
internal fun toolLoopInWords(resources: Resources, loop: ToolLoop): String {
    val id = when (loop.kind) {
        ToolLoop.Kind.REFUSED -> if (loop.unattended) R.plurals.chat_run_tool_loop_refused_task else R.plurals.chat_run_tool_loop_refused
        ToolLoop.Kind.OUTPUT_LIMIT -> if (loop.unattended) R.plurals.chat_run_tool_loop_output_limit_task else R.plurals.chat_run_tool_loop_output_limit
        ToolLoop.Kind.REPEATED -> if (loop.unattended) R.plurals.chat_run_tool_loop_repeated_task else R.plurals.chat_run_tool_loop_repeated
    }
    return resources.getQuantityString(id, loop.count, loop.count, loop.tool)
}

/** [text] in the user's language when [note] is its data, else as it came. */
private fun noteOr(resources: Resources, text: String?, note: RunNote?): String? =
    if (text != null && note != null && note.english == text) runNoteInWords(resources, note) else text

/** The run's notice in the user's language. */
internal fun runNotice(resources: Resources, run: RunState): String? = noteOr(resources, run.notice, run.noticeNote)

/** The run's progress line in the user's language. */
internal fun runProgress(resources: Resources, run: RunState): String = noteOr(resources, run.progress, run.progressNote).orEmpty()

/** "Notion: 40% done, “Reading pages”": how far a connector says its call is, its own words in quotes. */
internal fun serviceProgress(p: ToolProgress): UiText {
    val percent = p.percent
    val said = p.message
    return when {
        percent != null && said != null -> UiText.Res(R.string.chat_live_service_percent_said, p.from, percent, said)
        percent != null -> UiText.Res(R.string.chat_live_service_percent, p.from, percent)
        said != null -> UiText.Res(R.string.chat_live_service_said, p.from, said)
        else -> UiText.Res(R.string.chat_live_service_working, p.from)
    }
}

// ---- Task budget ------------------------------------------------------------------------------------

/** "Paused: reached the 200k-token budget for this task." ([BudgetReached.english]) in the user's language. */
fun budgetReachedInWords(resources: Resources, r: BudgetReached): String =
    resources.getString(if (r.paused) R.string.chat_budget_paused_reached else R.string.chat_budget_stopped_reached, budgetSize(resources, r))

/** "Reached the 200k-token budget for this task.", for the pause card whose title says it paused. */
internal fun budgetReachedSentence(resources: Resources, r: BudgetReached): String =
    resources.getString(R.string.chat_budget_reached, budgetSize(resources, r))

private fun budgetSize(resources: Resources, r: BudgetReached): String = when (r.limit) {
    BudgetLimit.TOKENS -> resources.getString(R.string.chat_budget_size_tokens, RunBudget.compactTokens(r.tokens))
    BudgetLimit.COST -> resources.getString(R.string.chat_budget_size_cost, usdText(resources, r.costUsd))
    BudgetLimit.TIME -> resources.getQuantityString(R.plurals.chat_budget_size_minutes, r.minutes, r.minutes)
}

/** "6m 12s", "45s", "1h 05m" ([dev.locus.core.agent.BudgetText.duration]) in the user's language. */
internal fun durationInWords(resources: Resources, ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return when {
        s < 60 -> resources.getString(R.string.chat_task_time_seconds, s.toInt())
        s < 3600 -> resources.getString(R.string.chat_task_time_minutes_seconds, (s / 60).toInt(), (s % 60).toInt())
        else -> resources.getString(R.string.chat_task_time_hours_minutes, (s / 3600).toInt(), ((s % 3600) / 60).toInt())
    }
}

/** "30m", "1h 05m": a budget's time. */
private fun minutesInWords(resources: Resources, ms: Long): String =
    if (ms < 3_600_000) {
        resources.getString(R.string.chat_task_time_minutes, (ms / 60_000).toInt())
    } else {
        resources.getString(R.string.chat_task_time_hours_minutes, (ms / 3_600_000).toInt(), ((ms % 3_600_000) / 60_000).toInt())
    }

/**
 * The chip beside the context meter ([dev.locus.core.agent.BudgetText.chip]) in the user's language: "~38k / 200k" when
 * part of the spend is Locus's estimate ([BudgetMeter.estimatedTokens]).
 */
internal fun budgetChip(resources: Resources, m: BudgetMeter): String? = when {
    m.tokenLimit != null -> "${approx(m)}${RunBudget.compactTokens(m.tokens)} / ${RunBudget.compactTokens(m.tokenLimit!!)}"
    m.costLimit != null && m.costUsd != null -> "${approx(m)}${usdText(resources, m.costUsd!!)} / ${usdText(resources, m.costLimit!!)}"
    m.timeLimitMs != null -> "${minutesInWords(resources, m.elapsedMs)} / ${minutesInWords(resources, m.timeLimitMs!!)}"
    else -> null
}

/** The chip read aloud ([dev.locus.core.agent.BudgetText.spokenChip]) in the user's language; "about 38k of …" when estimated. */
internal fun budgetSpokenChip(resources: Resources, m: BudgetMeter): String? = when {
    m.tokenLimit != null -> resources.getString(R.string.chat_budget_spoken_tokens, about(resources, m, RunBudget.compactTokens(m.tokens)), RunBudget.compactTokens(m.tokenLimit!!))
    m.costLimit != null && m.costUsd != null -> resources.getString(R.string.chat_budget_spoken_used, about(resources, m, usdText(resources, m.costUsd!!)), usdText(resources, m.costLimit!!))
    m.timeLimitMs != null -> resources.getString(R.string.chat_budget_spoken_used, minutesInWords(resources, m.elapsedMs), minutesInWords(resources, m.timeLimitMs!!))
    else -> null
}

/** The task's limits ([dev.locus.core.agent.BudgetText.limits]) in the user's language; null when it has none. */
internal fun budgetLimits(resources: Resources, m: BudgetMeter): String? = listOfNotNull(
    m.tokenLimit?.let { resources.getString(R.string.chat_budget_tokens_count, RunBudget.compactTokens(it)) },
    m.costLimit?.let { usdText(resources, it) },
    m.timeLimitMs?.let { minutesInWords(resources, it) },
).takeIf { it.isNotEmpty() }?.joinToString(" · ")

/** What the task used ([dev.locus.core.agent.BudgetText.used]) in the user's language; "about 201k tokens · …" when estimated. */
internal fun budgetUsed(resources: Resources, m: BudgetMeter): String = listOfNotNull(
    about(resources, m, resources.getString(R.string.chat_budget_tokens_count, RunBudget.compactTokens(m.tokens))),
    m.costUsd?.let {
        if (m.costCharged == ChargedPart.ALL) usdText(resources, it)
        else resources.getString(if (m.costPartial) R.string.chat_budget_about_or_more else R.string.chat_budget_about, usdText(resources, it, floor = m.costPartial))
    },
    durationInWords(resources, m.elapsedMs),
).joinToString(" · ")

/** That the cost, or part of it, is what OpenRouter charged, for the budget sheet; null when all of it is estimated. */
internal fun budgetChargedNote(resources: Resources, m: BudgetMeter): String? = when {
    m.costUsd == null || m.costCharged == ChargedPart.NONE -> null
    m.costCharged == ChargedPart.ALL -> resources.getString(R.string.chat_budget_cost_charged)
    else -> resources.getString(R.string.chat_budget_cost_part_charged)
}

/** That the cost is a floor because a part of it has no price, or else that it's rough, for the budget sheet; null when neither. */
internal fun budgetPriceNote(resources: Resources, m: BudgetMeter): String? = when {
    m.costUsd == null -> null
    m.costPartial -> resources.getString(R.string.chat_budget_cost_at_least)
    m.costRough -> resources.getString(R.string.chat_budget_cost_rough)
    else -> null
}

/** "About 12k of these tokens are Locus's estimate, …", for the budget sheet; null when every figure was reported. */
internal fun budgetEstimatedNote(resources: Resources, m: BudgetMeter): String? =
    m.estimatedTokens.takeIf { it > 0 }?.let { resources.getString(R.string.chat_budget_tokens_estimated, RunBudget.compactTokens(it)) }

/** "~" before the chip's figure when part of the spend is Locus's estimate (#858). */
private fun approx(m: BudgetMeter) = if (m.estimatedTokens > 0) "~" else ""

/** [figure] as "about [figure]" when part of the spend is Locus's estimate (#858). */
private fun about(resources: Resources, m: BudgetMeter, figure: String) =
    if (m.estimatedTokens > 0) resources.getString(R.string.chat_budget_about, figure) else figure

// ---- Task receipts ----------------------------------------------------------------------------------

/** "Done", "Stopped by you"… ([TaskReceipts.outcomeLabel]) in the user's language. */
internal fun receiptOutcomeLabel(resources: Resources, r: TaskReceipt): String = resources.getString(
    when (r.outcome) {
        TaskOutcome.DONE -> R.string.chat_receipt_outcome_done
        TaskOutcome.STOPPED -> if (r.detail == null) R.string.chat_receipt_outcome_stopped_by_you else R.string.chat_receipt_outcome_stopped
        TaskOutcome.BUDGET -> R.string.chat_receipt_outcome_budget
        TaskOutcome.FAILED -> R.string.chat_receipt_outcome_failed_label
        TaskOutcome.REFUSED -> R.string.chat_receipt_outcome_refused
        TaskOutcome.STEP_LIMIT -> R.string.chat_receipt_outcome_step_limit
        TaskOutcome.INTERRUPTED -> R.string.chat_receipt_outcome_interrupted
        TaskOutcome.TOOL_LOOP -> R.string.chat_receipt_outcome_stopped
        TaskOutcome.PARKED -> if (r.waiting) R.string.chat_receipt_outcome_parked else R.string.chat_receipt_outcome_parked_before
    },
)

/** The outcome with its reason ([TaskReceipts.outcomeLine]); the reason is the run's own (stored) words. */
internal fun receiptOutcomeLine(resources: Resources, r: TaskReceipt): String {
    val detail = r.detail?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()?.removeSuffix(".")
        ?.removePrefix("Stopped: ")?.removePrefix("Paused: ")
    return if (detail.isNullOrEmpty()) receiptOutcomeLabel(resources, r) else resources.getString(R.string.chat_receipt_outcome_failed, receiptOutcomeLabel(resources, r), detail)
}

/** [cost]'s amount: "≈$0.04" for an estimate, "$0.04" for what was charged. */
internal fun costAmount(resources: Resources, cost: ReceiptCost): String =
    if (cost.charged == ChargedPart.ALL) usdText(resources, cost.usd) else usdEstimate(resources, cost.usd, cost.partial)

/** "≈$0.04", or "cost unknown" ([TaskReceipts.costLabel]); null with no requests. */
internal fun receiptCost(resources: Resources, r: TaskReceipt): String? {
    if (r.tokens.requests == 0) return null
    val c = r.cost ?: return resources.getString(R.string.chat_receipt_cost_unknown_short)
    return costAmount(resources, c)
}

/** "tests passed", "build failed" ([TaskReceipts.checksLabel]); null when nothing was checked. */
internal fun receiptChecks(resources: Resources, r: TaskReceipt): String? =
    worstEnd(r.checkEnds)?.let { (kind, state) -> resources.getString(checkPhrase(kind, state)) }

/** "tests passed", "build failed"; "checks …" for lint and type checks, and for more than one [kind] together (null). */
internal fun checkPhrase(kind: Verification.Kind?, state: CheckState): Int = when (kind) {
    Verification.Kind.TEST -> testsPhrase(state)
    Verification.Kind.BUILD -> buildPhrase(state)
    else -> checksPhrase(state)
}

private fun testsPhrase(state: CheckState): Int = when (state) {
    CheckState.FAILED -> R.string.chat_receipt_tests_failed
    CheckState.TIMED_OUT -> R.string.chat_receipt_tests_timed_out
    CheckState.UNCLEAR -> R.string.chat_receipt_tests_finished
    CheckState.OUTDATED -> R.string.chat_receipt_tests_outdated
    CheckState.MAYBE_OUTDATED, CheckState.PASSED -> R.string.chat_receipt_tests_passed
}

private fun buildPhrase(state: CheckState): Int = when (state) {
    CheckState.FAILED -> R.string.chat_receipt_build_failed
    CheckState.TIMED_OUT -> R.string.chat_receipt_build_timed_out
    CheckState.UNCLEAR -> R.string.chat_receipt_build_finished
    CheckState.OUTDATED -> R.string.chat_receipt_build_outdated
    CheckState.MAYBE_OUTDATED, CheckState.PASSED -> R.string.chat_receipt_build_passed
}

private fun checksPhrase(state: CheckState): Int = when (state) {
    CheckState.FAILED -> R.string.chat_receipt_checks_failed
    CheckState.TIMED_OUT -> R.string.chat_receipt_checks_timed_out
    CheckState.UNCLEAR -> R.string.chat_receipt_checks_finished
    CheckState.OUTDATED -> R.string.chat_receipt_checks_outdated
    CheckState.MAYBE_OUTDATED, CheckState.PASSED -> R.string.chat_receipt_checks_passed
}

/** "2 passed · 1 failed" ([TaskReceipts.checksDetail]). */
internal fun receiptChecksDetail(resources: Resources, r: TaskReceipt): String = listOfNotNull(
    r.checks.count { it.confirmed }.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.chat_receipt_checks_passed_count, it, it) },
    r.checks.count { it.outdated }.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.chat_receipt_checks_outdated_count, it, it) },
    r.checks.count { it.passed == true && it.uncertain }.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.chat_receipt_checks_unclear_count, it, it) },
    r.checks.count { it.passed == false }.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.chat_receipt_checks_failed_count, it, it) },
    r.checks.count { it.passed == null }.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.chat_receipt_checks_timed_out_count, it, it) },
).joinToString(" · ")

/**
 * A plan-run receipt's Plan row (docs/design/plan-run.md): what the task that proposed the plan cost and which models
 * wrote it, "≈$0.21 · claude-opus-5-5". Null when the task didn't carry out an approved plan.
 */
internal fun receiptPlan(resources: Resources, r: TaskReceipt): String? {
    val plan = r.plan ?: return null
    val cost = if (plan.requests == 0) null else plan.cost?.let { costAmount(resources, it) } ?: resources.getString(R.string.chat_receipt_cost_unknown_short)
    return listOfNotNull(cost, plan.models.takeIf { it.isNotEmpty() }?.joinToString(" · ") { ModelNames.short(it) }).joinToString(" · ").ifEmpty { null }
}

/** Planning and running together, "≈$0.25" ([TaskReceipts.withPlanCost]); null without a plan or any known price. */
internal fun receiptPlanTotal(resources: Resources, r: TaskReceipt): String? =
    dev.locus.core.agent.TaskReceipts.withPlanCost(r)?.let { costAmount(resources, it) }

/** Each model once, with its role ([TaskReceipts.modelsLabel]). */
internal fun receiptModels(resources: Resources, r: TaskReceipt): String? = r.models.takeIf { it.isNotEmpty() }?.joinToString(" · ") { m ->
    val name = ModelNames.short(m.name)
    when (m.kind) {
        ReceiptModel.Kind.CHAT -> name
        ReceiptModel.Kind.BACKUP -> resources.getString(R.string.chat_receipt_model_backup, name, "${m.standingInFor}")
        ReceiptModel.Kind.HELPER -> resources.getString(R.string.chat_receipt_model_helper, name)
        ReceiptModel.Kind.REVIEWER -> resources.getString(R.string.chat_receipt_model_reviewer, name)
        ReceiptModel.Kind.SUMMARY -> resources.getString(R.string.chat_receipt_model_summary, name)
    }
}

/** "120k in · 8.2k out · 64% cached" ([TaskReceipts.tokensLabel]). */
internal fun receiptTokens(resources: Resources, r: TaskReceipt): String = listOfNotNull(
    resources.getString(R.string.chat_reply_meta_in, RunBudget.compactTokens(r.tokens.input)),
    resources.getString(R.string.chat_reply_meta_out, RunBudget.compactTokens(r.tokens.output)),
    r.tokens.cachedPercent?.let { resources.getString(R.string.chat_reply_meta_cached, it) },
    r.tokens.estimated.takeIf { it > 0 }?.let { resources.getString(R.string.chat_receipt_tokens_estimated, RunBudget.compactTokens(it)) },
).joinToString(" · ")

/** Each helper with its cost and model ([TaskReceipts.helpersLabel]). */
internal fun receiptHelpers(resources: Resources, r: TaskReceipt, separator: String = "; "): String? {
    if (r.helperRuns.isEmpty()) return r.helpers.takeIf { it.isNotEmpty() }?.joinToString(", ")
    return r.helperRuns.joinToString(separator) { h ->
        val cost = h.cost?.let { costAmount(resources, it) }
        val model = h.model?.let { ModelNames.short(it) }
        when {
            cost != null && model != null -> resources.getString(R.string.chat_receipt_helper_cost_model, h.label, cost, model)
            cost != null -> resources.getString(R.string.chat_receipt_helper_cost, h.label, cost)
            model != null -> resources.getString(R.string.chat_receipt_helper_model, h.label, model)
            else -> h.label
        }
    }
}

/** "Locus asked it to finish 2 open items" ([TaskReceipts.completionCheckLabel]). */
internal fun receiptCompletionCheck(resources: Resources, r: TaskReceipt): String? =
    r.completionCheck?.let { n -> resources.getQuantityString(R.plurals.chat_receipt_completion_items, n, n) }

/** The outside content a task read, each kind in the user's language. */
internal fun receiptOutside(resources: Resources, r: TaskReceipt): String = resources.wordList(
    r.outsideContent.map { label -> TaskReceipts.OutsideSource.ofLabel(label)?.let { resources.getString(outsideWords(it)) } ?: label },
)

private fun outsideWords(source: TaskReceipts.OutsideSource): Int = OUTSIDE_WORDS.getValue(source)

/** Every source has its words (RunTextUiTest checks each). */
private val OUTSIDE_WORDS = mapOf(
    TaskReceipts.OutsideSource.WEB_SEARCH to R.string.chat_receipt_source_web_search,
    TaskReceipts.OutsideSource.WEB_PAGES to R.string.chat_receipt_source_web_pages,
    TaskReceipts.OutsideSource.WIKIPEDIA to R.string.chat_receipt_source_wikipedia,
    TaskReceipts.OutsideSource.CONNECTORS to R.string.chat_receipt_source_connectors,
    TaskReceipts.OutsideSource.EMAIL to R.string.chat_receipt_source_email,
    TaskReceipts.OutsideSource.GITHUB to R.string.chat_receipt_source_github,
    TaskReceipts.OutsideSource.COMMAND_OUTPUT to R.string.chat_receipt_source_command_output,
    TaskReceipts.OutsideSource.REMOTE_MACHINES to R.string.chat_receipt_source_remote_machines,
    TaskReceipts.OutsideSource.HELPER_REPORTS to R.string.chat_receipt_source_helper_reports,
    TaskReceipts.OutsideSource.MEMORY_NOTES to R.string.chat_receipt_source_memory_notes,
    TaskReceipts.OutsideSource.QUOTED_REPLIES to R.string.chat_receipt_source_quoted_replies,
    TaskReceipts.OutsideSource.EARLIER_CHATS to R.string.chat_receipt_source_earlier_chats,
    TaskReceipts.OutsideSource.FILES to R.string.chat_receipt_source_files,
    TaskReceipts.OutsideSource.RECORDINGS to R.string.chat_receipt_source_recordings,
)

/**
 * The receipt in one line ([TaskReceipts.summary]) in the user's language:
 * "Done · 4m 12s · 3 files · tests passed · 2 approvals · ≈$0.04". Without [checks] where they stand on their own beside it.
 */
internal fun receiptSummary(resources: Resources, r: TaskReceipt): String = listOfNotNull(
    receiptOutcomeLabel(resources, r),
    durationInWords(resources, r.durationMs),
    r.files.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.chat_receipt_summary_files, it, it) },
    receiptChecks(resources, r),
    r.workflow?.takeIf { it.checks.isNotEmpty() }?.let { w -> resources.getQuantityString(R.plurals.chat_receipt_summary_workflow_checks, w.checks.size, w.passed, w.checks.size) },
    r.approvals.asked.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.chat_receipt_summary_approvals, it, it) },
    r.approvals.blocked.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.chat_receipt_summary_blocked, it, it) },
    receiptCost(resources, r),
).joinToString(" · ")

// ---- On-device speed --------------------------------------------------------------------------------

/** Under an on-device reply ([OnDeviceFormat.turnLine]): "GPU · ≈18 tok/s · prefill ≈240 tok/s". */
internal fun speedLine(resources: Resources, speed: TurnSpeed): String? {
    val decode = speed.decodePerSecond ?: return null
    val estimate = !speed.measured
    return buildString {
        append(speed.backend.name).append(" · ").append(OnDeviceFormat.rate(decode, estimate))
        speed.prefillPerSecond?.let { append(" · ").append(resources.getString(R.string.chat_reply_meta_prefill, OnDeviceFormat.rate(it, estimate))) }
    }
}
