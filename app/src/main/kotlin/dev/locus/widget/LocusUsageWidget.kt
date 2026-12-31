package dev.locus.widget

import android.content.Context
import android.content.Intent
import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.LocalSize
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.ColumnScope
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.text.FontWeight
import androidx.glance.semantics.contentDescription
import androidx.glance.semantics.semantics
import dagger.hilt.android.EntryPointAccessors
import dev.locus.LaunchActions
import dev.locus.MainActivity
import dev.locus.R
import dev.locus.core.data.widget.UsageWidgetModel
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.WidgetSizes
import dev.locus.feature.analytics.limits.LimitWords
import kotlinx.coroutines.flow.first

/**
 * The usage widget (docs/design/android-bridge.md, "The usage widget"): today's estimated spend (or tokens)
 * across every provider, as Insights counts it, then, as the widget grows, today's tokens and requests, the
 * last seven days as bars, the running task's use of its budget, and the tightest plan or provider limit. A tap
 * opens Usage & limits. Text and plain
 * coloured boxes only (no bitmaps, nothing for Android 17's widget memory limit to count), no periodic
 * updates: [LocusWidgetUpdater] pushes it when the figures change, while one is placed.
 */
class LocusUsageWidget : GlanceAppWidget() {
    // Composed for each size the launcher reports, so a bigger widget shows more ([WidgetLayout.usage]).
    override val sizeMode: SizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val feed = EntryPointAccessors.fromApplication(context, WidgetEntryPoint::class.java).widgetFeed()
        // Load before composing, so the widget never flashes an empty state.
        val initial = feed.usage.first()
        val open = insightsIntent(context)
        provideContent {
            val model by feed.usage.collectAsState(initial)
            GlanceTheme(colors = WidgetPalette) { UsageContent(context, model, open) }
        }
    }

    private companion object {
        /** Usage & limits: these figures, the limit line's source and a way on to Insights. */
        fun insightsIntent(context: Context): Intent = Intent(context, MainActivity::class.java)
            .setAction(LaunchActions.USAGE_LIMITS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }
}

/** The usage widget's content: the figure, large, then what fits ([WidgetLayout.usage]). Red only at a limit, whose line then says so. */
@Composable
internal fun UsageContent(context: Context, model: UsageWidgetModel, open: Intent) {
    val colors = GlanceTheme.colors
    val res = context.resources
    val size = LocalSize.current
    val width = size.width.value - 2 * WidgetSizes.side.value
    val figure = UsageWords.figure(res, model.figure)
    val large = linesOf(context, figure, WidgetSizes.headlineText, width) == 1
    val figureText = if (large) WidgetSizes.headlineText else WidgetSizes.headlineSmallText
    val limitText = model.limit?.let { LimitWords.headline(context, it, System.currentTimeMillis()) }
    val plan = WidgetLayout.usage(
        size.height.value, textScale(context), model.tokens != null, model.bars.isNotEmpty(), model.task != null,
        limitLines = limitText?.let { linesOf(context, it, WidgetSizes.lineText, width) } ?: 0,
        figureLines = linesOf(context, figure, figureText, width),
    )
    val critical = plan.limit && model.limit?.let(LimitWords::headlineTone) == Tone.Critical
    val state = if (critical) WidgetState.STOPPED else WidgetState.NEUTRAL
    WidgetSurface(state, GlanceModifier.clickable(actionStartActivity(open))) {
        if (plan.note) WidgetText(UsageWords.note(res, model.note), colors.onSurfaceVariant)
        WidgetText(figure, colors.onSurface, figureText, plan.figureLines, FontWeight.Bold)
        val today = todayLines(res, model, plan)
        if (today.isNotEmpty()) WidgetText(today.joinToString("\n"), colors.onSurfaceVariant, maxLines = today.size)
        // The tightest plan or provider limit (docs/design/usage-limits.md).
        limitText?.takeIf { plan.limit }?.let { WidgetText(it, state.words(), maxLines = plan.limitLines) }
        model.task?.takeIf { plan.taskLines > 0 }?.let { task ->
            Spacer(GlanceModifier.height(Spacing.sm))
            WidgetText(UsageWords.task(res, task), colors.primary, maxLines = plan.taskLines)
        }
        if (plan.strip) WeekStrip(res, model, plan.stripHeight.dp)
    }
}

/** Today's tokens and requests, a line each, for one text: Glance allows at most ten children in a column. */
private fun todayLines(res: Resources, model: UsageWidgetModel, plan: WidgetLayout.Usage): List<String> = listOfNotNull(
    model.tokens?.takeIf { plan.tokens }?.let { UsageWords.tokens(res, it) },
    model.requests.takeIf { plan.requests && it > 0 }?.let { UsageWords.requests(res, it) },
)

/** The week at the widget's end: its bars, and their total in words. */
@Composable
private fun ColumnScope.WeekStrip(res: Resources, model: UsageWidgetModel, height: Dp) {
    Spacer(GlanceModifier.defaultWeight())
    Week(model.bars, height, res.getString(R.string.widget_usage_week_description))
    Spacer(GlanceModifier.height(Spacing.xxs))
    WidgetText(UsageWords.week(res, model.week), GlanceTheme.colors.onSurfaceVariant)
}

/** The last seven days as bars, today last and in the accent colour: plain coloured boxes, no bitmaps. */
@Composable
private fun Week(bars: List<Float>, height: Dp, description: String) {
    val colors = GlanceTheme.colors
    val span = height - WidgetSizes.barMin
    Row(
        GlanceModifier.fillMaxWidth().height(height).semantics { contentDescription = description },
        verticalAlignment = Alignment.Bottom,
    ) {
        bars.forEachIndexed { i, fraction ->
            Box(GlanceModifier.defaultWeight().fillMaxHeight().padding(horizontal = WidgetSizes.barGap / 2), contentAlignment = Alignment.BottomCenter) {
                Box(
                    GlanceModifier.fillMaxWidth().height(WidgetSizes.barMin + span * fraction.coerceIn(0f, 1f)).cornerRadius(WidgetSizes.barCorner)
                        .background(if (i == bars.lastIndex) colors.primary else colors.primaryContainer),
                ) {}
            }
        }
    }
}

/**
 * Android starts this by name from the manifest (app/r8-kept-names.txt). Placing the first usage widget
 * or removing the last one turns the updater's figures on or off, so nothing is computed for a widget
 * that isn't there.
 */
class LocusUsageWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = LocusUsageWidget()

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        EntryPointAccessors.fromApplication(context, WidgetEntryPoint::class.java).widgetUpdater().usagePlaced(true)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        EntryPointAccessors.fromApplication(context, WidgetEntryPoint::class.java).widgetUpdater().usagePlaced(false)
    }
}
