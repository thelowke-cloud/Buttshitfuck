package com.bandprobe.band

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class CrpProtocolTest {

    private fun hex(s: String) = s.hexToBytes()
    private fun enc(c: Command) = CrpProtocol.encodeFrame(c).toHex()

    @Test fun findDeviceFrame() = assertEquals("FD DA 10 07 09 02 01", enc(CrpProtocol.findDevice(true)))
    @Test fun hrStartStop() {
        assertEquals("FD DA 10 07 01 09 01", enc(CrpProtocol.measureHeartRate(true)))
        assertEquals("FD DA 10 07 01 09 00", enc(CrpProtocol.measureHeartRate(false)))
    }
    @Test fun firmwareQuery() = assertEquals("FD DA 10 06 03 03", enc(CrpProtocol.queryFirmware()))
    @Test fun batteryQuery() = assertEquals("FD DA 10 06 03 06", enc(CrpProtocol.queryBattery()))
    @Test fun sleepQuery() = assertEquals("FD DA 10 07 02 0E 01", enc(CrpProtocol.querySleep(1)))

    @Test fun setTimeIsLittleEndianGmt8() {
        // Same instant as the classic doc fixture FE EA 20 0A 31 68 A3 10 03 08, little-endian here.
        assertEquals("FD DA 10 0B 01 01 03 10 A3 68 08", enc(CrpProtocol.setTime(LocalDateTime.of(2025, 8, 18, 19, 35, 31))))
    }

    @Test fun dangerousCommandsAreRefused() {
        for (cmd in listOf(0, 1, 14)) {
            assertThrows(ProtocolException::class.java) { CrpProtocol.encodeFrame(Command(cmd, ByteArray(0), "x", CrpCmd.GROUP_SYSTEM)) }
        }
        // Anything not explicitly allowed, e.g. Gomore group 7 or an unknown cmd, is refused too.
        assertThrows(ProtocolException::class.java) { CrpProtocol.encodeFrame(Command(0, ByteArray(0), "x", 7)) }
        assertThrows(ProtocolException::class.java) { CrpProtocol.encodeFrame(Command(99, ByteArray(0), "x", 2)) }
        // And classic commands can't be sent through the CRP encoder (or vice versa).
        assertThrows(ProtocolException::class.java) { CrpProtocol.encodeFrame(MoyoungProtocol.findBand()) }
        assertThrows(ProtocolException::class.java) { MoyoungProtocol.encodeFrame(CrpProtocol.findDevice(true), ProtocolVersion.V2) }
    }

    @Test fun lengthAndDecode() {
        val f = hex("FD DA 10 07 01 09 4A")
        assertEquals(7, CrpProtocol.frameLength(f))
        assertEquals(-1, CrpProtocol.frameLength(hex("FE EA 20 07 01 09 4A")))
        assertEquals(-1, CrpProtocol.frameLength(hex("FD DA 10 03")))
        assertEquals(0x106, CrpProtocol.frameLength(hex("FD DA 11 06")))
        val d = CrpProtocol.decodeFrame(f)
        assertEquals(1, d.group)
        assertEquals(9, d.cmd)
        assertEquals(74, CrpProtocol.decodeHeartRate(d))
        assertNull(CrpProtocol.decodeHeartRate(CrpProtocol.decodeFrame(hex("FD DA 10 07 01 09 FF"))))
        assertEquals("1/9 MEASURE_HR", d.label)
    }

    @Test fun wearState() {
        assertEquals(false, CrpProtocol.decodeWearState(CrpProtocol.decodeFrame(hex("FD DA 10 07 03 07 00"))))
        assertEquals(true, CrpProtocol.decodeWearState(CrpProtocol.decodeFrame(hex("FD DA 10 07 03 07 01"))))
        assertNull(CrpProtocol.decodeWearState(CrpProtocol.decodeFrame(hex("FD DA 10 07 01 09 01"))))
    }

    @Test fun firmwareString() {
        assertEquals("MOY-R1K3-2.1.6", CrpProtocol.decodeFirmware("MOY-R1K3-2.1.6".toByteArray() + byteArrayOf(0)))
        assertThrows(ProtocolException::class.java) { CrpProtocol.decodeFirmware(hex("01 02 03")) }
    }

    @Test fun matcherChecksDay() {
        val q = CrpProtocol.querySleep(1)
        assertTrue(CrpProtocol.matches(Frame(14, hex("01 01 17 00"), 2), q))
        assertFalse(CrpProtocol.matches(Frame(14, hex("00 01 17 00"), 2), q))
        assertFalse(CrpProtocol.matches(Frame(14, hex("01"), 3), q))
        assertTrue(CrpProtocol.matches(Frame(3, hex("41"), 3), CrpProtocol.queryFirmware()))
    }

    @Test fun assemblerWithCrpFraming() {
        val a = FrameAssembler(lengthOf = CrpProtocol::frameLength)
        assertTrue(a.push(hex("FD DA 10 07 02")).isEmpty())
        assertEquals(
            listOf("FD DA 10 07 02 0E 01"),
            a.push(hex("0E 01")).filterIsInstance<FrameAssembler.Event.Complete>().map { it.bytes.toHex() },
        )
        // Second header splits cleanly into its own frame.
        val a2 = FrameAssembler(lengthOf = CrpProtocol::frameLength)
        val ev2 = a2.push(hex("FD DA 10 07 02 0E 01")) + a2.push(hex("FD DA 10 07 01 09 4A"))
        assertEquals(
            listOf("FD DA 10 07 02 0E 01", "FD DA 10 07 01 09 4A"),
            ev2.filterIsInstance<FrameAssembler.Event.Complete>().map { it.bytes.toHex() },
        )
    }

    // Real CRP sleep reply (group 2 / cmd 14) from a Colmi R11 on CRP firmware, via PulseLoop.
    private val realNight = hex(
        "0001010702011301013702020901021302022501022d02030201031302031801032103040801040e03043001050002051501052502052d01053403053901061102063301063a03071301072c000805",
    )

    @Test fun realSleepNight() {
        val now = LocalDateTime.of(2025, 8, 18, 10, 0)
        val (day, entries) = CrpProtocol.parseSleep(realNight, now)
        assertEquals(0, day)
        val s = MoyoungSleep.buildSession(entries, "CRP day 0")!!
        assertEquals(LocalDateTime.of(2025, 8, 18, 1, 7), s.start)
        assertEquals(LocalDateTime.of(2025, 8, 18, 8, 5), s.end)
        assertFalse(s.openEnded)
        assertEquals(418L, s.totalSleep.toMinutes())
        val t = s.stageTotals().mapValues { it.value.toMinutes() }
        assertEquals(245L, t[SleepStage.LIGHT])
        assertEquals(110L, t[SleepStage.DEEP])
        assertEquals(63L, t[SleepStage.REM])
    }

    @Test fun sleepAcrossMidnightIsDatedToTheEveningBefore() {
        // day 1, asked at 21:00: band "today" is tomorrow, so day 1 = the night ending this morning.
        val now = LocalDateTime.of(2025, 8, 18, 21, 0)
        val (_, e) = CrpProtocol.parseSleep(hex("01 01 17 00 02 01 1E 00 07 00"), now)
        assertEquals(LocalDateTime.of(2025, 8, 17, 23, 0), e.first().time)
        assertEquals(LocalDateTime.of(2025, 8, 18, 1, 30), e[1].time)
        assertEquals(LocalDateTime.of(2025, 8, 18, 7, 0), e.last().time)
    }

    @Test fun emptyAndBadSleep() {
        assertTrue(CrpProtocol.parseSleep(hex("02"), LocalDateTime.of(2025, 8, 18, 9, 0)).second.isEmpty())
        assertThrows(ProtocolException::class.java) { CrpProtocol.parseSleep(hex("00 01 17"), LocalDateTime.now()) }
        assertThrows(ProtocolException::class.java) { CrpProtocol.parseSleep(ByteArray(0), LocalDateTime.now()) }
    }

    @Test fun rollover() {
        assertTrue(CrpProtocol.nearSleepRollover(LocalDateTime.of(2025, 1, 1, 19, 57)))
        assertTrue(CrpProtocol.nearSleepRollover(LocalDateTime.of(2025, 1, 1, 20, 4)))
        assertFalse(CrpProtocol.nearSleepRollover(LocalDateTime.of(2025, 1, 1, 20, 5)))
    }

    @Test fun logLabelsCrpFrames() {
        val log = BleLog(clock = { 0L })
        log.rxFrame(hex("FD DA 10 07 01 09 4A"))
        assertTrue(log.entries.value.last().format(), log.entries.value.last().format().contains("CRP 1/9 MEASURE_HR"))
    }

    // ---- frames from the Da Halo capture of the LC116, 2026-12-11 ----

    @Test fun alarmSetMatchesDaHalo() {
        // Da Halo: slot 0, 07:15, Mon+Wed+Fri, on  ->  9/1  00 00 01 02 07 0F 00 00 AA
        val a = BandAlarm(0, true, 7, 15, setOf(java.time.DayOfWeek.MONDAY, java.time.DayOfWeek.WEDNESDAY, java.time.DayOfWeek.FRIDAY))
        assertEquals("FD DA 10 0F 09 01 00 00 01 02 07 0F 00 00 AA", enc(CrpProtocol.setAlarm(a)))
        assertEquals("FD DA 10 0F 09 01 00 00 01 02 07 10 00 00 AA", enc(CrpProtocol.setAlarm(a.copy(minute = 16))))
    }

    @Test fun oneShotAlarmIsRefusedOnCrp() {
        assertThrows(ProtocolException::class.java) { CrpProtocol.setAlarm(BandAlarm(0, true, 7, 0, emptySet())) }
    }

    @Test fun alarmListFromCapture() {
        assertEquals("FD DA 10 07 09 01 03", enc(CrpProtocol.queryAlarms()))
        assertTrue(CrpProtocol.decodeAlarmList(CrpProtocol.decodeFrame(hex("FD DA 10 08 09 01 03 00"))).isEmpty())
        val f = CrpProtocol.decodeFrame(hex("FD DA 10 10 09 01 03 01 00 01 02 07 10 00 00 AA"))
        val list = CrpProtocol.decodeAlarmList(f)
        assertEquals(1, list.size)
        val a = list[0]
        assertEquals(0, a.slot)
        assertTrue(a.enabled)
        assertEquals(7, a.hour)
        assertEquals(16, a.minute)
        assertEquals(setOf(java.time.DayOfWeek.MONDAY, java.time.DayOfWeek.WEDNESDAY, java.time.DayOfWeek.FRIDAY), a.days)
        assertThrows(ProtocolException::class.java) { CrpProtocol.decodeAlarmList(CrpProtocol.decodeFrame(hex("FD DA 10 09 09 01 03 01 00"))) }
    }

    @Test fun bindFrames() {
        assertEquals("FD DA 10 07 01 29 00", enc(CrpProtocol.queryBindState()))
        // Dummy key; the real one stays in the phone's settings.
        assertEquals("FD DA 10 10 01 29 01 08 31 32 33 34 35 36 37 38", enc(CrpProtocol.presentBindKey("12345678")))
        assertThrows(IllegalArgumentException::class.java) { CrpProtocol.presentBindKey("1234") }
        assertThrows(IllegalArgumentException::class.java) { CrpProtocol.presentBindKey("1234567a") }
    }

    @Test fun capturedSetTime() {
        // Da Halo 17:54:35 local -> 1/1 5B C8 1B 6B 08
        assertEquals("FD DA 10 0B 01 01 5B C8 1B 6B 08", enc(CrpProtocol.setTime(LocalDateTime.of(2026, 12, 11, 17, 54, 35))))
    }

    @Test fun capturedHeartRateAndSleepQueries() {
        assertEquals(92, CrpProtocol.decodeHeartRate(CrpProtocol.decodeFrame(hex("FD DA 10 07 01 09 5C"))))
        assertEquals("FD DA 10 06 07 04", enc(CrpProtocol.querySleep7(CrpCmd.SLEEP_LIST)))
        assertEquals("FD DA 10 06 03 04", enc(CrpProtocol.queryFwHash()))
        assertEquals("FD DA 10 07 09 02 00", enc(CrpProtocol.findDevice(false)))
    }

    @Test fun lc116StepsPush() {
        // FDD1 notification from the LC116, 2026-12-11 18:37:53
        val r = MoyoungProtocol.decodeSteps(hex("6E 03 00 4C 02 00 30 00 00"))
        assertEquals(878, r.steps)
        assertEquals(588, r.distanceMeters)
        assertEquals(48, r.calories)
    }

    @Test fun lc116AlarmListWithTwoAlarms() {
        // Reply after Band Probe set slot 1 to 18:41 Mon-Fri; slot 0 is Da Halo's 07:16 Mon/Wed/Fri.
        val f = CrpProtocol.decodeFrame(hex("FD DA 10 18 09 01 03 02 00 01 02 07 10 00 00 AA 01 01 02 12 29 00 00 BE"))
        val list = CrpProtocol.decodeAlarmList(f)
        assertEquals(listOf(0, 1), list.map { it.slot })
        assertEquals(18, list[1].hour)
        assertEquals(41, list[1].minute)
        assertEquals(5, list[1].days.size)
        assertFalse(java.time.DayOfWeek.SATURDAY in list[1].days)
    }

    @Test fun vibrationStrengthFromCapture() {
        // Da Halo, 2026-12-11 18:46-18:49: query 9/0 01 -> 01 02, set 9/0 00 03, query -> 01 03
        assertEquals("FD DA 10 07 09 00 01", enc(CrpProtocol.queryVibration()))
        assertEquals("FD DA 10 08 09 00 00 03", enc(CrpProtocol.setVibration(3)))
        assertEquals(2, CrpProtocol.decodeVibration(CrpProtocol.decodeFrame(hex("FD DA 10 08 09 00 01 02"))))
        assertEquals(3, CrpProtocol.decodeVibration(CrpProtocol.decodeFrame(hex("FD DA 10 08 09 00 01 03"))))
        assertThrows(ProtocolException::class.java) { CrpProtocol.setVibration(4) }
        assertEquals("FD DA 10 08 09 00 00 00", enc(CrpProtocol.setVibration(0))) // off, as Da Halo sent at 22:25
        assertEquals("FD DA 10 08 09 00 00 01", enc(CrpProtocol.setVibration(1)))
        assertThrows(ProtocolException::class.java) { CrpProtocol.setVibration(5) }
    }

    @Test fun spo2AndStressFromCapture() {
        // Da Halo, 2026-12-11 18:47: TX 1/11 01 -> 43 s later RX 1/11 61; TX 1/14 01 -> 31 s later RX 1/14 2D
        assertEquals("FD DA 10 07 01 0B 01", enc(CrpProtocol.measureSpO2()))
        assertEquals("FD DA 10 07 01 0E 01", enc(CrpProtocol.measureStress()))
        assertEquals(97, CrpProtocol.decodeSpO2(CrpProtocol.decodeFrame(hex("FD DA 10 07 01 0B 61"))))
        assertEquals(45, CrpProtocol.decodeStress(CrpProtocol.decodeFrame(hex("FD DA 10 07 01 0E 2D"))))
        assertNull(CrpProtocol.decodeSpO2(CrpProtocol.decodeFrame(hex("FD DA 10 07 01 0B FF"))))
        assertNull(CrpProtocol.decodeStress(CrpProtocol.decodeFrame(hex("FD DA 10 07 01 0E FF"))))
        assertNull(CrpProtocol.decodeStress(CrpProtocol.decodeFrame(hex("FD DA 10 07 01 0E 00"))))
        // A heart-rate frame is not an SpO2 value.
        assertNull(CrpProtocol.decodeSpO2(CrpProtocol.decodeFrame(hex("FD DA 10 07 01 09 61"))))
    }

    @Test fun hrTimelinePage() {
        val body = ByteArray(144) { i -> if (i == 0) 0x48 else if (i == 143) 0xFF.toByte() else 0 }
        val f = Frame(15, byteArrayOf(0, 1) + body, 2)
        val page = CrpProtocol.decodeTimingHr(f)
        assertEquals(0, page.day)
        assertEquals(1, page.page)
        assertEquals(72, page.bpm[0])
        assertEquals(0, page.bpm[143]) // 0xFF = no value
        assertThrows(ProtocolException::class.java) { CrpProtocol.decodeTimingHr(Frame(15, byteArrayOf(0, 1, 2), 2)) }
        // Captured 18:49: days without a log answer with just [day, page].
        val empty = CrpProtocol.decodeTimingHr(Frame(15, byteArrayOf(3, 1), 2))
        assertEquals(3, empty.day)
        assertTrue(empty.bpm.all { it == 0 })
        // Pages of the same day are told apart by the second byte.
        val q1 = CrpProtocol.queryTimingHr(0, 1)
        assertTrue(CrpProtocol.matches(f, q1))
        assertFalse(CrpProtocol.matches(f, CrpProtocol.queryTimingHr(0, 0)))
    }

    @Test fun hrTimelineFromApp1945Sync() {
        // Real reply, 2026-12-11 19:45: day 0, page 1 (12:00-23:55).
        val vals = "6F 46 65 5E 42 50 5E 00 00 5F 5E 55 58 4C 65 48 57 5E 62 6D 5F 65 51 61 56 6D 43 61 67 62 5C 41 41 5C " +
            "5C 66 60 57 5C 45 5B 61 6E 5A 59 4F 5E 58 77 60 6D 73 62 74 61 00 4C 66"
        val body = ByteArray(34) + hex(vals) + ByteArray(144 - 34 - 58)
        val page = CrpProtocol.decodeTimingHr(Frame(15, byteArrayOf(0, 1) + body, 2))
        val idx = page.bpm.indices.filter { page.bpm[it] > 0 }
        assertEquals(34, idx.first())   // 12:00 + 34 x 5 min = 14:50
        assertEquals(91, idx.last())    // 19:35
        assertEquals(55, idx.size)
        assertEquals(111, page.bpm[34])
        assertEquals(119, page.bpm.max())
    }

    @Test fun historyLogQueriesMatchDaHalo() {
        assertEquals("FD DA 10 07 02 0D 03", enc(CrpProtocol.queryDaySummary(3)))
        assertEquals("FD DA 10 08 02 10 00 02", enc(CrpProtocol.queryHrvLog(0, 2)))
        assertEquals("FD DA 10 07 02 12 00", enc(CrpProtocol.queryHalfHourLog(0)))
        assertEquals("FD DA 10 08 02 13 06 07", enc(CrpProtocol.queryMinuteLog(6, 7)))
        assertEquals("FD DA 10 06 02 1D", enc(CrpProtocol.queryFeatures()))
        // Only the ranges Da Halo used.
        assertThrows(IllegalArgumentException::class.java) { CrpProtocol.queryMinuteLog(7, 0) }
        assertThrows(IllegalArgumentException::class.java) { CrpProtocol.queryHrvLog(0, 4) }
        assertThrows(IllegalArgumentException::class.java) { CrpProtocol.queryMinuteLog(0, 8) }
    }

    @Test fun halfHourLogFromCapture() {
        // 18:49:42 RX 2/18 day 0: values from 14:30 to 18:30.
        val body = ByteArray(58) + hex("07 00 09 00 22 00 AC 00 0D 03 AA 02 9E 04 CB 01 B7 00") + ByteArray(96 - 58 - 18)
        val q = CrpProtocol.queryHalfHourLog(0)
        val f = Frame(18, byteArrayOf(0) + body, 2)
        assertTrue(CrpProtocol.matches(f, q))
        val page = CrpProtocol.decodeLogPage(f, CrpCmd.QUERY_HALF_HOURS, 1, 96)
        val v = CrpProtocol.decodeHalfHours(page.body!!)
        assertEquals(7, v[29])     // 14:30
        assertEquals(781, v[33])   // 16:30
        assertEquals(1182, v[35])  // 17:30
        assertEquals(183, v[37])   // 18:30
        assertEquals(3509, v.sum())
    }

    @Test fun pagedLogsFromCapture() {
        // 18:49:43 RX 2/16 day 0 page 2: values at slots 96, 108, 120, 132 = 16:00, 16:30, 17:00, 17:30.
        val hrv = ByteArray(144).also { it[96] = 0x2D; it[108] = 0x2B; it[120] = 0x17; it[132] = 0x2E }
        val f = Frame(16, byteArrayOf(0, 2) + hrv, 2)
        assertTrue(CrpProtocol.matches(f, CrpProtocol.queryHrvLog(0, 2)))
        assertFalse(CrpProtocol.matches(f, CrpProtocol.queryHrvLog(0, 3)))
        val p = CrpProtocol.decodeLogPage(f, CrpCmd.QUERY_TIMING_HRV, 2, 144)
        assertEquals(2, p.page)
        assertEquals(45, p.body!![96].toInt())
        // Days without a log: header only.
        assertNull(CrpProtocol.decodeLogPage(Frame(19, byteArrayOf(1, 7), 2), CrpCmd.QUERY_MINUTES, 2, 180).body)
        assertThrows(ProtocolException::class.java) {
            CrpProtocol.decodeLogPage(Frame(19, byteArrayOf(0, 1, 2, 3), 2), CrpCmd.QUERY_MINUTES, 2, 180)
        }
    }

    @Test fun bandSettingsFromCapture() {
        // Da Halo 22:25 (Prague): 1/4 01 0A 16 3C 32, 1/5 01 A1, 1/7 01; replies 2/4, 2/5, 2/7.
        assertEquals("FD DA 10 0B 01 04 01 0A 16 3C 32", enc(CrpProtocol.setSedentary(CrpProtocol.Sedentary(true, 10, 22))))
        assertEquals("FD DA 10 0B 01 04 00 0A 16 3C 32", enc(CrpProtocol.setSedentary(CrpProtocol.Sedentary(false, 10, 22))))
        assertEquals(CrpProtocol.Sedentary(false, 10, 20), CrpProtocol.decodeSedentary(Frame(4, hex("00 0A 14 3C 32"), 2)))
        assertThrows(IllegalArgumentException::class.java) { CrpProtocol.setSedentary(CrpProtocol.Sedentary(true, 10, 22, intervalMin = 30)) }
        assertThrows(IllegalArgumentException::class.java) { CrpProtocol.setSedentary(CrpProtocol.Sedentary(true, 22, 10)) }

        assertEquals("FD DA 10 08 01 05 01 A1", enc(CrpProtocol.setHrAlert(CrpProtocol.HrAlert(true, 161))))
        assertEquals("FD DA 10 08 01 05 00 A1", enc(CrpProtocol.setHrAlert(CrpProtocol.HrAlert(false, 161))))
        assertEquals(CrpProtocol.HrAlert(false, 160), CrpProtocol.decodeHrAlert(Frame(5, hex("00 A0"), 2)))

        assertEquals("FD DA 10 07 01 07 01", enc(CrpProtocol.setHrvInterval(1)))
        assertEquals("FD DA 10 07 01 07 06", enc(CrpProtocol.setHrvInterval(6)))
        assertThrows(IllegalArgumentException::class.java) { CrpProtocol.setHrvInterval(3) }
        assertEquals(1, CrpProtocol.decodeHrvInterval(Frame(7, hex("01"), 2)))
        assertEquals("FD DA 10 06 02 04", enc(CrpProtocol.querySedentary()))
    }

    @Test fun userProfileLayout() {
        // Layout from Da Halo's 1/0; made-up values here (the real ones are personal).
        assertEquals("FD DA 10 0B 01 00 B4 4B 1E 01 4B", enc(CrpProtocol.setUserInfo(CrpProtocol.Profile(180, 75, 30, 1, 75))))
        assertThrows(IllegalArgumentException::class.java) { CrpProtocol.setUserInfo(CrpProtocol.Profile(180, 75, 30, 2, 75)) }
        assertThrows(IllegalArgumentException::class.java) { CrpProtocol.setUserInfo(CrpProtocol.Profile(250, 75, 30, 0, 75)) }
    }

    // ------------------------------------------------------------ band sleep record (made-up times)

    private fun le32(v: Long) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    private fun bandTs(t: LocalDateTime) = t.toEpochSecond(java.time.ZoneOffset.ofHours(8))

    @Test fun sleepSessionUsesTheSetTimeClock() {
        val start = LocalDateTime.of(2026, 1, 5, 23, 40)
        val end = LocalDateTime.of(2026, 1, 6, 7, 15)
        val p = ByteArray(4) + le32(bandTs(start)) + le32(bandTs(end)) + byteArrayOf(0)
        assertEquals(13, p.size)
        assertEquals(CrpProtocol.BandSleep(start, end), CrpProtocol.decodeSleepSession(p))
        // setTime writes the same number for the same clock time
        val st = CrpProtocol.setTime(start).payload
        assertEquals(le32(bandTs(start)).toList(), st.copyOfRange(0, 4).toList())
    }

    @Test fun emptySleepSessionIsNull() {
        assertNull(CrpProtocol.decodeSleepSession(ByteArray(13)))
        assertNull(CrpProtocol.decodeSleepSession(ByteArray(12)))
    }

    @Test fun sleepStartListKeepsNonEmptySlots() {
        val t = LocalDateTime.of(2026, 1, 5, 23, 40)
        val p = ByteArray(116) + le32(bandTs(t))
        assertEquals(listOf(t), CrpProtocol.decodeSleepStarts(p))
        assertEquals(emptyList<LocalDateTime>(), CrpProtocol.decodeSleepStarts(ByteArray(120)))
    }

    @Test fun hrvLogValuesAreLittleEndianU16() {
        val body = byteArrayOf(0x27, 0, 0x34, 0, 0x2C, 0x01, 0, 0)
        assertEquals(listOf(39, 52, 300, 0), CrpProtocol.decodeU16Le(body).toList())
    }

    private fun f32(v: Float) = le32(java.lang.Float.floatToIntBits(v).toLong() and 0xFFFFFFFFL)

    @Test fun sleepSummaryAndStageQueriesCarryTheSlot() {
        assertEquals("FD DA 10 07 07 05 1D", enc(CrpProtocol.querySleepSummary(29)))
        assertEquals("FD DA 10 07 07 06 1D", enc(CrpProtocol.querySleepStages(29)))
        assertThrows(IllegalArgumentException::class.java) { CrpProtocol.querySleepStages(30) }
    }

    @Test fun sleepSummaryHasMinutesAsleepAndEfficiency() {
        val start = LocalDateTime.of(2026, 1, 5, 23, 40)
        val end = LocalDateTime.of(2026, 1, 6, 6, 50)                       // 430 min in bed
        val p = byteArrayOf(0x1D, 1) + le32(bandTs(start)) + le32(bandTs(end)) + f32(400f) + f32(400f / 430f) + ByteArray(4)
        assertEquals(22, p.size)
        assertEquals(CrpProtocol.SleepSummary(29, start, end, 400, 93), CrpProtocol.decodeSleepSummary(p))
        assertNull(CrpProtocol.decodeSleepSummary(ByteArray(22)))
    }

    @Test fun sleepStagesAreTransitionsAcrossMidnight() {
        val start = LocalDateTime.of(2026, 1, 5, 23, 40)
        val end = LocalDateTime.of(2026, 1, 6, 6, 50)
        val p = byteArrayOf(0x1D, 0, 23, 40, 1, 23, 55, 2, 0, 30, 3, 2, 0, 1, 2, 40, 0, 6, 50)
        val b = CrpProtocol.decodeSleepStages(p, start, end)!!
        assertEquals(listOf(SleepStage.AWAKE, SleepStage.LIGHT, SleepStage.DEEP, SleepStage.REM, SleepStage.LIGHT), b.map { it.stage })
        assertEquals(LocalDateTime.of(2026, 1, 6, 0, 30), b[2].start)
        assertEquals(end, b.last().end)
        assertEquals(15L, b[0].duration.toMinutes())
        assertNull(CrpProtocol.decodeSleepStages(byteArrayOf(0x1D, 1, 25, 0), start, end))   // hour 25
        assertNull(CrpProtocol.decodeSleepStages(byteArrayOf(0x1D, 1, 2), start, end))       // not triples
    }

    @Test fun sleepReplyMustEchoTheSlot() {
        val q = CrpProtocol.querySleepStages(29)
        assertTrue(CrpProtocol.matches(Frame(CrpCmd.SLEEP_STAGES, byteArrayOf(29, 0, 23, 40), CrpCmd.GROUP_SLEEP7), q))
        assertFalse(CrpProtocol.matches(Frame(CrpCmd.SLEEP_STAGES, byteArrayOf(28, 0, 23, 40), CrpCmd.GROUP_SLEEP7), q))
    }

    @Test fun sleepSlotsListTheFilledOnes() {
        val t = LocalDateTime.of(2026, 1, 5, 23, 40)
        assertEquals(listOf(29 to t), CrpProtocol.sleepSlots(ByteArray(116) + le32(bandTs(t))))
    }
}
