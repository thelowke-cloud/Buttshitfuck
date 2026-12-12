package com.bandprobe.health

import com.bandprobe.health.ScreenTime.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NudgesTest {
    private val ig = "com.instagram.android"
    private val tt = "com.zhiliaoapp.musically"
    private val wa = "com.whatsapp"
    private val watched = setOf(ig, tt)
    private fun min(m: Int) = m * 60_000L

    @Test fun sessionRunsAcrossWatchedApps() {
        val ev = listOf(Event(min(0), ig, true), Event(min(10), tt, true))
        assertEquals(min(0), ScreenTime.sessionStart(ev, watched))
    }

    @Test fun shortBreakKeepsSession() {
        val ev = listOf(Event(min(0), ig, true), Event(min(5), wa, true), Event(min(6), ig, true))
        assertEquals(min(0), ScreenTime.sessionStart(ev, watched))
    }

    @Test fun longBreakStartsNewSession() {
        val ev = listOf(Event(min(0), ig, true), Event(min(5), null, false), Event(min(9), ig, true))
        assertEquals(min(9), ScreenTime.sessionStart(ev, watched))
    }

    @Test fun noSessionWhenElsewhere() {
        assertNull(ScreenTime.sessionStart(listOf(Event(min(0), ig, true), Event(min(3), wa, true)), watched))
        assertNull(ScreenTime.sessionStart(listOf(Event(min(0), ig, true), Event(min(3), ig, false)), watched))
        assertNull(ScreenTime.sessionStart(emptyList(), watched))
    }

    @Test fun activityChangeInsideAppIsNotABreak() {
        // Opening a post: Instagram pauses one screen and resumes another.
        val ev = listOf(Event(min(0), ig, true), Event(min(4), ig, false), Event(min(4) + 300, ig, true))
        assertEquals(min(0), ScreenTime.sessionStart(ev, watched))
    }

    @Test fun nudgesGetStronger() {
        assertEquals(0, ScreenTime.nudgesDue(19, 20))
        assertEquals(1, ScreenTime.nudgesDue(20, 20))
        assertEquals(1, ScreenTime.nudgesDue(24, 20))
        assertEquals(2, ScreenTime.nudgesDue(25, 20))
        assertEquals(4, ScreenTime.nudgesDue(35, 20))
        assertEquals(3, ScreenTime.buzzesFor(7))
        assertFalse(ScreenTime.longBuzzFor(3))
        assertTrue(ScreenTime.longBuzzFor(4))
    }

    @Test fun curfewWrapsMidnight() {
        assertTrue(ScreenTime.inCurfew(23 * 60 + 40, 23 * 60 + 30))
        assertTrue(ScreenTime.inCurfew(2 * 60, 23 * 60 + 30))
        assertFalse(ScreenTime.inCurfew(5 * 60, 23 * 60 + 30))
        assertFalse(ScreenTime.inCurfew(23 * 60, 23 * 60 + 30))
        assertTrue(ScreenTime.inCurfew(45, 30))
        assertFalse(ScreenTime.inCurfew(23 * 60 + 50, 30))
        assertFalse(ScreenTime.inCurfew(0, -1))
    }

    @Test fun napOnsetNeedsFiveStillMinutes() {
        val m = IntArray(1440) { 0x80 or 3 } // worn, moving
        val start = 840 // 14:00
        assertNull(PowerNap.onset(m, start, 860))
        for (i in 845..852) m[i] = 0x80 // still from 14:05
        m[848] = 0x80 or 1 // a twitch below the threshold is still "still"
        assertEquals(845, PowerNap.onset(m, start, 860))
        // Not yet known while the fifth still minute is still being written.
        assertNull(PowerNap.onset(m, start, 849))
    }

    @Test fun napIgnoresOffWristAndBeforeStart() {
        val m = IntArray(1440) // 0 = no data
        assertNull(PowerNap.onset(m, 840, 900))
        for (i in 830..839) m[i] = 0x80
        assertNull(PowerNap.onset(m, 840, 900))
    }

    @Test fun napWakeTime() {
        assertEquals(865, PowerNap.wakeAt(840, 845, 20))
        assertEquals(880, PowerNap.wakeAt(840, null, 20))
    }
}
