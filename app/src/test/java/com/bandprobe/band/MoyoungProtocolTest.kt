package com.bandprobe.band

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime

class MoyoungProtocolTest {

    /** Example frame from the Gadgetbridge protocol notes (gadgetbridge.org, Moyoung protocol). */
    private val docSyncTime = "FE EA 20 0A 31 68 A3 10 03 08".hexToBytes()

    /** First frame of the Gadgetbridge MoyoungDeviceSupportTest workout fixture (#6053). */
    private val gbWorkoutFrame =
        "FEEA2023B2030D257C126AB984126A92080022CF0A00001A090000A3005900A9C1C440".hexToBytes()

    // ------------------------------------------------------------------ framing

    @Test fun detectsProtocolVersionFromManufacturerName() {
        assertEquals(ProtocolVersion.V2, MoyoungProtocol.detectVersion("MOYOUNG-V2"))
        assertEquals(ProtocolVersion.V1, MoyoungProtocol.detectVersion("MOYOUNG"))
        assertEquals(ProtocolVersion.V1, MoyoungProtocol.detectVersion(" moyoung\u0000".trim('\u0000')))
        assertEquals(ProtocolVersion.UNKNOWN, MoyoungProtocol.detectVersion(null))
        assertEquals(ProtocolVersion.UNKNOWN, MoyoungProtocol.detectVersion("Lookcare"))
    }

    @Test fun decodesDocumentationFrame() {
        val f = MoyoungProtocol.decodeFrame(docSyncTime)
        assertEquals(MoyoungCmd.SYNC_TIME, f.cmd)
        assertArrayEquals("68 A3 10 03 08".hexToBytes(), f.payload)
    }

    @Test fun decodesGadgetbridgeFixtureFrame() {
        assertEquals(35, MoyoungProtocol.parseFrameLength(gbWorkoutFrame))
        val f = MoyoungProtocol.decodeFrame(gbWorkoutFrame)
        assertEquals(0xB2, f.cmd)
        assertEquals(30, f.payload.size)
        assertEquals(0x03, f.payload[0].toInt())
        assertEquals(0x0D, f.payload[1].toInt())
    }

    @Test fun encodesV1AndV2Headers() {
        assertArrayEquals("FE EA 10 05 61".hexToBytes(), MoyoungProtocol.encodeFrame(MoyoungProtocol.findBand(), ProtocolVersion.V1))
        assertArrayEquals("FE EA 20 05 61".hexToBytes(), MoyoungProtocol.encodeFrame(MoyoungProtocol.findBand(), ProtocolVersion.V2))
    }

    @Test fun encodesLongV2FrameWithHighLengthByte() {
        val frame = MoyoungProtocol.encodeFrame(0x21, ByteArray(300), ProtocolVersion.V2)
        assertEquals(305, frame.size)
        assertEquals(33, frame[2].toInt()) // 32 + (305 >> 8)
        assertEquals(0x31, frame[3].toInt() and 0xFF)
        assertEquals(305, MoyoungProtocol.parseFrameLength(frame))
    }

    @Test(expected = ProtocolException::class)
    fun v1RejectsFramesLongerThan255() {
        MoyoungProtocol.encodeFrame(0x21, ByteArray(260), ProtocolVersion.V1)
    }

    @Test fun encodeDecodeRoundTrip() {
        val payload = byteArrayOf(1, 2, 3, -1)
        for (v in listOf(ProtocolVersion.V1, ProtocolVersion.V2)) {
            val f = MoyoungProtocol.decodeFrame(MoyoungProtocol.encodeFrame(0x33, payload, v))
            assertEquals(Frame(0x33, payload), f)
        }
    }

    @Test fun rejectsBadHeaders() {
        assertEquals(-1, MoyoungProtocol.parseFrameLength("FE EB 20 05 61".hexToBytes()))
        assertEquals(-1, MoyoungProtocol.parseFrameLength("FE EA 15 05 61".hexToBytes())) // < 32 and != 16
        assertEquals(-1, MoyoungProtocol.parseFrameLength("FE EA".hexToBytes()))
    }

    @Test(expected = ProtocolException::class)
    fun rejectsLengthMismatch() {
        MoyoungProtocol.decodeFrame("FE EA 20 07 61 00".hexToBytes())
    }

    @Test fun chunksFrames() {
        val chunks = MoyoungProtocol.chunk(gbWorkoutFrame, 20)
        assertEquals(listOf(20, 15), chunks.map { it.size })
        assertArrayEquals(gbWorkoutFrame, chunks.reduce { a, b -> a + b })
        assertEquals(1, MoyoungProtocol.chunk(gbWorkoutFrame, 244).size)
    }

    // ------------------------------------------------------------------ commands

    @Test fun syncTimeMatchesDocumentationFrame() {
        val local = LocalDateTime.of(2025, 8, 18, 19, 35, 31)
        assertEquals(0x68A31003L, MoyoungProtocol.localToWatchTime(local))
        assertEquals(local, MoyoungProtocol.watchTimeToLocal(0x68A31003L))
        assertArrayEquals(docSyncTime, MoyoungProtocol.encodeFrame(MoyoungProtocol.syncTime(local), ProtocolVersion.V2))
    }

