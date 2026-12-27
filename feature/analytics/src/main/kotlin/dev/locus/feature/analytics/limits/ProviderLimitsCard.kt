package dev.locus.feature.analytics.limits

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.CodeFont
import dev.locus.core.data.repository.CostEstimate
import dev.locus.core.data.usage.BalanceView
import dev.locus.core.data.usage.LimitHit
import dev.locus.core.data.usage.ProviderLimitsRow
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.KeyValueRow
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.MeterSize
import dev.locus.core.designsystem.ProviderBadge
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.compactCount
import dev.locus.core.designsystem.usdEstimate
import dev.locus.core.llm.ChatGptErrors
import dev.locus.feature.analytics.R

/**
 * One provider on Usage & limits: Locus's spend on it in the last 30 days, then its own balance, the rate limits its
 * last response stated, and the last limit it hit. The ChatGPT plan says where its usage is shown instead.
 */
@Composable
internal fun ProviderLimitsCard(row: ProviderLimitsRow, pricesOn: Boolean, now: Long, name: String, modifier: Modifier = Modifier) {
    CardGroup(modifier) {
        val spend = spendText(row.spend, pricesOn)
        // At large font sizes the amount joins the line under the name instead of squeezing it.
        val stacked = largeFont()
        ListRow(
            title = name,
            subtitle = if (stacked) "$spend · ${usageLine(row)}" else usageLine(row),
            leading = { ProviderBadge(name, row.baseUrl, onDevice = false) },
            trailing = if (stacked) null else ({ Text(spend, style = LocusType.rowTitle.copy(fontFamily = CodeFont.family), maxLines = 1, softWrap = false) }),
            subtitleMaxLines = Int.MAX_VALUE,
            titleMaxLines = 2,
        )
        Column(Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            row.hit?.let { HitLine(it, row.plan, now) }
            when {
                row.plan -> PlanNote()
                row.balance is BalanceView.Known -> BalanceBlock(row.balance as BalanceView.Known, name, now)
                // A server on the user's own network has no balance to speak of.
                !row.baseUrl.trim().startsWith("http://", ignoreCase = true) -> SupportingText(stringResource(R.string.limits_balance_unsupported, name))
            }
            row.rateLimits?.let { RateBlock(it, now) }
        }
    }
}

@Composable
private fun usageLine(row: ProviderLimitsRow): String = if (row.requests == 0) {
    stringResource(R.string.limits_no_use)
} else {
    stringResource(R.string.limits_usage_line, compactCount(row.tokens), pluralStringResource(R.plurals.limits_requests, row.requests, row.requests))
}

@Composable
private fun spendText(spend: CostEstimate, pricesOn: Boolean): String {
    val res = LocalContext.current.resources
    return when {
        spend.requests == 0 -> if (pricesOn) dev.locus.core.designsystem.usdText(res, 0.0) else "—"
        spend.unknown || !pricesOn && spend.charged == 0 -> stringResource(R.string.limits_spend_unknown)
        spend.allCharged -> dev.locus.core.designsystem.usdText(res, spend.usd)
        else -> usdEstimate(res, spend.usd, spend.partial)
    }
}

/** "Limit reached at 9:10 · resets 14:00", in the critical tone. */
@Composable
private fun HitLine(hit: LimitHit, plan: Boolean, now: Long) {
    val context = LocalContext.current
    val at = dev.locus.core.designsystem.formatDateTime(hit.at, dev.locus.core.designsystem.DateSkeleton.TIME)
    val text = listOfNotNull(
        stringResource(if (plan) R.string.limits_reached_at else R.string.limits_refused_at, at),
        hit.resetsAt?.takeIf { it > now }?.let { stringResource(R.string.limits_resets, LimitWords.resetTime(context, it, now)) },
    ).joinToString(" · ")
    KeyValueRow(stringResource(R.string.limits_limit_label), text, tone = Tone.Critical, dense = true)
}

/** The ChatGPT plan: OpenAI shares no usage figures with other apps; its own page has them. */
@Composable
private fun PlanNote() {
    val uri = LocalUriHandler.current
    SupportingText(stringResource(R.string.limits_plan_note))
    TextButton(onClick = { uri.openUri(ChatGptErrors.USAGE_URL) }) {
        Icon(LocusIcons.OpenExternal, contentDescription = null, Modifier.padding(end = Spacing.sm))
        Text(stringResource(R.string.limits_plan_open))
    }
}

/** The balance: its lines, or checking, or why it couldn't be read; with its time. */
@Composable
private fun BalanceBlock(view: BalanceView.Known, name: String, now: Long) {
    val context = LocalContext.current
    val state = view.state
    val reading = state.reading
    reading?.let { b -> BalanceWords.lines(context, b, now).forEach { Line(it) } }
    when {
        state.checking -> Checking(stringResource(R.string.limits_balance_checking))
        reading == null && state.problem == null -> SupportingText(stringResource(R.string.limits_balance_not_checked))
    }
    val note = listOfNotNull(
        reading?.let { LimitWords.asOf(context, it.asOf, now) },
        state.problem?.let { BalanceWords.problem(context, it, name) },
    ).joinToString(" · ")
    if (note.isNotEmpty()) SupportingText(note)
}

/** The rate limits the last response stated, with when it came. */
@Composable
private fun RateBlock(reading: dev.locus.core.llm.RateLimitReading, now: Long) {
    val context = LocalContext.current
    val lines = BalanceWords.rateLines(context, reading, now)
    if (lines.isEmpty()) return
    SupportingText(stringResource(R.string.limits_rate_title, LimitWords.asOf(context, reading.at, now)), Modifier.padding(top = Spacing.sm), style = LocusType.label)
    lines.forEach { Line(it) }
}

@Composable
private fun Line(line: BalanceLine) {
    KeyValueRow(line.label, line.value, tone = Tone.Critical.takeIf { line.critical }, dense = true)
    line.fraction?.let { used ->
        val tone = when {
            used >= 1f || line.critical -> Tone.Critical
            used >= CAUTION_FROM -> Tone.Caution
            else -> Tone.Brand
        }
        Meter(used, tone = tone, size = MeterSize.Small, contentDescription = stringResource(R.string.limits_meter_description, line.label))
    }
}

private const val CAUTION_FROM = 0.8f

/** Whether text is large enough (150% and up) that a row's trailing amount should move under its title. */
@Composable
internal fun largeFont(): Boolean = androidx.compose.ui.platform.LocalDensity.current.fontScale >= LARGE_FONT

private const val LARGE_FONT = 1.5f

@Composable
internal fun Checking(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        InlineSpinner(size = IconSize.small)
        SupportingText(text, style = LocusType.rowSupporting)
    }
}
