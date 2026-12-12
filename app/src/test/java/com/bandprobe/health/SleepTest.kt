package com.bandprobe.health

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

/** Made-up nights; no real recordings. */
class SleepTest {
    private val date = LocalDate.of(2026, 12, 12)
    private val after = LocalDateTime.of(2026, 12, 12, 13, 0)

    /** Night minutes (0 = 20:00) with movement [awake] outside [sleepFrom, sleepTo) and [still] inside. */
    private fun night(sleepFrom: Int, sleepTo: Int, awake: Int = 15, still: Int = 1, dataUntil: Int = NIGHT_MINUTES, wakeups: List<IntRange> = emptyList()): Night {
        val m = IntArray(NIGHT_MINUTES) { i ->
            when {
                i >= dataUntil -> 0
                i in sleepFrom until sleepTo && wakeups.none { i in it } -> 0x80 or still
                else -> 0x80 or awake
            }
        }
        return Night(date, m, IntArray(192), IntArray(192))
    }

    @Test fun joinTakesEveningOfPreviousDayAndMorningOfDay() {
        val prev = IntArray(1440) { it }          // value = minute of day
        val day = IntArray(1440) { 10_000 + it }
        val j = Night.join(prev, day, 1440)
        assertEquals(NIGHT_MINUTES, j.size)
        assertEquals(1200, j[0])                   // 20:00 the evening before
        assertEquals(1439, j[239])
        assertEquals(10_000, j[240])               // midnight
        assertEquals(10_000 + 719, j[NIGHT_MINUTES - 1]) // 11:59
    }

    @Test fun joinScalesForFiveMinuteSlotsAndMissingDays() {
        val day = IntArray(288) { it + 1 }
        val j = Night.join(null, day, 288)
        assertEquals(192, j.size)
        assertEquals(0, j[0])                      // no evening data
        assertEquals(1, j[48])                     // 00:00 slot
        assertEquals(144, j[191])                  // 11:55 slot
    }

    @Test fun findsTheMainSleep() {
        // Asleep 23:00 (minute 180) to 07:00 (660), one 10-min wake-up at 03:00.
        val n = night(180, 660, wakeups = listOf(420 until 430))
        val e = SleepEstimator.estimate(n, after)
        assertNotNull(e); e!!
        assertTrue("onset ${e.onset}", e.onset in 178..186)
        assertTrue("wake ${e.wake}", e.wake in 654..662)
        assertTrue("awake ${e.awakeMin}", e.awakeMin in 10..25)
        assertEquals(e.inBedMin, e.asleepMin + e.awakeMin)
        assertTrue(e.efficiency in 90..99)
        assertFalse(e.ongoing)
        assertEquals(LocalDateTime.of(2026, 12, 11, 23, 0), n.timeAt(180))
    }

    @Test fun longWakeSplitsAndTheLongerPartWins() {
        // 22:00–00:00 asleep, 2 h awake, 02:00–08:00 asleep.
        val n = night(120, 720, wakeups = listOf(240 until 360))
        val e = SleepEstimator.estimate(n, after)!!
        assertTrue("onset ${e.onset}", e.onset in 358..366)
    }

    @Test fun shortRestIsNotANight() {
        assertNull(SleepEstimator.estimate(night(300, 360), after))   // 1 h
    }

    @Test fun noDataNoSleep() {
        val n = Night(date, IntArray(NIGHT_MINUTES), IntArray(192), IntArray(192))
        assertFalse(n.hasData)
        assertNull(SleepEstimator.estimate(n, after))
    }

    @Test fun stillAsleepWhileTheNightIsRunning() {
        // Asleep since 23:00, data up to 03:00, it's 03:05 now.
        val n = night(180, NIGHT_MINUTES, dataUntil = 420)
        val e = SleepEstimator.estimate(n, LocalDateTime.of(2026, 12, 12, 3, 5))!!
        assertTrue(e.ongoing)
        assertTrue(e.wake in 415..420)
    }

