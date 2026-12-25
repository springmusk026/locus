package dev.locus.feature.tasks

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.data.outbox.DeliveryState
import dev.locus.core.data.outbox.DeliveryStatus
import dev.locus.core.data.outbox.OutboxError
import dev.locus.core.data.outbox.RetryResult
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SettingsLink
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.color
import dev.locus.core.designsystem.onContainer
import dev.locus.core.model.SettingsDestination
import java.time.Instant
import java.time.ZoneId

/*
 * A task's results that didn't reach the user's reach-me channels at first (docs/design/reach-me-channels.md,
 * "Outbox"): the line under its name and the delivery box on its opened row. Apart from the run's own state: the
 * run went fine, only the message to ntfy or Telegram didn't.
 */

/** "Telegram", "Telegram and ntfy", "Telegram and 2 more": the names stay as they are. */
internal fun channelsText(channels: List<String>): UiText = when (channels.size) {
    0 -> UiText.Plain("")
    1 -> UiText.Plain(channels.single())
    2 -> UiText.Res(R.string.tasks_delivery_channels_two, channels[0], channels[1])
    else -> UiText.Plural(R.plurals.tasks_delivery_channels_more, channels.size - 1, channels[0], channels.size - 1)
}

/**
 * The line under the task's name while a result isn't delivered, in place of its status line; null once it was
 * ([DeliveryState.DELIVERED] shows only on the opened row). [at] is when it's tried again, formatted.
 */
internal fun deliveryLine(status: DeliveryStatus, at: String?): UiText? = when (status.state) {
    DeliveryState.QUEUED -> UiText.Res(R.string.tasks_delivery_line_queued, at.orEmpty())
    DeliveryState.SENDING -> UiText.Res(R.string.tasks_delivery_line_sending, channelsText(status.channels))
    DeliveryState.GAVE_UP -> UiText.Res(R.string.tasks_delivery_line_gave_up)
    DeliveryState.DELIVERED -> null
}

/** What happened, at the top of the delivery box. */
internal fun deliveryTitle(status: DeliveryStatus): UiText {
    val channels = channelsText(status.channels)
    return when (status.state) {
        DeliveryState.QUEUED -> UiText.Res(R.string.tasks_delivery_title_queued, channels)
        DeliveryState.SENDING -> UiText.Res(R.string.tasks_delivery_line_sending, channels)
        DeliveryState.GAVE_UP -> UiText.Plural(R.plurals.tasks_delivery_title_gave_up, status.attempts, channels, status.attempts)
        DeliveryState.DELIVERED -> UiText.Res(R.string.tasks_delivery_title_delivered, channels)
    }
}

/** The tone of [state]'s line and title: given up is critical, waiting a caution, the rest calm. */
internal fun deliveryTone(state: DeliveryState): Tone = when (state) {
    DeliveryState.GAVE_UP -> Tone.Critical
    DeliveryState.QUEUED -> Tone.Caution
    DeliveryState.SENDING -> Tone.Brand
    DeliveryState.DELIVERED -> Tone.Live
}

/** A row's error: Locus's own ([OutboxError]) in the app's language; a channel's words as they came. */
internal fun deliveryErrorText(error: String): UiText = when (OutboxError.of(error)) {
    OutboxError.CHANNEL_REMOVED -> UiText.Res(R.string.tasks_delivery_error_channel_removed)
    OutboxError.SEND_FAILED -> UiText.Res(R.string.tasks_delivery_error_send_failed)
    null -> UiText.Plain(error)
}

/**
 * How the retry time at [at] is formatted ([DateUtils] flags): the time alone today, with the weekday on another day
 * ("Tue 09:00"), as the sheet's next runs are.
 */
internal fun retryTimeFlags(at: Long, now: Long, zone: ZoneId): Int {
    val sameDay = Instant.ofEpochMilli(at).atZone(zone).toLocalDate() == Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    return DateUtils.FORMAT_SHOW_TIME or if (sameDay) 0 else DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY
}

