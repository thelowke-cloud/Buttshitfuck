package com.bandprobe.health

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.time.LocalDate

class HealthStoreTest {

    @get:Rule val tmp = TemporaryFolder()

    private val day = LocalDate.of(2026, 12, 11)

    @Test fun measurementsRoundTripNewestFirst() {
        val s = HealthStore(tmp.root)
        val a = Measurement(Metric.SPO2, Instant.ofEpochMilli(1_000), 97)
        val b = Measurement(Metric.STRESS, Instant.ofEpochMilli(2_000), 45)
        s.addMeasurement(a)
        s.addMeasurement(b)
        assertEquals(listOf(b, a), s.measurements())
        s.deleteMeasurement(b)
        assertEquals(listOf(a), HealthStore(tmp.root).measurements())
    }

    @Test fun badLinesAreSkipped() {
        assertNull(HealthStore.decodeMeasurement("HR,abc,70"))
        assertNull(HealthStore.decodeMeasurement("NOPE,1,70"))
        assertNull(HealthStore.decodeMeasurement("HR,1"))
        assertNull(HealthStore.decodeSteps("2026-13-01,1,2,3"))
        assertEquals(DaySteps(day, 878, 588, 48), HealthStore.decodeSteps("2026-12-11,878,588,48"))
    }

    @Test fun stepsKeepOneRowPerDay() {
        val s = HealthStore(tmp.root)
        s.saveSteps(DaySteps(day, 100, 70, 5))
        s.saveSteps(DaySteps(day, 878, 588, 48))
        s.saveSteps(DaySteps(day.minusDays(1), 5000, 3500, 200))
        val all = s.stepsByDay()
        assertEquals(2, all.size)
        assertEquals(878, all[day]!!.steps)
    }

    @Test fun hrDayMergesWithoutLosingSlots() {
        val s = HealthStore(tmp.root)
        val first = IntArray(288).also { it[10] = 60; it[200] = 80 }
        s.saveHrDay(day, first)
        val second = IntArray(288).also { it[200] = 82; it[201] = 90 }
        s.saveHrDay(day, second)
        val got = s.hrDay(day)!!
        assertEquals(60, got[10])
        assertEquals(82, got[200])
        assertEquals(90, got[201])
        assertNull(s.hrDay(day.plusDays(1)))
    }

    @Test fun hrStats() {
        assertNull(HrStats.of(IntArray(288)))
        val d = IntArray(288).also { it[5] = 60; it[6] = 80; it[100] = 70 }
        assertEquals(HrStats(60, 70, 80, 3, 70, 100), HrStats.of(d))
        assertArrayEquals(d, HealthStore.decodeHrDay(d.joinToString(",")))
    }

    @Test fun rawLogsMergeOrReplace() {
        val s = HealthStore(tmp.root)
        s.saveLog(DayLog.MINUTES, day, IntArray(1440).also { it[900] = 0x94 })
        s.saveLog(DayLog.MINUTES, day, IntArray(1440).also { it[901] = 0x90 })
        val m = s.log(DayLog.MINUTES, day)!!
        assertEquals(0x94, m[900]) // kept: the log only grows during the day
        assertEquals(0x90, m[901])
        s.saveLog(DayLog.HALF_HOURS, day, IntArray(48).also { it[33] = 781 })
        s.saveLog(DayLog.HALF_HOURS, day, IntArray(48).also { it[34] = 682 })
        assertEquals(0, s.log(DayLog.HALF_HOURS, day)!![33]) // replaced: newest reading wins
        assertNull(s.log(DayLog.HRV, day))
    }

    @Test fun pastDayIsCompleteOnlyIfWrittenAfterIt() {
        val s = HealthStore(tmp.root)
        val zone = java.time.ZoneId.of("Europe/Prague")
        s.saveLog(DayLog.HRV, day, IntArray(288).also { it[192] = 45 })
        val f = java.io.File(tmp.root, "${DayLog.HRV.dir}/$day.csv")
        f.setLastModified(day.atTime(20, 0).atZone(zone).toInstant().toEpochMilli())
        assertEquals(false, s.isComplete(DayLog.HRV, day, zone))
        f.setLastModified(day.plusDays(1).atTime(7, 0).atZone(zone).toInstant().toEpochMilli())
        assertEquals(true, s.isComplete(DayLog.HRV, day, zone))
        assertEquals(false, s.isComplete(DayLog.MINUTES, day, zone))
    }

    @Test fun sleepRawSkipsRepeats() {
        val s = HealthStore(tmp.root)
        s.addSleepRaw(Instant.ofEpochMilli(1_000), "7/4", "01 02")
        s.addSleepRaw(Instant.ofEpochMilli(2_000), "7/4", "01 02")
        s.addSleepRaw(Instant.ofEpochMilli(3_000), "7/7", "01 02")
        s.addSleepRaw(Instant.ofEpochMilli(4_000), "7/4", "01 03")
        assertEquals(3, s.sleepRaw().size)
    }
}