    @Test fun heartRateDuringSleepOnly() {
        val hr = IntArray(192) { 80 }
        for (s in 36 until 132) hr[s] = 55       // 23:00–07:00
        hr[60] = 48
        val base = night(180, 660)
        val e = SleepEstimator.estimate(base.copy(hr = hr), after)!!
        assertEquals(48, e.lowestHr)
        assertTrue("avg ${e.avgHr}", e.avgHr!! in 54..58)
    }

    @Test fun activityLevels() {
        assertEquals(Activity.NONE, SleepEstimator.activity(0))
        assertEquals(Activity.LITTLE, SleepEstimator.activity(0x82))
        assertEquals(Activity.MODERATE, SleepEstimator.activity(0x85))
        assertEquals(Activity.FREQUENT, SleepEstimator.activity(0x94))
    }

    @Test fun nightNamesAndAverages() {
        assertEquals(LocalDate.of(2026, 12, 12), latestNightDate(LocalDateTime.of(2026, 12, 11, 23, 29)))
        assertEquals(LocalDate.of(2026, 12, 11), latestNightDate(LocalDateTime.of(2026, 12, 11, 8, 0)))
        assertEquals(java.time.LocalTime.of(23, 30), SleepEstimator.averageTime(listOf(180, 240)))
        assertEquals("7 h 05 min", SleepEstimator.formatMinutes(425))
    }

    @Test fun quickSyncReadsOnlyTheNewestPage() {
        // Minute log: 8 pages of 3 h. 13:40 is in page 4 (12:00–15:00).
        assertEquals(4..4, HealthController.recentPages(13 * 60 + 40, 8))
        // 12:05: page 4 just started, so page 3 (09:00–12:00) is read too.
        assertEquals(3..4, HealthController.recentPages(12 * 60 + 5, 8))
        // Just after midnight there is no earlier page today.
        assertEquals(0..0, HealthController.recentPages(3, 8))
        // HR log: 2 pages of 12 h.
        assertEquals(1..1, HealthController.recentPages(23 * 60 + 59, 2))
    }

    @Test fun liveHeartRatePausesAtNight() {
        assertTrue(HealthSettings.livePaused(22))
        assertTrue(HealthSettings.livePaused(3))
        assertTrue(HealthSettings.livePaused(7))
        assertFalse(HealthSettings.livePaused(8))
        assertFalse(HealthSettings.livePaused(21))
    }

    @Test fun bandRecordSetsStartAndEnd() {
        // Estimate alone would say ~23:00; the band says 23:20 to 06:50.
        val band = com.bandprobe.band.CrpProtocol.BandSleep(LocalDateTime.of(2026, 12, 11, 23, 20), LocalDateTime.of(2026, 12, 12, 6, 50))
        val n = night(180, 660, wakeups = listOf(420 until 430)).copy(band = band)
        val e = SleepEstimator.estimate(n, after)!!
        assertTrue(e.fromBand)
        assertEquals(200, e.onset)
        assertEquals(650, e.wake)
        assertTrue("awake ${e.awakeMin}", e.awakeMin in 10..25)
        assertEquals(450, e.asleepMin + e.awakeMin)
    }

    @Test fun bandRecordIsMatchedToItsNight() {
        val rec = com.bandprobe.band.CrpProtocol.BandSleep(LocalDateTime.of(2026, 12, 11, 23, 20), LocalDateTime.of(2026, 12, 12, 6, 50))
        val none: (LocalDate) -> IntArray? = { null }
        assertEquals(rec, Night.of(date, none, none, none, listOf(rec)).band)
        assertNull(Night.of(date.plusDays(1), none, none, none, listOf(rec)).band)
    }

    @Test fun bandStagesGiveLatencyAndRatio() {
        val start = LocalDateTime.of(2026, 12, 11, 23, 40)
        val end = LocalDateTime.of(2026, 12, 12, 6, 50)
        val p = byteArrayOf(0x1D, 0, 23, 40, 1, 23, 55, 2, 0, 30, 3, 2, 0, 1, 2, 40, 0, 6, 50)
        val blocks = com.bandprobe.band.CrpProtocol.decodeSleepStages(p, start, end)!!
        val band = com.bandprobe.band.CrpProtocol.BandSleep(start, end, 415, 97, blocks)
        val e = SleepEstimator.estimate(night(180, 660).copy(band = band), after)!!
        assertTrue(e.hasStages)
        assertEquals(15, e.latencyMin)
        assertEquals(415, e.asleepMin)
        assertEquals(97, e.efficiency)
        val m = e.stageMinutes()
        assertEquals(0, m[com.bandprobe.band.SleepStage.AWAKE])   // before falling asleep = latency, not awake
        assertEquals(0, e.awakeMin)
        assertEquals(35 + 250, m[com.bandprobe.band.SleepStage.LIGHT])
        assertEquals(90, m[com.bandprobe.band.SleepStage.DEEP])
        assertEquals(40, m[com.bandprobe.band.SleepStage.REM])
    }