    @Test fun heartRateCommands() {
        assertArrayEquals("FE EA 20 06 6D 00".hexToBytes(), MoyoungProtocol.encodeFrame(MoyoungProtocol.heartRateMeasure(true), ProtocolVersion.V2))
        assertArrayEquals("FE EA 20 06 6D FF".hexToBytes(), MoyoungProtocol.encodeFrame(MoyoungProtocol.heartRateMeasure(false), ProtocolVersion.V2))
        assertEquals(72, MoyoungProtocol.decodeHeartRateResult(Frame(0x6D, byteArrayOf(72))))
        assertNull(MoyoungProtocol.decodeHeartRateResult(Frame(0x6D, byteArrayOf(-1))))
        assertNull(MoyoungProtocol.decodeHeartRateResult(Frame(0x6D, byteArrayOf(0))))
        assertNull(MoyoungProtocol.decodeHeartRateResult(Frame(0x6B, byteArrayOf(72))))
    }

    @Test fun sleepAndStepRequests() {
        assertArrayEquals("FE EA 20 05 32".hexToBytes(), MoyoungProtocol.encodeFrame(MoyoungProtocol.syncSleepToday(), ProtocolVersion.V2))
        assertArrayEquals("FE EA 20 06 33 03".hexToBytes(), MoyoungProtocol.encodeFrame(MoyoungProtocol.syncPast(3), ProtocolVersion.V2))
        assertArrayEquals("FE EA 10 06 33 04".hexToBytes(), MoyoungProtocol.encodeFrame(MoyoungProtocol.syncPast(4), ProtocolVersion.V1))
    }

    // ------------------------------------------------------------------ alarms

