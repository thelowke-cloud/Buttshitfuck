package com.bandprobe.health

/**
 * Screen-time nudges and the power nap: pure logic, unit-tested without Android.
 * The band only gets 9/2 vibrate (and 9/0 level through the wake-up), as everywhere else.
 */
object ScreenTime {
    /** A foreground change from Android's usage events: [pkg] came to the front, or the screen went off (pkg null). */
    data class Event(val timeMs: Long, val pkg: String?, val foreground: Boolean)

    /** Leaving the watched apps for less than this (a reply in WhatsApp, a lock and unlock) doesn't end the session. */
    const val BREAK_MS = 2 * 60_000L

    /** After the first nudge, another one every this many minutes while you keep going. */
    const val REPEAT_MIN = 5

    val LIMITS = listOf(10, 15, 20, 30, 45, 60, 90)

    /**
     * Start of the current session in any of [watched] (switching between them continues it),
     * or null if none of them is in front now.
     */
    fun sessionStart(events: List<Event>, watched: Set<String>): Long? {
        var start: Long? = null
        var inFront = false
        var lastEnd: Long? = null
        for (e in events.sortedBy { it.timeMs }) {
            val isWatched = e.pkg != null && e.pkg in watched
            if (e.foreground && isWatched) {
                if (!inFront) {
                    if (start == null || lastEnd == null || e.timeMs - lastEnd > BREAK_MS) start = e.timeMs
                    inFront = true
                }
            } else if (e.foreground || e.pkg == null || isWatched) {
                // Another app in front, the screen off, or a watched app went to the background.
                if (inFront) { inFront = false; lastEnd = e.timeMs }
            }
        }
        return if (inFront) start else null
    }

    /** How many nudges are due after [minutes] in the session: the first at [limit], then every [REPEAT_MIN]. */
    fun nudgesDue(minutes: Long, limit: Int): Int =
        if (minutes < limit) 0 else 1 + ((minutes - limit) / REPEAT_MIN).toInt()

    /** Nudge n (1-based) gets stronger: 1, 2, 3 buzzes, then 3 buzzes and a long one. */
    fun buzzesFor(n: Int): Int = n.coerceIn(1, 3)
    fun longBuzzFor(n: Int): Boolean = n >= 4

    /** Phone in bed: from [curfew] (minute of day) until 05:00. */
    fun inCurfew(minuteOfDay: Int, curfew: Int): Boolean {
        if (curfew < 0) return false
        val end = 5 * 60
        return if (curfew > end) minuteOfDay >= curfew || minuteOfDay < end else minuteOfDay in curfew until end
    }

    /** Screen on this long during the curfew before the first nudge; then every [CURFEW_REPEAT_MIN]. */
    const val CURFEW_GRACE_MIN = 5
    const val CURFEW_REPEAT_MIN = 10
    val CURFEWS = listOf(-1, 22 * 60 + 30, 23 * 60, 23 * 60 + 30, 0, 30)

    fun encode(s: Set<String>) = s.sorted().joinToString(",")
    fun decode(s: String?): Set<String> = s?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()
}

/**
 * Power nap: wakes you [length] minutes after you fall asleep, judged from the band's
 * minute-by-minute movement log (2/19): the first run of [ONSET_STILL] worn minutes with
 * movement below [STILL_BELOW]. If that never happens, the nap ends [FALL_ASLEEP_MAX]
 * minutes after the planned time.
 */
object PowerNap {
    val LENGTHS = listOf(10, 15, 20, 25, 30, 45, 60, 90)
    const val ONSET_STILL = 5
    const val STILL_BELOW = 2
    const val FALL_ASLEEP_MAX = 20
    const val CHECK_MS = 60_000L

    /**
     * Minute of day the nap sleep started, or null: [minutes] are a day's raw 2/19 values,
     * [from] the minute the nap was started, [now] the current minute (still being written).
     */
    fun onset(minutes: IntArray, from: Int, now: Int): Int? {
        var run = 0
        for (m in from until now.coerceAtMost(minutes.size)) {
            val v = minutes[m]
            if (v != 0 && (v and 0x7F) < STILL_BELOW) run++ else run = 0
            if (run >= ONSET_STILL) return m - ONSET_STILL + 1
        }
        return null
    }

    /** When to wake: [length] after the onset, else at the latest [length] + [FALL_ASLEEP_MAX] after the start. */
    fun wakeAt(startMinute: Int, onset: Int?, length: Int): Int =
        if (onset != null) onset + length else startMinute + length + FALL_ASLEEP_MAX
}
