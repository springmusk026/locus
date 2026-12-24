package dev.locus.feature.chat

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.int
import dev.locus.core.data.device.PhoneIntents
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.asString
import dev.locus.core.llm.LlmJson
import dev.locus.core.model.ApprovalValue
import dev.locus.core.model.ClockTools
import kotlinx.serialization.json.JsonObject
import java.util.Calendar
import java.util.Locale

/** Whether this step handed Clock a timer or an alarm. What Clock did with it, Android doesn't say. */
internal val ChatItem.ToolCall.askedClock: Boolean
    get() = name in ClockTools.ALL && result != null && !result.isError

/**
 * Under a step that asked Clock for a timer or an alarm (docs/design/phone-integrations.md, "Timers and alarms"):
 * how long or for when, that only Clock knows whether it's set, and Open Clock to look.
 */
@Composable
internal fun ClockStepAction(item: ChatItem.ToolCall, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val feedback = Locus.feedback
    val noClock = stringResource(R.string.chat_clock_none)
    val asked = clockRequestText(context, item, LocalResources.current.configuration.locales[0])
    val note = stringResource(R.string.chat_clock_unconfirmed)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        SupportingText(if (asked == null) note else "$asked · $note", maxLines = Int.MAX_VALUE)
        LocusChip(
            stringResource(R.string.chat_clock_open),
            icon = LocusIcons.Clock,
            onClick = { if (!openClock(context, item.name)) feedback.show(noClock, Tone.Caution) },
        )
    }
}

/** "10 minutes" or "7:05 AM", from the call's arguments; null when they can't be read. */
internal fun clockRequestText(context: Context, item: ChatItem.ToolCall, locale: Locale): String? {
    val args = runCatching { LlmJson.parseToJsonElement(item.argumentsJson) as JsonObject }.getOrNull() ?: return null
    return if (item.name == ClockTools.TIMER) {
        args.int("seconds")?.takeIf { it > 0 }?.let { ApprovalValue.Length(it).asString(locale) }
    } else {
        val at = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, args.int("hour") ?: 0)
            set(Calendar.MINUTE, args.int("minute") ?: 0)
        }
        DateFormat.getTimeFormat(context).format(at.time)
    }
}

/** Opens Clock on its timers or alarms; false when no app can. */
private fun openClock(context: Context, tool: String): Boolean = try {
    context.startActivity(PhoneIntents.openClock(tool).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}
