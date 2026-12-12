package com.bandprobe.health

/**
 * Buzz the band when another app posts a notification (for now: Instagram messages).
 * The phone decides; the band only gets the same 9/2 vibrate command as "Find band", never
 * any text. Pure logic, so it can be unit-tested without Android.
 */
object AppAlerts {
    const val INSTAGRAM = "com.instagram.android"

    /** What [shouldBuzz] needs from a posted notification. Nothing of its text. */
    data class Posted(
        val pkg: String,
        val channelId: String?,
        val category: String?,
        val hasMessagingStyle: Boolean,
        val groupSummary: Boolean,
        val ongoing: Boolean,
    )

    /** Quiet hours, the same as live heart rate's night pause. */
    const val QUIET_FROM = 22
    const val QUIET_UNTIL = 8

    /** At most one buzz in this time, so a burst of messages buzzes once. */
    const val COOLDOWN_MS = 20_000L

    fun quiet(hour: Int) = hour >= QUIET_FROM || hour < QUIET_UNTIL

    /** A direct message, not a like, comment, follow or live alert. */
    fun isMessage(p: Posted): Boolean =
        p.category == "msg" || p.hasMessagingStyle || p.channelId?.contains("direct", ignoreCase = true) == true

    sealed class Decision(val text: String) {
        object Buzz : Decision("buzz")
        class Skip(why: String) : Decision("skip: $why")
    }

    fun decide(p: Posted, s: HealthSettings, hour: Int, nowMs: Long, lastBuzzMs: Long): Decision = when {
        p.pkg != INSTAGRAM || !s.buzzInstagram -> Decision.Skip("off")
        p.groupSummary -> Decision.Skip("group summary")
        p.ongoing -> Decision.Skip("ongoing (upload or call)")
        s.buzzMessagesOnly && !isMessage(p) -> Decision.Skip("not a message")
        s.buzzQuietNight && quiet(hour) -> Decision.Skip("quiet hours")
        nowMs - lastBuzzMs < COOLDOWN_MS -> Decision.Skip("buzzed < ${COOLDOWN_MS / 1000} s ago")
        else -> Decision.Buzz
    }
}
