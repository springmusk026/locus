package dev.locus.core.data.device

import dev.locus.core.agent.ApprovalPreview
import dev.locus.core.agent.ObjectSchema
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.int
import dev.locus.core.agent.str
import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import dev.locus.core.model.ApprovalValue
import dev.locus.core.model.ClockTools
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonObject
import java.time.DayOfWeek
import java.util.Locale

/** What Locus asks the phone's Clock app for ([PhoneIntents.clock]). */
sealed interface ClockRequest {
    val label: String

    data class Timer(val seconds: Int, override val label: String = "") : ClockRequest

    /** [days]: the days it repeats on; empty for once. */
    data class Alarm(val hour: Int, val minute: Int, val days: List<DayOfWeek> = emptyList(), override val label: String = "") : ClockRequest
}

/** What Android says about handing a request to another app: only whether one took it, never what it did with it. */
enum class AppAnswer { ASKED, NO_APP, NOT_ON_SCREEN }

/**
 * device_timer and device_alarm: Clock is asked to start them without its own screen, so Locus is where the user
 * is asked, when somebody has to be (docs/design/phone-integrations.md, "Timers and alarms"). Asked for in the
 * user's own chat they run at once. After outside content taint asks (the tools are OUTWARD), a scheduled or
 * triggered run proposes ([dev.locus.core.agent.Proposals]), and a helper's call asks ([mustConfirmText]).
 */
internal abstract class ClockTool(private val ask: suspend (ClockRequest) -> AppAnswer) : Tool {
    override val risk = ToolRisk.WRITE
    override val defaultPolicy = ToolPolicy.ALLOW

    /** The request [args] make, or a [ToolException] saying what's wrong with them. */
    protected abstract fun request(args: JsonObject): ClockRequest

    /** The request as the approval card and the result name it. */
    protected abstract fun line(args: JsonObject): ApprovalLineText

    protected abstract fun asked(request: ClockRequest): String

    override fun describe(args: JsonObject) = describeText(args).english

    override fun describeText(args: JsonObject) = line(args)

    // A helper's task was written by the agent, not by the user, so nobody asked for this in plain words.
    override suspend fun mustConfirmText(args: JsonObject): ApprovalLineText? =
        if ((currentCoroutineContext()[ToolCallContext]?.depth ?: 0) > 0) ApprovalLineText(ApprovalPhrase.REASON_CLOCK_HELPER) else null

    override suspend fun precheck(args: JsonObject): String? = try {
        request(args)
        null
    } catch (e: ToolException) {
        e.message
    }

    /** Clock shows the label beside the timer or alarm, so the card shows it too. The line says the time in words. */
    override suspend fun preview(args: JsonObject): ApprovalPreview {
        val title = ApprovalLineText(ApprovalPhrase.ROW_TITLE)
        val row = label(args).takeIf { it.isNotEmpty() }?.let { ApprovalPreview.Row(title.english, it, labelText = title) }
        return ApprovalPreview(listOfNotNull(row), says = setOf("seconds", "hour", "minute", "days", "label"))
    }

    override suspend fun execute(args: JsonObject): ToolResult {
        val request = request(args)
        return when (ask(request)) {
            AppAnswer.ASKED -> ToolResult(
                "${asked(request)} Android doesn't say whether Clock did it, so tell the user you asked Clock, never that it is set, " +
                    "running or will ring. If Clock opened its own screen, the user finishes it there. The chat shows an Open Clock button.",
            )
            AppAnswer.NO_APP -> ToolResult.error("No clock app on this phone takes timers and alarms from other apps, so nothing was set.")
            AppAnswer.NOT_ON_SCREEN -> ToolResult.error(
                "Locus is in the background, so Android doesn't let it ask Clock now. Nothing was set. Ask the user to open Locus and try again.",
            )
        }
    }

    protected fun label(args: JsonObject): String = args.str("label").orEmpty().filter { it >= ' ' }.trim().take(MAX_LABEL)

    private companion object {
        const val MAX_LABEL = 100
    }
}

