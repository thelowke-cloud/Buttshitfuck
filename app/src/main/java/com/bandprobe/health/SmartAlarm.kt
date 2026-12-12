package com.bandprobe.health

import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.LocalTime

/**
 * One phone-driven smart alarm: wake at the latest at [hour]:[minute], or earlier within
 * [window] minutes once the band's minute log shows you moving (lighter sleep). [window] 0 is
 * a plain alarm at the time. The band itself only gets 9/2 vibrate and 9/0 level, as in the
 * "Hard-to-ignore wake-up".
 */
data class SmartAlarmConfig(
    val enabled: Boolean = false,
    val hour: Int = 7,
    val minute: Int = 0,
    val window: Int = 30,
    val days: Set<DayOfWeek> = DayOfWeek.entries.take(5).toSet(),
) {
    val time: LocalTime get() = LocalTime.of(hour, minute)
}

object SmartAlarm {
    val WINDOWS = listOf(0, 15, 30, 45)

    /**
     * Light-sleep signal: at least [NEED] of the last [LOOK] minutes with movement ≥ [MOVE].
     * On the first recorded night (band stages vs its 2/19 minute log) this was true in about
     * 15 % of light-sleep minutes against 6–7 % in deep and REM, and never while lying awake
     * before falling asleep: a weak but real hint, the usual one for movement-based alarms.
     */
    const val MOVE = 2
    const val NEED = 2
    const val LOOK = 5

    /** How often the minute log is read during the window. */
    const val CHECK_MS = 2 * 60_000L

    /** Wake-up gives up after this long without being dismissed. */
    const val MAX_WAKE_MS = 10 * 60_000L

    /** The next time the alarm is due (its latest wake time) after [now], or null if off. */
    fun nextTarget(now: LocalDateTime, c: SmartAlarmConfig): LocalDateTime? {
        if (!c.enabled || c.days.isEmpty()) return null
        for (d in 0..7) {
            val t = now.toLocalDate().plusDays(d.toLong()).atTime(c.time)
            if (t.dayOfWeek in c.days && t.isAfter(now)) return t
        }
        return null
    }

    fun windowStart(target: LocalDateTime, c: SmartAlarmConfig): LocalDateTime = target.minusMinutes(c.window.toLong())

    /**
     * [minutes] are raw 2/19 values of one day (index = minute of day); [now] is the current
     * minute of day, which is still being written, so the [LOOK] minutes before it are used.
     * 0 = no data (not worn), never counted as movement.
     */
    fun moving(minutes: IntArray, now: Int): Boolean {
        val from = (now - LOOK).coerceAtLeast(0)
        var n = 0
        for (m in from until now.coerceAtMost(minutes.size)) {
            val v = minutes[m]
            if (v != 0 && (v and 0x7F) >= MOVE) n++
        }
        return n >= NEED
    }

    fun encodeDays(days: Set<DayOfWeek>): String = days.sortedBy { it.value }.joinToString(",") { it.value.toString() }
    fun decodeDays(s: String?): Set<DayOfWeek>? =
        s?.split(',')?.mapNotNull { it.trim().toIntOrNull()?.takeIf { v -> v in 1..7 }?.let(DayOfWeek::of) }?.toSet()
}