    private val weekdays = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)

    @Test fun encodesWeekdayAlarm() {
        val a = BandAlarm(slot = 1, enabled = true, hour = 6, minute = 30, days = weekdays)
        assertArrayEquals("01 01 02 06 1E 00 00 3E".hexToBytes(), MoyoungProtocol.encodeAlarmBody(a))
        assertArrayEquals(
            "FE EA 10 0D 11 01 01 02 06 1E 00 00 3E".hexToBytes(),
            MoyoungProtocol.encodeFrame(MoyoungProtocol.setAlarmLegacy(a), ProtocolVersion.V1),
        )
        assertArrayEquals(
            "FE EA 20 0F B9 05 00 01 01 02 06 1E 00 00 3E".hexToBytes(),
            MoyoungProtocol.encodeFrame(MoyoungProtocol.setAlarmAdvanced(a), ProtocolVersion.V2),
        )
    }

    @Test fun encodesDailyAndOneShotAlarms() {
        val daily = BandAlarm(0, true, 7, 0, DayOfWeek.entries.toSet())
        assertArrayEquals("00 01 01 07 00 00 00 7F".hexToBytes(), MoyoungProtocol.encodeAlarmBody(daily))
        val once = BandAlarm(2, false, 7, 5, emptySet(), oneShotDate = LocalDate.of(2026, 12, 12))
        assertArrayEquals("02 00 00 07 05 BC 0C 00".hexToBytes(), MoyoungProtocol.encodeAlarmBody(once))
    }

    @Test(expected = ProtocolException::class)
    fun oneShotAlarmNeedsDate() {
        MoyoungProtocol.encodeAlarmBody(BandAlarm(0, true, 7, 0, emptySet()))
    }

    @Test fun alarmRoundTrip() {
        val alarms = listOf(
            BandAlarm(1, true, 6, 30, weekdays),
            BandAlarm(0, true, 7, 0, DayOfWeek.entries.toSet()),
            BandAlarm(2, false, 7, 5, emptySet(), LocalDate.of(2026, 12, 12)),
            BandAlarm(3, true, 9, 15, setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)),
        )
        for (a in alarms) assertEquals(a, MoyoungProtocol.decodeAlarmBody(MoyoungProtocol.encodeAlarmBody(a)))
    }

    @Test fun deleteAlarm() {
        assertArrayEquals("FE EA 20 08 B9 05 02 03".hexToBytes(), MoyoungProtocol.encodeFrame(MoyoungProtocol.deleteAlarmAdvanced(3), ProtocolVersion.V2))
    }

    @Test fun decodesLegacyAlarmList() {
        val f = Frame(0x21, "01 01 02 06 1E 00 00 3E 00 00 01 07 00 00 00 7F".hexToBytes())
        assertTrue(MoyoungProtocol.isAlarmResponse(f))
        val list = MoyoungProtocol.decodeAlarmList(f)
        assertEquals(2, list.size)
        assertEquals(BandAlarm(1, true, 6, 30, weekdays), list[0])
        assertEquals(BandAlarm(0, false, 7, 0, DayOfWeek.entries.toSet()), list[1])
        assertEquals(1, list[1].repeatFlag)
    }

    @Test fun decodesAdvancedAlarmList() {
        val f = Frame(0xB9, "15 04 01 01 01 02 06 1E 00 00 3E".hexToBytes())
        assertTrue(MoyoungProtocol.isAlarmResponse(f))
        assertEquals(listOf(BandAlarm(1, true, 6, 30, weekdays)), MoyoungProtocol.decodeAlarmList(f))
        assertFalse(MoyoungProtocol.isAlarmResponse(Frame(0xB9, "11 03 00".hexToBytes())))
    }

    @Test fun emptyAlarmListIsValid() {
        assertEquals(emptyList<BandAlarm>(), MoyoungProtocol.decodeAlarmList(Frame(0x21, ByteArray(0))))
    }

    @Test(expected = ProtocolException::class)
    fun rejectsOddAlarmPayload() {
        MoyoungProtocol.decodeAlarmList(Frame(0x21, ByteArray(5)))
    }

    @Test fun nextOneShotDate() {
        val now = LocalDateTime.of(2026, 12, 11, 8, 0)
        assertEquals(LocalDate.of(2026, 12, 11), MoyoungProtocol.nextOneShotDate(now, 9, 0))
        assertEquals(LocalDate.of(2026, 12, 12), MoyoungProtocol.nextOneShotDate(now, 7, 0))
    }

    // ------------------------------------------------------------------ battery / HR / steps

    @Test fun battery() {
        assertEquals(BatteryReading(99, false, 99), MoyoungProtocol.decodeBattery(byteArrayOf(99)))
        assertEquals(BatteryReading(75, true, 175), MoyoungProtocol.decodeBattery(byteArrayOf(175.toByte())))
        assertEquals(BatteryReading(100, true, 200), MoyoungProtocol.decodeBattery(byteArrayOf(200.toByte())))
    }

    @Test fun standardHeartRate() {
        assertEquals(72, MoyoungProtocol.decodeStandardHeartRate("00 48".hexToBytes()))
        assertEquals(72, MoyoungProtocol.decodeStandardHeartRate("01 48 00".hexToBytes()))
        assertEquals(300, MoyoungProtocol.decodeStandardHeartRate("01 2C 01".hexToBytes()))
    }

    @Test fun steps() {
        // 1234 steps, 900 m, 56 kcal as little-endian uint24
        val s = MoyoungProtocol.decodeSteps("D2 04 00 84 03 00 38 00 00".hexToBytes())
        assertEquals(StepsReading(1234, 900, 56), s)
    }

    // ------------------------------------------------------------------ reassembly

    @Test fun reassemblesTwoFragments() {
        val a = FrameAssembler()
        val chunks = MoyoungProtocol.chunk(gbWorkoutFrame, 20)
        assertTrue(a.push(chunks[0]).isEmpty())
        assertTrue(a.hasPartial)
        val ev = a.push(chunks[1])
        assertEquals(1, ev.size)
        assertArrayEquals(gbWorkoutFrame, (ev[0] as FrameAssembler.Event.Complete).bytes)
        assertFalse(a.hasPartial)
    }

    @Test fun splitsTwoFramesInOneNotification() {
        val a = FrameAssembler()
        val ev = a.push(docSyncTime + "FE EA 20 06 6D 48".hexToBytes())
        assertEquals(2, ev.size)
        assertArrayEquals(docSyncTime, (ev[0] as FrameAssembler.Event.Complete).bytes)
        assertEquals(72, MoyoungProtocol.decodeFrame((ev[1] as FrameAssembler.Event.Complete).bytes).payload[0].toInt())
    }

    @Test fun dropsGarbage() {
        val ev = FrameAssembler().push("01 02 03 04 05".hexToBytes())
        assertTrue(ev.single() is FrameAssembler.Event.Dropped)
    }

    @Test fun newHeaderRestartsTruncatedFrame() {
        val a = FrameAssembler()
        a.push(gbWorkoutFrame.copyOfRange(0, 20))
        val ev = a.push(docSyncTime)
        assertEquals(2, ev.size)
        assertTrue(ev[0] is FrameAssembler.Event.Dropped)
        assertArrayEquals(docSyncTime, (ev[1] as FrameAssembler.Event.Complete).bytes)
    }

    @Test fun staleFrameExpires() {
        var now = 0L
        val a = FrameAssembler(staleMs = 1000, clock = { now })
        a.push(gbWorkoutFrame.copyOfRange(0, 20))
        now = 5000
        val ev = a.push(gbWorkoutFrame.copyOfRange(20, 35))
        assertTrue(ev[0] is FrameAssembler.Event.Dropped)
        // The tail on its own has no header, so it's dropped too.
        assertTrue(ev[1] is FrameAssembler.Event.Dropped)
    }

    // ------------------------------------------------------------------ log

    @Test fun bleLogFormatsAndCaps() {
        val log = BleLog(capacity = 3, clock = { 0L })
        log.txFrame(docSyncTime, "SYNC_TIME")
        log.rxFrame("FE EA 20 06 6D 48".hexToBytes())
        log.info("a")
        log.info("b")
        assertEquals(3, log.entries.value.size)
        val line = log.entries.value[0].format()
        assertTrue(line, line.contains("| RX   | 0x6D MEASURE_HR"))
        assertTrue(line, line.endsWith("FE EA 20 06 6D 48"))
        assertTrue(log.export().lines().size >= 5)
    }
}
