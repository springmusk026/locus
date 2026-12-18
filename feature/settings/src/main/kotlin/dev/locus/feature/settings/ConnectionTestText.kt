package dev.locus.feature.settings

import android.content.res.Resources
import dev.locus.core.designsystem.compactCount
import dev.locus.core.llm.CheckOutcome
import dev.locus.core.llm.CheckResult
import dev.locus.core.llm.ConnectionCheck
import dev.locus.core.llm.ConnectionProblem
import dev.locus.core.llm.ConnectionTest
import dev.locus.core.model.AzureEndpoint
import dev.locus.core.model.ProviderConfig

internal val CHECK_TITLES = mapOf(
    ConnectionCheck.CONNECTION to R.string.settings_models_test_check_connection,
    ConnectionCheck.STREAMING to R.string.settings_models_test_check_streaming,
    ConnectionCheck.USAGE to R.string.settings_models_test_check_usage,
    ConnectionCheck.TOOLS to R.string.settings_models_test_check_tools,
)

private val PASS_TEXT = mapOf(
    ConnectionCheck.CONNECTION to R.string.settings_models_test_pass_connection,
    ConnectionCheck.STREAMING to R.string.settings_models_test_pass_streaming,
    ConnectionCheck.USAGE to R.string.settings_models_test_pass_usage,
    ConnectionCheck.TOOLS to R.string.settings_models_test_pass_tools,
)

/** The problems whose sentence takes no value. */
private val PROBLEM_TEXT = mapOf(
    ConnectionProblem.WRONG_URL to R.string.settings_models_test_wrong_url,
    ConnectionProblem.UNREACHABLE to R.string.settings_models_test_unreachable,
    ConnectionProblem.MODEL_NOT_FOUND to R.string.settings_models_test_model_not_found,
    ConnectionProblem.QUOTA to R.string.settings_models_test_quota,
    ConnectionProblem.RATE_LIMITED to R.string.settings_models_test_rate_limited,
    ConnectionProblem.CUT_OFF to R.string.settings_models_test_cut_off,
    ConnectionProblem.NOT_STREAMED to R.string.settings_models_test_not_streamed,
    ConnectionProblem.NO_USAGE to R.string.settings_models_test_no_usage,
    ConnectionProblem.TOOLS_UNSUPPORTED to R.string.settings_models_test_tools_unsupported,
    ConnectionProblem.TOOL_NOT_CALLED to R.string.settings_models_test_tool_not_called,
    ConnectionProblem.TOOL_ARGS_INVALID to R.string.settings_models_test_tool_args_invalid,
    ConnectionProblem.OUT_OF_TOKENS to R.string.settings_models_test_out_of_tokens,
)

/** [result]'s line for the check's row, in the app's language; [config] is the provider tested. */
internal fun CheckResult.text(r: Resources, config: ProviderConfig): String = when (outcome) {
    CheckOutcome.SKIPPED -> r.getString(R.string.settings_models_test_skipped)
    CheckOutcome.PASS -> passText(r)
    CheckOutcome.FAIL -> problemText(r, config)
}

private fun CheckResult.passText(r: Resources): String {
    val u = usage
    return if (check == ConnectionCheck.USAGE && u != null) {
        r.getString(R.string.settings_models_test_pass_usage_counts, compactCount(r, (u.input + u.cacheRead + u.cacheWrite).toLong()), compactCount(r, u.output.toLong()))
    } else {
        r.getString(PASS_TEXT.getValue(check))
    }
}

private fun CheckResult.problemText(r: Resources, config: ProviderConfig): String = when (val p = problem ?: ConnectionProblem.OTHER) {
    // Azure keys live on the resource's Keys and Endpoint page; others in the provider's account.
    ConnectionProblem.WRONG_KEY -> r.getString(if (AzureEndpoint.isAzure(config.baseUrl)) R.string.settings_models_test_wrong_key_azure else R.string.settings_models_test_wrong_key)
    ConnectionProblem.TIMEOUT -> (ConnectionTest.TIMEOUT_MS / MS_PER_SECOND).toInt().let { r.getQuantityString(R.plurals.settings_models_test_timeout, it, it) }
    ConnectionProblem.OTHER -> otherText(r)
    else -> r.getString(PROBLEM_TEXT.getValue(p))
}

private fun CheckResult.otherText(r: Resources): String {
    val said = detail?.takeIf { it.isNotBlank() }
    return when {
        status != null && said != null -> r.getString(R.string.settings_models_test_other_status_detail, status, said)
        status != null -> r.getString(R.string.settings_models_test_other_status, status)
        else -> r.getString(R.string.settings_models_test_other, said ?: r.getString(R.string.settings_models_test_other_unknown))
    }
}

private const val MS_PER_SECOND = 1_000L
