package dev.locus.widget

import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.dp
import androidx.glance.Button
import androidx.glance.ButtonDefaults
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
import androidx.glance.layout.Column
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.semantics.semantics
import androidx.glance.text.FontWeight
import androidx.glance.text.TextStyle
import androidx.compose.runtime.collectAsState
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.locus.LaunchActions
import dev.locus.MainActivity
import dev.locus.R
import dev.locus.core.data.agent.OpenChatLink
import dev.locus.core.data.widget.WidgetFeed
import dev.locus.core.data.widget.WidgetModel
import dev.locus.core.data.widget.WidgetTone
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.WidgetSizes
import kotlinx.coroutines.flow.first
import java.time.ZoneId

/**
 * The Locus home-screen widget (docs/design/android-bridge.md): the agent's status line, the latest
 * scheduled run (its title and time, then as much of its answer as fits), the next run while idle, and
 * an Ask Locus button that opens home's ask bar.
 *
 * It only opens Locus. Tapping the status while an approval or question waits opens that chat in the
 * app; nothing is approved, denied or answered from the home screen. Locus's own palette, light and
 * dark, amber only while something waits for the user; no bitmaps (only vectors), so it stays far below Android 17's widget bitmap memory limit.
 */
class LocusWidget : GlanceAppWidget() {
    // Composed for each size the launcher reports (usually portrait and landscape), so the answer gets as
    // many lines as fit ([WidgetLayout.status]); text and a vector only, so each composition is cheap.
    override val sizeMode: SizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val feed = EntryPointAccessors.fromApplication(context, WidgetEntryPoint::class.java).widgetFeed()
        // Load before composing, so the widget never flashes an empty state.
        val initial = feed.state.first()
        val ask = askIntent(context)
        provideContent {
            val model by feed.state.collectAsState(initial)
            GlanceTheme(colors = WidgetPalette) { StatusContent(context, model, ask, openIntent(context, model.status.chatId)) }
        }
    }

    private companion object {
        /** Home with the ask bar focused, as the quick settings tile does. */
        fun askIntent(context: Context): Intent = Intent(context, MainActivity::class.java)
            .setAction(LaunchActions.ASK)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

        /** Locus, on [chatId] when one is waiting or working (with the token only Locus's own intents carry). */
        fun openIntent(context: Context, chatId: String?): Intent {
            val intent = Intent(context, MainActivity::class.java)
                .setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            return if (chatId != null) OpenChatLink.attach(context, intent, chatId) else intent
        }
    }
}

/** The status widget's content: the status, the next and the latest run as they fit ([WidgetLayout.status]), and Ask Locus. */
@Composable
internal fun StatusContent(context: Context, model: WidgetModel, ask: Intent, open: Intent) {
    val colors = GlanceTheme.colors
    val res = context.resources
    val size = LocalSize.current
    val state = if (model.status.tone == WidgetTone.WAITING) WidgetState.WAITING else WidgetState.NEUTRAL
    val title = WidgetWords.status(res, model.status.says)
    val lines = linesOf(context, title, WidgetSizes.titleText, titleWidth(size.width.value))
    val plan = WidgetLayout.status(size.height.value, textScale(context), model.run != null, model.next != null, lines)
    val now = System.currentTimeMillis()
    val zone = ZoneId.systemDefault()
    val is24Hour = DateFormat.is24HourFormat(context)
    WidgetSurface(state) {
        Column(GlanceModifier.fillMaxWidth().defaultWeight().clickable(actionStartActivity(open))) {
            WidgetTitle(title, state, plan.titleLines, plan.smallTitle, lit = model.status.tone == WidgetTone.WORKING)
            model.next?.takeIf { plan.next }?.let { next ->
                Spacer(GlanceModifier.height(Spacing.xxs))
                WidgetText(WidgetWords.next(res, next, WidgetWords.time(res, next.at, now, zone, is24Hour)), colors.primary)
            }
            model.run?.takeIf { plan.runLines > 0 }?.let { run ->
                Spacer(GlanceModifier.height(Spacing.xs))
                if (plan.runLabel) WidgetText(WidgetWords.runLabel(res, run, WidgetWords.time(res, run.at, now, zone, is24Hour)), colors.onSurfaceVariant)
                WidgetText(WidgetWords.runText(res, run), colors.onSurface, maxLines = plan.runLines)
            }
        }
        Spacer(GlanceModifier.height(Spacing.sm))
        // A real button: a screen reader says so, and it's rounded before Android 12 too.
        Button(
            text = res.getString(R.string.widget_ask),
            onClick = actionStartActivity(ask),
            modifier = GlanceModifier.fillMaxWidth().height(plan.button.dp).cornerRadius(WidgetSizes.button / 2),
            style = TextStyle(fontSize = WidgetSizes.buttonText, fontWeight = FontWeight.Medium),
            colors = ButtonDefaults.buttonColors(backgroundColor = colors.primary, contentColor = colors.onPrimary),
            maxLines = 1,
        )
    }
}

/**
 * Android starts this by name from the manifest (app/r8-kept-names.txt). Placing the first status widget
 * or removing the last one turns the updater's work for it on or off, so nothing is computed for a widget
 * that isn't there.
 */
class LocusWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = LocusWidget()

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        EntryPointAccessors.fromApplication(context, WidgetEntryPoint::class.java).widgetUpdater().statusPlaced(true)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        EntryPointAccessors.fromApplication(context, WidgetEntryPoint::class.java).widgetUpdater().statusPlaced(false)
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface WidgetEntryPoint {
    fun widgetFeed(): WidgetFeed

    fun needsYouWidgetFeed(): dev.locus.core.data.widget.NeedsYouWidgetFeed

    fun widgetUpdater(): LocusWidgetUpdater
}
