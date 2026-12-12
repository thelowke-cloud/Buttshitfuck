package com.bandprobe.health

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDateTime

class SmartAlarmTest {
    private val weekdays = SmartAlarmConfig(enabled = true, hour = 7, minute = 0, window = 30)

    @Test fun nextTargetSkipsWeekend() {
        // Fri 2026-12-11 08:00 -> Mon 07:00
        assertEquals(LocalDateTime.of(2026, 12, 14, 7, 0), SmartAlarm.nextTarget(LocalDateTime.of(2026, 12, 11, 8, 0), weekdays))
        // Fri 06:59 -> today 07:00
        assertEquals(LocalDateTime.of(2026, 12, 11, 7, 0), SmartAlarm.nextTarget(LocalDateTime.of(2026, 12, 11, 6, 59), weekdays))
    }

    @Test fun offOrNoDaysHasNoTarget() {
        assertNull(SmartAlarm.nextTarget(LocalDateTime.of(2026, 12, 11, 8, 0), weekdays.copy(enabled = false)))
        assertNull(SmartAlarm.nextTarget(LocalDateTime.of(2026, 12, 11, 8, 0), weekdays.copy(days = emptySet())))
    }

    @Test fun sameDayNextWeek() {
        val sat = weekdays.copy(days = setOf(DayOfWeek.SATURDAY))
        // Sat 12 Dec 09:00 -> Sat 19 Dec 07:00
        assertEquals(LocalDateTime.of(2026, 12, 19, 7, 0), SmartAlarm.nextTarget(LocalDateTime.of(2026, 12, 12, 9, 0), sat))
    }

    @Test fun windowStart() =
        assertEquals(LocalDateTime.of(2026, 12, 14, 6, 30), SmartAlarm.windowStart(LocalDateTime.of(2026, 12, 14, 7, 0), weekdays))

    @Test fun movingNeedsTwoMinutesInLastFive() {
        val m = IntArray(1440) { 0x80 } // worn, still
        val now = 400
        assertFalse(SmartAlarm.moving(m, now))
        m[397] = 0x80 or 3
        assertFalse(SmartAlarm.moving(m, now))
        m[399] = 0x80 or 2
        assertTrue(SmartAlarm.moving(m, now))
        // The minute being written now and minutes older than five don't count.
        m[397] = 0x80; m[400] = 0x85; m[394] = 0x85
        assertFalse(SmartAlarm.moving(m, now))
    }

    @Test fun smallTwitchesAndNoDataDontCount() {
        val m = IntArray(1440)
        m[398] = 0x81; m[399] = 0x81
        assertFalse(SmartAlarm.moving(m, 400))
        m[398] = 2 // high bit clear but value present still counts as data
        m[399] = 0x82
        assertTrue(SmartAlarm.moving(m, 400))
    }

    @Test fun daysRoundTrip() {
        val d = setOf(DayOfWeek.MONDAY, DayOfWeek.SUNDAY)
        assertEquals(d, SmartAlarm.decodeDays(SmartAlarm.encodeDays(d)))
        assertEquals(emptySet<DayOfWeek>(), SmartAlarm.decodeDays(""))
    }
}
