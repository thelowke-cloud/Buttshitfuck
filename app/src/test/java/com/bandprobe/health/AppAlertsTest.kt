package com.bandprobe.health

import com.bandprobe.health.AppAlerts.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppAlertsTest {
    private val on = HealthSettings(buzzInstagram = true)
    private val dm = AppAlerts.Posted(AppAlerts.INSTAGRAM, "ig_direct", "msg", true, false, false)
    private val like = AppAlerts.Posted(AppAlerts.INSTAGRAM, "ig_likes", "social", false, false, false)
    private val noon = 12
    private val t = 1_000_000L

    private fun d(p: AppAlerts.Posted, s: HealthSettings = on, hour: Int = noon, last: Long = 0) = AppAlerts.decide(p, s, hour, t, last)

    @Test fun directMessageBuzzes() = assertEquals(Decision.Buzz, d(dm))

    @Test fun offByDefault() = assertTrue(d(dm, HealthSettings()) is Decision.Skip)

    @Test fun otherAppsIgnored() = assertTrue(d(dm.copy(pkg = "com.whatsapp")) is Decision.Skip)

    @Test fun likesOnlyWhenAllNotifications() {
        assertTrue(d(like) is Decision.Skip)
        assertEquals(Decision.Buzz, d(like, on.copy(buzzMessagesOnly = false)))
    }

    @Test fun messageDetectedByAnyHint() {
        assertTrue(AppAlerts.isMessage(like.copy(category = "msg")))
        assertTrue(AppAlerts.isMessage(like.copy(hasMessagingStyle = true)))
        assertTrue(AppAlerts.isMessage(like.copy(channelId = "ig_direct_realtime")))
        assertFalse(AppAlerts.isMessage(like.copy(channelId = null, category = null)))
    }

    @Test fun summariesAndOngoingSkipped() {
        assertTrue(d(dm.copy(groupSummary = true)) is Decision.Skip)
        assertTrue(d(dm.copy(ongoing = true)) is Decision.Skip)
    }

    @Test fun quietAtNight() {
        assertTrue(d(dm, hour = 23) is Decision.Skip)
        assertTrue(d(dm, hour = 7) is Decision.Skip)
        assertEquals(Decision.Buzz, d(dm, hour = 8))
        assertEquals(Decision.Buzz, d(dm, on.copy(buzzQuietNight = false), hour = 3))
    }

    @Test fun burstBuzzesOnce() {
        assertTrue(d(dm, last = t - 5_000) is Decision.Skip)
        assertEquals(Decision.Buzz, d(dm, last = t - AppAlerts.COOLDOWN_MS))
    }
}
