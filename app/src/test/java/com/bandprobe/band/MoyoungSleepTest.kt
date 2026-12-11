package com.bandprobe.band

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.LocalDateTime

class MoyoungSleepTest {

    private val morning = LocalDateTime.of(2026, 12, 11, 9, 0)

    /** 23:30 light, 00:45 deep, 02:00 light, 04:00 REM, 06:30 awake. */
    private val night = "01 17 1E  02 00 2D  01 02 00  03 04 00  00 06 1E".hexToBytes()

    @Test fun daysAgoFollowsGadgetbridgeEveningRule() {
        assertEquals(0, MoyoungSleep.daysAgoFor(SleepRequest.TODAY, morning))
        assertEquals(1, MoyoungSleep.daysAgoFor(SleepRequest.YESTERDAY, morning))
        assertEquals(2, MoyoungSleep.daysAgoFor(SleepRequest.DAY_BEFORE, morning))
        val evening = LocalDateTime.of(2026, 12, 11, 21, 0)
        assertEquals(0, MoyoungSleep.daysAgoFor(SleepRequest.TODAY, evening))
        assertEquals(0, MoyoungSleep.daysAgoFor(SleepRequest.YESTERDAY, evening))
        assertEquals(1, MoyoungSleep.daysAgoFor(SleepRequest.DAY_BEFORE, evening))
    }

    @Test fun parsesTodaysNight() {
        val entries = MoyoungSleep.parseEntries(night, SleepRequest.TODAY, morning)
        assertEquals(5, entries.size)
        assertEquals(LocalDateTime.of(2026, 12, 10, 23, 30), entries[0].time) // evening -> day before
        assertEquals(SleepStage.LIGHT, entries[0].stage)
        assertEquals(LocalDateTime.of(2026, 12, 11, 0, 45), entries[1].time)
        assertEquals(SleepStage.DEEP, entries[1].stage)
        assertEquals(SleepStage.REM, entries[3].stage)
        assertEquals(SleepStage.AWAKE, entries[4].stage)

        val s = MoyoungSleep.buildSession(entries, SleepRequest.TODAY.label)!!
        assertEquals(LocalDateTime.of(2026, 12, 10, 23, 30), s.start)
        assertEquals(LocalDateTime.of(2026, 12, 11, 6, 30), s.end)
        assertFalse(s.openEnded)
        assertEquals(4, s.blocks.size)
        assertEquals(Duration.ofHours(7), s.totalSleep)
        val totals = s.stageTotals()
        assertEquals(Duration.ofMinutes(195), totals[SleepStage.LIGHT])
        assertEquals(Duration.ofMinutes(75), totals[SleepStage.DEEP])
        assertEquals(Duration.ofMinutes(150), totals[SleepStage.REM])
        assertTrue(s.warnings.isEmpty())
        assertEquals("7h 00m", MoyoungSleep.formatDuration(s.totalSleep))
    }

    @Test fun yesterdayRequestIsShiftedOneDay() {
        val entries = MoyoungSleep.parseEntries(night, SleepRequest.YESTERDAY, morning)
        assertEquals(LocalDateTime.of(2026, 12, 9, 23, 30), entries.first().time)
        assertEquals(LocalDateTime.of(2026, 12, 10, 6, 30), entries.last().time)
    }

    @Test fun openEndedSessionIsFlagged() {
        val entries = MoyoungSleep.parseEntries("01 17 00  02 01 00".hexToBytes(), SleepRequest.TODAY, morning)
        val s = MoyoungSleep.buildSession(entries, SleepRequest.TODAY.label)!!
        assertTrue(s.openEnded)
        assertEquals(Duration.ofMinutes(120), s.totalSleep)
        assertTrue(s.warnings.any { it.contains("end time unknown") })
    }

    @Test fun unknownStageIsKeptAndWarned() {
        val entries = MoyoungSleep.parseEntries("05 01 00  00 02 00".hexToBytes(), SleepRequest.TODAY, morning)
        val s = MoyoungSleep.buildSession(entries, SleepRequest.TODAY.label)!!
        assertEquals(SleepStage.UNKNOWN, s.blocks.single().stage)
        assertTrue(s.warnings.any { it.contains("unknown stage") })
    }

    @Test fun emptyPayloadMeansNoSession() {
        assertNull(MoyoungSleep.buildSession(MoyoungSleep.parseEntries(ByteArray(0), SleepRequest.TODAY, morning), SleepRequest.TODAY.label))
    }

    @Test(expected = ProtocolException::class)
    fun rejectsPayloadNotDivisibleByThree() {
        MoyoungSleep.parseEntries("01 17".hexToBytes(), SleepRequest.TODAY, morning)
    }

    @Test(expected = ProtocolException::class)
    fun rejectsInvalidTime() {
        MoyoungSleep.parseEntries("01 18 00".hexToBytes(), SleepRequest.TODAY, morning)
    }

    @Test fun stripsArgByteFromPastResponse() {
        val f = MoyoungProtocol.decodeFrame(MoyoungProtocol.encodeFrame(0x33, byteArrayOf(3) + night, ProtocolVersion.V2))
        assertArrayEquals(night, MoyoungSleep.sleepDataFromFrame(f))
        assertArrayEquals(night, MoyoungSleep.sleepDataFromFrame(Frame(0x32, night)))
    }

    @Test fun lastNightPicksLatestEnd() {
        val today = MoyoungSleep.buildSession(MoyoungSleep.parseEntries(night, SleepRequest.TODAY, morning), SleepRequest.TODAY.label)!!
        val yesterday = MoyoungSleep.buildSession(MoyoungSleep.parseEntries(night, SleepRequest.YESTERDAY, morning), SleepRequest.YESTERDAY.label)!!
        assertEquals(today, MoyoungSleep.lastNight(listOf(yesterday, today)))
    }
}