internal class TimerTool(ask: suspend (ClockRequest) -> AppAnswer) : ClockTool(ask) {
    override val spec = ToolSpec(
        ClockTools.TIMER,
        "Ask the phone's Clock app to start a timer. Most clock apps start it at once, without a tap.",
        ObjectSchema()
            .integer("seconds", "Length in seconds, 1 to ${ClockTools.MAX_TIMER_SECONDS} (24 hours).", required = true)
            .string("label", "Label.", required = false)
            .build(),
    )

    override fun line(args: JsonObject) =
        ApprovalLineText(ApprovalPhrase.ASK_CLOCK_TIMER, ApprovalValue.Length((args.int("seconds") ?: 0).coerceAtLeast(0)))

    override fun request(args: JsonObject): ClockRequest {
        val seconds = args.int("seconds") ?: throw ToolException("seconds must be the timer's length as a whole number of seconds.")
        val problem = when {
            seconds < 1 -> "A timer needs at least 1 second."
            seconds > ClockTools.MAX_TIMER_SECONDS ->
                "A timer can be at most 24 hours (${ClockTools.MAX_TIMER_SECONDS} seconds). For a later time use device_alarm or remind_me."
            else -> null
        }
        if (problem != null) throw ToolException(problem)
        return ClockRequest.Timer(seconds, label(args))
    }

    override fun asked(request: ClockRequest) = "Asked Clock for a timer of ${ApprovalValue.Length((request as ClockRequest.Timer).seconds).english}."
}

internal class AlarmTool(ask: suspend (ClockRequest) -> AppAnswer) : ClockTool(ask) {
    override val spec = ToolSpec(
        ClockTools.ALARM,
        "Ask the phone's Clock app to set an alarm at the next time the clock shows this hour and minute. Most clock apps set it at once, without a tap.",
        ObjectSchema()
            .integer("hour", "0–23.", required = true)
            .integer("minute", "0–59.", required = true)
            .string("label", "Alarm label.", required = false)
            .string("days", "Only to repeat every week: the days, like mon,wed,fri.", required = false)
            .build(),
    )

    override fun line(args: JsonObject): ApprovalLineText {
        val time = time(args.int("hour") ?: 0, args.int("minute") ?: 0)
        val days = runCatching { days(args) }.getOrDefault(emptyList())
        return if (days.isEmpty()) ApprovalLineText(ApprovalPhrase.ASK_CLOCK_ALARM, time)
        else ApprovalLineText(ApprovalPhrase.ASK_CLOCK_ALARM_DAYS, time, ApprovalValue.Days(days))
    }

    override fun request(args: JsonObject): ClockRequest {
        val hour = args.int("hour")?.takeIf { it in 0..LAST_HOUR } ?: throw ToolException("hour must be a whole number from 0 to 23.")
        val minute = args.int("minute")?.takeIf { it in 0..LAST_MINUTE } ?: throw ToolException("minute must be a whole number from 0 to 59.")
        return ClockRequest.Alarm(hour, minute, days(args), label(args))
    }

    override fun asked(request: ClockRequest): String {
        val alarm = request as ClockRequest.Alarm
        val repeat = if (alarm.days.isEmpty()) "" else ", repeating on ${ApprovalValue.Days(alarm.days).english}"
        return "Asked Clock for an alarm at ${time(alarm.hour, alarm.minute)}$repeat."
    }

    private fun time(hour: Int, minute: Int) = String.format(Locale.ROOT, "%02d:%02d", hour, minute)

    private fun days(args: JsonObject): List<DayOfWeek> = args.str("days").orEmpty().split(',', ' ', ';')
        .map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
        .map { word ->
            DayOfWeek.entries.firstOrNull { word.length >= 2 && it.name.lowercase(Locale.ROOT).startsWith(word) }
                ?: throw ToolException("days takes days like mon,wed,fri; \"$word\" isn't one.")
        }.distinct().sorted()

    private companion object {
        const val LAST_HOUR = 23
        const val LAST_MINUTE = 59
    }
}
