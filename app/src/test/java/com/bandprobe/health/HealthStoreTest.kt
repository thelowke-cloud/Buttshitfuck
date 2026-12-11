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
}
