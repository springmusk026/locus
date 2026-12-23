package dev.locus.core.data.tasks

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The local date a run due at [planned] was planned for, at [minuteOfDay], in whichever zone it was planned. Only the
 * instant is stored ([TaskTimes]), not the zone, so the zone is worked out from it:
 *
 * - It reads as [minuteOfDay] in [zone]: its date here. The phone hasn't moved, or moved to the same offset.
 * - It is [minuteOfDay] in [zone] on its date here moved past a skipped hour (02:30 planned as 03:30): that date.
 * - Else it was planned in another zone, whose offset then was [minuteOfDay] minus the instant's minute of the day
 *   in UTC, give or take whole days: its date at that offset. A Sunday 22:00 in New York is Monday 04:00 in Paris,
 *   and still Sunday's run. A time planned in a skipped hour there reads as the offset before the jump, which
 *   gives the right date too, since that is how [TaskTiming.at] moved it.
 *
 * Offsets run from -12:00 to +14:00, so a few readings fit two offsets a day apart: -11:00 and +13:00, and -10:00
 * and +14:00. This takes -10:00 up to but not including +14:00, which puts New Zealand's summer, Tonga and Samoa
 * (+13:00) and Hawaii (-10:00) on the right day. A run planned at -11:00 (American Samoa, Niue) or +14:00 (Kiribati's
 * Line Islands) reads a day off, unless the phone is still at that offset.
 */
internal fun plannedDay(minuteOfDay: Int, planned: Instant, zone: ZoneId): LocalDate {
    val here = planned.atZone(zone)
    val day = here.toLocalDate()
    return if (here.hour * MINUTES_PER_HOUR + here.minute == minuteOfDay || TaskTiming.at(day, minuteOfDay, zone).toInstant() == planned) {
        day
    } else {
        planned.atOffset(plannedOffset(minuteOfDay, planned)).toLocalDate()
    }
}

/** The offset at which [planned] reads as [minuteOfDay], from -10:00 up to but not including +14:00 (see [plannedDay]). */
private fun plannedOffset(minuteOfDay: Int, planned: Instant): ZoneOffset {
    val utcMinute = Math.floorMod(Math.floorDiv(planned.epochSecond, SECONDS_PER_MINUTE), TaskTiming.DAY_MINUTES)
    val ahead = Math.floorMod(minuteOfDay - utcMinute, TaskTiming.DAY_MINUTES)
    val offset = if (ahead >= EASTMOST_MINUTES) ahead - TaskTiming.DAY_MINUTES else ahead
    return ZoneOffset.ofTotalSeconds((offset * SECONDS_PER_MINUTE).toInt())
}

private const val MINUTES_PER_HOUR = 60
private const val SECONDS_PER_MINUTE = 60L

/** +14:00: an offset this far east reads as the one a day earlier, -10:00 (see [plannedDay]). */
private const val EASTMOST_MINUTES = 14 * 60L
