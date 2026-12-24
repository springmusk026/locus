package dev.locus.core.model

/** The tools that ask the phone's Clock app for a timer or an alarm (docs/design/phone-integrations.md, "Timers and alarms"). */
object ClockTools {
    const val TIMER = "device_timer"
    const val ALARM = "device_alarm"

    val ALL: Set<String> = setOf(TIMER, ALARM)

    /** Android's own limit for a timer (AlarmClock.EXTRA_LENGTH, "1 to 86400 (24 hours)"). */
    const val MAX_TIMER_SECONDS = 86_400
}