    @Test fun wakeUpsInsideTheNightCountAsAwake() {
        val start = LocalDateTime.of(2026, 12, 11, 23, 40)
        val end = LocalDateTime.of(2026, 12, 12, 6, 50)
        // asleep 23:55, awake 03:00–03:20, asleep again, up at 06:50
        val p = byteArrayOf(0x1D, 0, 23, 40, 1, 23, 55, 0, 3, 0, 2, 3, 20, 0, 6, 50)
        val blocks = com.bandprobe.band.CrpProtocol.decodeSleepStages(p, start, end)!!
        val e = SleepEstimator.estimate(night(180, 660).copy(band = com.bandprobe.band.CrpProtocol.BandSleep(start, end, null, null, blocks)), after)!!
        assertEquals(20, e.awakeMin)
        assertEquals(15, e.latencyMin)
        assertEquals(395, e.asleepMin)                               // 23:55–06:50 minus 20
        assertEquals(20, e.stageMinutes()[com.bandprobe.band.SleepStage.AWAKE])
    }

    private fun bandNight(p: ByteArray, start: LocalDateTime, end: LocalDateTime, asleep: Int, eff: Int): Pair<Night, SleepEstimate> {
        val blocks = com.bandprobe.band.CrpProtocol.decodeSleepStages(p, start, end)!!
        val n = night(180, 660).copy(band = com.bandprobe.band.CrpProtocol.BandSleep(start, end, asleep, eff, blocks))
        return n to SleepEstimator.estimate(n, after)!!
    }

    @Test fun scoreLosesPointsPerPart() {
        // Made up: in bed 00:30, asleep 00:50 (20 min), deep 01:30–04:30, up 09:50 (> 9 h asleep), late on both ends.
        val (n, e) = bandNight(
            byteArrayOf(0x1D, 0, 0, 30, 1, 0, 50, 2, 1, 30, 1, 4, 30, 0, 9, 50),
            LocalDateTime.of(2026, 12, 12, 0, 30), LocalDateTime.of(2026, 12, 12, 9, 50), 540, 96,
        )
        val sc = SleepScorer.score(n, e)!!
        assertEquals(SleepTiming.POOR, sc.timing)
        assertEquals(mapOf("Duration" to 0, "Efficiency" to 0, "Falling asleep" to 1, "Awake at night" to 0, "Deep sleep" to 0, "Timing" to 3),
            sc.parts.associate { it.name to it.points })
        assertEquals(83, sc.score)       // 100 - 4 x 4.2
        assertEquals("Good", sc.label)
    }

    @Test fun goodNightScoresFull() {
        val (n, e) = bandNight(
            byteArrayOf(0x1D, 0, 22, 30, 1, 22, 40, 2, 23, 30, 3, 2, 0, 1, 3, 0, 0, 6, 40),
            LocalDateTime.of(2026, 12, 11, 22, 30), LocalDateTime.of(2026, 12, 12, 6, 40), 480, 97,
        )
        val sc = SleepScorer.score(n, e)!!
        assertEquals(SleepTiming.GOOD, sc.timing)
        assertEquals(100, sc.score)
        assertEquals("Excellent", sc.label)
    }

    @Test fun timingRating() {
        assertEquals(SleepTiming.FAIR, SleepScorer.timing(java.time.LocalTime.of(23, 0), java.time.LocalTime.of(9, 30)))
        assertEquals(SleepTiming.POOR, SleepScorer.timing(java.time.LocalTime.of(1, 0), java.time.LocalTime.of(10, 0)))
    }
}
