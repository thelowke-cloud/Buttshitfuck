package com.bandprobe.health

/**
 * Buzz the band when another app posts a notification. The phone decides; the band only gets
 * the same 9/2 vibrate command as "Find band", never any text. Pure logic, so it can be
 * unit-tested without Android.
 */
object AppAlerts {
    const val INSTAGRAM = "com.instagram.android"

    /** Apps offered in the list when installed (others can be added). */
    val KNOWN: List<Pair<String, String>> = listOf(
        INSTAGRAM to "Instagram",
        "com.whatsapp" to "WhatsApp",
        "com.whatsapp.w4b" to "WhatsApp Business",
        "com.facebook.orca" to "Messenger",
        "org.telegram.messenger" to "Telegram",
        "org.thoughtcrime.securesms" to "Signal",
        "com.snapchat.android" to "Snapchat",
        "com.discord" to "Discord",
        "com.google.android.apps.messaging" to "Messages (SMS)",
        "com.samsung.android.messaging" to "Samsung Messages",
        "com.google.android.gm" to "Gmail",
        "com.zhiliaoapp.musically" to "TikTok",
    )

    /** Buzz patterns: count of short buzzes. Calls have their own long pattern. */
    val PATTERNS = listOf(1, 2, 3)
    const val BUZZ_MS = 600L
    const val GAP_MS = 350L
    const val CALL_ON_MS = 1_500L
    const val CALL_OFF_MS = 1_000L
    const val CALL_MAX_MS = 45_000L

    /** What [decide] needs from a posted notification. Nothing of its text. */
    data class Posted(
        val pkg: String,
        val channelId: String?,
        val category: String?,
        val hasMessagingStyle: Boolean,
        val groupSummary: Boolean,
        val ongoing: Boolean,
        /** False when the phone's Do Not Disturb would hide this one. */
        val passesDnd: Boolean = true,
        /** Android 12+ CallStyle type (1 incoming, 2 ongoing, 3 screening), 0 = none. */
        val callType: Int = 0,
        val fullScreen: Boolean = false,
    )

    /** Quiet hours, the same as live heart rate's night pause. */
    const val QUIET_FROM = 22
    const val QUIET_UNTIL = 8

    /** At most one buzz per app in this time, so a burst of messages buzzes once. */
    const val COOLDOWN_MS = 20_000L

    fun quiet(hour: Int) = hour >= QUIET_FROM || hour < QUIET_UNTIL

    /** A message (chat, SMS, e-mail), not a like, comment, follow or live alert. */
    fun isMessage(p: Posted): Boolean =
        p.category == "msg" || p.category == "email" || p.hasMessagingStyle ||
            listOf("direct", "message", "chat").any { p.channelId?.contains(it, ignoreCase = true) == true }

    /** A phone ringing: the dialer's call notification, before it is answered. */
    fun isIncomingCall(p: Posted): Boolean =
        p.category == "call" && (p.callType == 1 || (p.callType == 0 && p.fullScreen))

    sealed class Decision(val text: String) {
        /** Buzz [count] short times. */
        class Buzz(val count: Int) : Decision("buzz ×$count")
        object Ring : Decision("ring until answered")
        class Skip(why: String) : Decision("skip: $why")
    }

    fun decide(p: Posted, s: HealthSettings, hour: Int, nowMs: Long, lastBuzzMs: Long): Decision {
        val call = isIncomingCall(p)
        val count = s.appBuzz[p.pkg]
        return when {
            call && !s.buzzCalls -> Decision.Skip("calls off")
            !call && count == null -> Decision.Skip("app off")
            s.buzzFollowDnd && !p.passesDnd -> Decision.Skip("Do Not Disturb")
            s.buzzQuietNight && quiet(hour) -> Decision.Skip("quiet hours")
            call -> Decision.Ring
            p.groupSummary -> Decision.Skip("group summary")
            p.ongoing -> Decision.Skip("ongoing (upload, call or music)")
            s.buzzMessagesOnly && !isMessage(p) -> Decision.Skip("not a message")
            nowMs - lastBuzzMs < COOLDOWN_MS -> Decision.Skip("buzzed < ${COOLDOWN_MS / 1000} s ago")
            else -> Decision.Buzz(count!!.coerceIn(1, 3))
        }
    }

    /** "pkg=2,pkg=1" in the preferences. */
    fun encode(m: Map<String, Int>): String = m.entries.joinToString(",") { "${it.key}=${it.value}" }
    fun decode(s: String?): Map<String, Int> =
        s?.split(',')?.mapNotNull { e ->
            val k = e.substringBefore('=').trim()
            val v = e.substringAfter('=', "").trim().toIntOrNull()
            if (k.isEmpty() || v == null) null else k to v.coerceIn(1, 3)
        }?.toMap().orEmpty()
}
