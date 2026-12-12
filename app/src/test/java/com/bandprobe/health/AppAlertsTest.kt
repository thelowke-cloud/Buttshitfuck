package com.bandprobe.health

import com.bandprobe.health.AppAlerts.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppAlertsTest {
    private val on = HealthSettings(appBuzz = mapOf(AppAlerts.INSTAGRAM to 2, "com.whatsapp" to 1))
    private val dm = AppAlerts.Posted(AppAlerts.INSTAGRAM, "ig_direct", "msg", true, false, false)
    private val like = AppAlerts.Posted(AppAlerts.INSTAGRAM, "ig_likes", "social", false, false, false)
    private val call = AppAlerts.Posted("com.google.android.dialer", "incoming", "call", false, false, true, callType = 1)
    private val noon = 12
    private val t = 1_000_000L

    private fun d(p: AppAlerts.Posted, s: HealthSettings = on, hour: Int = noon, last: Long = 0) = AppAlerts.decide(p, s, hour, t, last)
    private fun buzzes(x: Decision) = (x as? Decision.Buzz)?.count

    @Test fun eachAppHasItsPattern() {
        assertEquals(2, buzzes(d(dm)))
        assertEquals(1, buzzes(d(dm.copy(pkg = "com.whatsapp", channelId = "individual_chat_defaults_3"))))
    }

    @Test fun offByDefaultAndOtherAppsIgnored() {
        assertTrue(d(dm, HealthSettings()) is Decision.Skip)
        assertTrue(d(dm.copy(pkg = "com.example.game")) is Decision.Skip)
    }

    @Test fun likesOnlyWhenAllNotifications() {
        assertTrue(d(like) is Decision.Skip)
        assertEquals(2, buzzes(d(like, on.copy(buzzMessagesOnly = false))))
    }

    @Test fun messageDetectedByAnyHint() {
        assertTrue(AppAlerts.isMessage(like.copy(category = "msg")))
        assertTrue(AppAlerts.isMessage(like.copy(category = "email")))
        assertTrue(AppAlerts.isMessage(like.copy(hasMessagingStyle = true)))
        assertTrue(AppAlerts.isMessage(like.copy(channelId = "ig_direct_realtime")))
        assertTrue(AppAlerts.isMessage(like.copy(channelId = "group_chat")))
        assertFalse(AppAlerts.isMessage(like.copy(channelId = null, category = null)))
    }

    @Test fun summariesAndOngoingSkipped() {
        assertTrue(d(dm.copy(groupSummary = true)) is Decision.Skip)
        assertTrue(d(dm.copy(ongoing = true)) is Decision.Skip)
    }

    @Test fun quietAtNight() {
        assertTrue(d(dm, hour = 23) is Decision.Skip)
        assertTrue(d(dm, hour = 7) is Decision.Skip)
        assertEquals(2, buzzes(d(dm, hour = 8)))
        assertEquals(2, buzzes(d(dm, on.copy(buzzQuietNight = false), hour = 3)))
    }

    @Test fun doNotDisturb() {
        assertTrue(d(dm.copy(passesDnd = false)) is Decision.Skip)
        assertEquals(2, buzzes(d(dm.copy(passesDnd = false), on.copy(buzzFollowDnd = false))))
    }

    @Test fun burstBuzzesOnce() {
        assertTrue(d(dm, last = t - 5_000) is Decision.Skip)
        assertEquals(2, buzzes(d(dm, last = t - AppAlerts.COOLDOWN_MS)))
    }

    @Test fun incomingCallsRing() {
        assertTrue(d(call) is Decision.Skip)
        assertEquals(Decision.Ring, d(call, on.copy(buzzCalls = true)))
        // Older dialers: no CallStyle, but a full-screen incoming-call screen.
        assertEquals(Decision.Ring, d(call.copy(callType = 0, fullScreen = true), on.copy(buzzCalls = true)))
    }

    @Test fun answeredCallIsNotRinging() {
        assertFalse(AppAlerts.isIncomingCall(call.copy(callType = 2)))
        assertFalse(AppAlerts.isIncomingCall(call.copy(callType = 0, fullScreen = false)))
    }

    @Test fun prefsRoundTrip() {
        val m = mapOf("a.b" to 1, "c.d" to 3)
        assertEquals(m, AppAlerts.decode(AppAlerts.encode(m)))
        assertEquals(mapOf("x" to 3), AppAlerts.decode("x=9,=2,y"))
        assertEquals(emptyMap<String, Int>(), AppAlerts.decode(""))
    }
}