/** [at] as the delivery line and box say it, in the phone's 12- or 24-hour format ([retryTimeFlags]). */
internal fun retryTimeText(context: Context, at: Long, now: Long, zone: ZoneId): String =
    DateUtils.formatDateTime(context, at, retryTimeFlags(at, now, zone))

/** The message after Retry, and its tone. */
internal fun deliveryRetryMessage(event: TaskEvent.DeliveryRetried): Pair<UiText, Tone> = when (val result = event.result) {
    RetryResult.Delivered -> UiText.Res(R.string.tasks_delivery_retry_delivered, event.title) to Tone.Live
    is RetryResult.Failed -> UiText.Res(R.string.tasks_delivery_retry_failed, deliveryErrorText(result.error)) to Tone.Critical
    RetryResult.Offline -> UiText.Res(R.string.tasks_delivery_retry_offline) to Tone.Neutral
    RetryResult.Nothing -> UiText.Res(R.string.tasks_delivery_retry_nothing) to Tone.Neutral
}

/** [deliveryLine]'s [text] in the row's meta slot: with a spinner while it sends, like a run in progress. */
@Composable
internal fun DeliveryMetaLine(status: DeliveryStatus, text: UiText) {
    val tone = deliveryTone(status.state)
    // Text in a tone takes its on-container shade, which keeps its contrast on the row (as StatusLine does).
    val color = if (tone == Tone.Brand) MaterialTheme.colorScheme.primary else tone.onContainer()
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (status.state == DeliveryState.SENDING) InlineSpinner(Modifier.padding(end = Spacing.xs), size = IconSize.small, color = color)
        Text(
            text.asString(),
            style = LocusType.rowSupporting,
            color = color,
            // Two lines: beside the switch, one would cut off the retry time, which is what the line is for.
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The delivery box on an opened task, styled like its last result: "Result delivery", what happened, when it's tried
 * again, the channel's last error, and Retry while it waits or was given up (off while it sends).
 */
@Composable
internal fun DeliveryBlock(status: DeliveryStatus, at: String?, onRetry: () -> Unit) {
    val tone = deliveryTone(status.state)
    Column(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.subtleFill), MaterialTheme.shapes.medium)
            // The Retry button brings its own touch-target padding; without it the box ends like the last-result box.
            .padding(start = Spacing.md, top = Spacing.md, end = Spacing.md, bottom = if (status.state == DeliveryState.DELIVERED) Spacing.md else Spacing.xs),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            InlineIcon(tone)
            SupportingText(stringResource(R.string.tasks_delivery_label), style = LocusType.chip)
        }
        Text(
            deliveryTitle(status).asString(),
            style = LocusType.rowSupporting,
            color = if (tone == Tone.Brand || tone == Tone.Live) MaterialTheme.colorScheme.onSurface else tone.onContainer(),
        )
        if (status.state == DeliveryState.QUEUED && at != null) SupportingText(stringResource(R.string.tasks_delivery_next, at))
        status.lastError?.takeIf { it.isNotBlank() && status.state != DeliveryState.DELIVERED }?.let {
            SupportingText(deliveryErrorText(it).asString(), maxLines = 3)
            // The message names the page a channel is set up on.
            if (OutboxError.of(it) == OutboxError.CHANNEL_REMOVED) SettingsLink(SettingsDestination.Integrations)
        }
        if (status.state != DeliveryState.DELIVERED) {
            val sending = status.state == DeliveryState.SENDING
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                RowAction(
                    stringResource(if (sending) R.string.tasks_row_action_sending else R.string.tasks_row_action_retry_delivery),
                    LocusIcons.Regenerate,
                    enabled = !sending,
                    onClick = onRetry,
                )
            }
        }
    }
}

/** The box's small mark: a spinner while it sends, else an icon in its tone. */
@Composable
private fun InlineIcon(tone: Tone) {
    val icon = when (tone) {
        Tone.Live -> LocusIcons.Check
        Tone.Critical -> LocusIcons.Error
        else -> LocusIcons.Send
    }
    Icon(
        icon,
        contentDescription = null,
        tint = if (tone == Tone.Brand) MaterialTheme.colorScheme.primary else tone.color(),
        modifier = Modifier.padding(end = Spacing.xs).size(IconSize.small),
    )
}
