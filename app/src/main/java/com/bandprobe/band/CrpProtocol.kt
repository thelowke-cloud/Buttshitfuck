package com.bandprobe.band

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID

/*
 * CRP ("crrepa" / CRPsmart) protocol: Moyoung's newer SDK, used by bands/rings that expose the
 * proprietary GATT service 0xFDDA instead of the classic 0xFEEA. The LC116 is one of them
 * (connect log 2026-12-11: services 1800, 1801, 180D, 180F, 180A, FDDA; no FEEA).
 *
 * Gadgetbridge has NO support for this family. Everything here is ported from PulseLoopAndroid
 * (github.com/foureight84/PulseLoopAndroid, CC BY 4.0), files ring/CRPProtocol.kt and
 * ring/CRPDecoder.kt, which port the vendor "Da Rings" app and are confirmed against captures
 * from CRP-firmware Colmi R11 / R100 rings. Not yet confirmed on the LC116 itself.
 *
 * GATT: write -> FDD2 (write without response); notify FDD3 (framed replies), FDD1 (steps
 * push), FDD6 (OTA/recording, unused here). FDD5 is OTA: never written.
 *
 * Frame: FD DA 1x <len> <group> <cmd> <payload...>, len = total bytes incl. the 6-byte header,
 * 9th length bit in bit 0 of byte 2. Replies use the same header and come back on the same
 * group/cmd.
 *
 * LC116 (firmware MOY-XHL2-1.0.0), from a Da Halo HCI capture on 2026-12-11:
 *   - Da Halo opens with a key handshake on 1/41 before anything else. Without it the band
 *     answers group 3 (firmware, battery) but ignores HR, find and all history queries.
 *   - Alarms are 9/1: op 03 = list, op 00 + 8-byte body = set. Same body layout as classic
 *     Moyoung's 0xB9 alarm. The weekday mask had bit 7 set (Mon+Wed+Fri = 0xAA).
 *   - HR 1/9 and find 9/2 are the same bytes as below. Find was sent on, then off 3.5 s later.
 *   - Vibration strength is 9/0 (second capture, 18:47): [01] query -> [01, level]; [00, level]
 *     set (no reply). Da Halo moved it from 2 to 3 and the band kept 3.
 *   - Da Halo never sent 2/14 (ring sleep). Its sync polls 7/4, 7/7, 7/8. After the first
 *     recorded night 7/7 held the sleep's start and end (see decodeSleepSession); 7/8, maybe the
 *     stages, stayed zeros.
 *
 * SAFETY: only the (group, cmd) pairs in [CrpCmd.ALLOWED] can be encoded. Group 3 also holds
 * factory reset (3/0), shutdown (3/1) and restart (3/14); those are named for the log only and
 * [CrpProtocol.encodeFrame] refuses them.
 */

object CrpUuids {
    private fun short(hex: String): UUID = UUID.fromString("0000$hex-0000-1000-8000-00805f9b34fb")
    val SERVICE: UUID = short("fdda")
    val CHAR_STEPS: UUID = short("fdd1")
    val CHAR_WRITE: UUID = short("fdd2")
    val CHAR_REPLY: UUID = short("fdd3")
}

object CrpCmd {
    const val GROUP_DEVICE = 1
    const val GROUP_HISTORY = 2
    const val GROUP_SYSTEM = 3
    const val GROUP_ACTION = 9

    const val SET_TIME = 1                 // 1/1   [epochLE(4), 8]
    const val USER_INFO = 0                // 1/0   [height cm, weight kg, age, sex, step length cm]; sent by Da Halo on every connect
    const val MEASURE_HR = 9               // 1/9   [1 start | 0 stop] -> 1/9 [bpm]
    const val MEASURE_SPO2 = 11            // 1/11  [1] -> ~43 s later 1/11 [percent] (Da Halo, 18:47 capture)
    const val MEASURE_STRESS = 14          // 1/14  [1] -> ~31 s later 1/14 [score]   (Da Halo, 18:48 capture)
    const val QUERY_TIMING_HR_STATE = 6    // 2/6   -> 01 on the LC116 (HR log every 5 min)
    // Band-side settings, set + query pairs from the Da Halo captures (18:47 and 22:24–22:25):
    const val SEDENTARY = 4                // 1/4   [on, startH, endH, 3C, 32]; 2/4 -> same 5 bytes
    const val HR_ALERT = 5                 // 1/5   [on, bpm]; 2/5 -> [on, bpm]
    const val TIMING_HRV = 7               // 1/7   [n]; 2/7 -> [n]. 06 = HRV every 30 min, 01 = every 5 min
    const val QUERY_SLEEP = 14             // 2/14  [day] -> [day, (stage, h, m)*]
    const val QUERY_TIMING_HR = 15         // 2/15  [day, frameIndex] -> [day, frame, 144 x bpm]
    const val QUERY_SUPPORT_SPO2 = 37      // 2/37  -> 0 none, 1 sleep, 2 timing
    // Read-only history queries Da Halo's sync sends (captures 2026-12-11). Meanings are guesses.
    const val QUERY_DAY_SUMMARY = 13       // 2/13  [day 0..6] -> [day, 16 B]; first u32 LE grows like steps
    const val QUERY_TIMING_HRV = 16        // 2/16  [day, page 0..3] -> [day, page, 72 x u16 LE]; one value per 5 min (filled every 5 or 30 min, see 1/7)
    const val QUERY_HALF_HOURS = 18        // 2/18  [day 0..6] -> [day, 48 x u16 LE]; one per half hour, not steps
    const val QUERY_MINUTES = 19           // 2/19  [day, page 0..7] -> [day, page, 180 x byte]; one per minute (activity?)
    const val QUERY_FEATURES = 29          // 2/29  -> 20 B list 01 02 03 … (feature list?)
    const val QUERY_FIRMWARE = 3           // 3/3   -> UTF-8 string
    const val QUERY_BATTERY = 6            // 3/6   -> battery
    const val WEAR_STATE = 7               // 3/7   pushed by the band: [0 off wrist | >0 worn]
    const val FIND_DEVICE = 2              // 9/2   [1 | 0]
    const val BIND_KEY = 41                // 1/41  [00] query -> [00, x]; [01, len, ascii key] -> [01, result]
    const val ALARM = 1                    // 9/1   [03] list -> [03, n, n x 8]; [00, body(8)] set -> list
    const val QUERY_FW_HASH = 4            // 3/4
    const val GROUP_SLEEP7 = 7
    const val SLEEP_LIST = 4               // 7/4   -> 30 x u32 sleep start times, newest last (pushed by the band when a sleep ends)
    const val SLEEP_7_7 = 7                // 7/7   -> [u32 ?] [u32 start] [u32 end] [u8 ?]: the latest sleep
    const val SLEEP_7_8 = 8                // 7/8   (40 B, zeros so far)
    const val SLEEP_SUMMARY = 5            // 7/5   [slot] -> [slot, 01, u32 start, u32 end, f32 minutes asleep, f32 efficiency, ...]
    const val SLEEP_STAGES = 6             // 7/6   [slot] -> [slot, (stage, hour, minute)*]

    const val VIBRATION = 0                // 9/0   [01] query -> [01, level]; [00, level] set
    const val VIB_OP_SET = 0
    const val VIB_OP_QUERY = 1
    /**
     * 2 and 3 seen from Da Halo; 1 accepted and read back (2026-12-11 19:25). 0 = off (Da Halo,
     * 22:25:07, "silent" in its settings). 4 and 5 were tried at the user's request: the band
     * ignored them and kept 3, so 3 is the maximum.
     */
    val VIBRATION_LEVELS = 0..3

    const val ALARM_OP_SET = 0
    const val ALARM_OP_LIST = 3

    /**
     * The only (group, cmd) pairs this app will ever encode. All of them were seen in the Da Halo
     * capture of the LC116 except 3/6 battery (a read-only query from PulseLoop that the band
     * answered) and 2/14 (ring sleep, kept for CRP rings; the LC116 ignores it).
     */
    val ALLOWED: Set<Pair<Int, Int>> = setOf(
        GROUP_DEVICE to SET_TIME,
        GROUP_DEVICE to USER_INFO,
        GROUP_DEVICE to MEASURE_HR,
        GROUP_DEVICE to SEDENTARY,
        GROUP_DEVICE to HR_ALERT,
        GROUP_DEVICE to TIMING_HRV,
        GROUP_HISTORY to SEDENTARY,
        GROUP_HISTORY to HR_ALERT,
        GROUP_HISTORY to TIMING_HRV,
        GROUP_DEVICE to MEASURE_SPO2,
        GROUP_DEVICE to MEASURE_STRESS,
        GROUP_DEVICE to BIND_KEY,
        GROUP_HISTORY to QUERY_TIMING_HR_STATE,
        GROUP_HISTORY to QUERY_SLEEP,
        GROUP_HISTORY to QUERY_TIMING_HR,
        GROUP_HISTORY to QUERY_SUPPORT_SPO2,
        GROUP_HISTORY to QUERY_DAY_SUMMARY,
        GROUP_HISTORY to QUERY_TIMING_HRV,
        GROUP_HISTORY to QUERY_HALF_HOURS,
        GROUP_HISTORY to QUERY_MINUTES,
        GROUP_HISTORY to QUERY_FEATURES,
        GROUP_SYSTEM to QUERY_FIRMWARE,
        GROUP_SYSTEM to QUERY_FW_HASH,
        GROUP_SYSTEM to QUERY_BATTERY,
        GROUP_ACTION to FIND_DEVICE,
        GROUP_ACTION to ALARM,
        GROUP_ACTION to VIBRATION,
        GROUP_SLEEP7 to SLEEP_LIST,
        GROUP_SLEEP7 to SLEEP_7_7,
        GROUP_SLEEP7 to SLEEP_7_8,
        GROUP_SLEEP7 to SLEEP_SUMMARY,
        GROUP_SLEEP7 to SLEEP_STAGES,
    )

    private val names = mapOf(
        (1 to 0) to "SET_USER_INFO", (1 to 1) to "SET_TIME", (1 to 6) to "TIMING_HR", (1 to 7) to "TIMING_HRV",
        (1 to 8) to "TIMING_SPO2", (1 to 9) to "MEASURE_HR", (1 to 10) to "MEASURE_HRV", (1 to 11) to "MEASURE_SPO2",
        (1 to 13) to "TIMING_TEMP", (1 to 14) to "MEASURE_STRESS", (1 to 32) to "MEASURE_TEMP", (1 to 39) to "TIMING_STRESS",
        (2 to 6) to "Q_TIMING_HR_STATE", (2 to 7) to "Q_TIMING_HRV_STATE", (2 to 8) to "Q_TIMING_SPO2_STATE",
        (2 to 14) to "Q_SLEEP", (2 to 15) to "Q_TIMING_HR", (2 to 16) to "Q_TIMING_HRV", (2 to 17) to "Q_TIMING_SPO2",
        (2 to 21) to "Q_TIMING_TEMP_STATE", (2 to 22) to "Q_TEMP_HISTORY", (2 to 37) to "Q_SUPPORT_SPO2",
        (2 to 45) to "Q_TIMING_STRESS_STATE", (2 to 47) to "Q_TIMING_STRESS", (2 to 48) to "Q_SLEEP_STATE",
        (3 to 0) to "FACTORY_RESET(!)", (3 to 1) to "SHUTDOWN(!)", (3 to 3) to "Q_FIRMWARE", (3 to 4) to "Q_FW_HASH",
        (3 to 6) to "Q_BATTERY", (3 to 7) to "WEAR_STATE", (3 to 14) to "RESTART(!)",
        (1 to 41) to "BIND_KEY", (9 to 0) to "VIBRATION", (9 to 1) to "ALARM", (9 to 2) to "FIND_DEVICE",
        (1 to 4) to "SEDENTARY", (2 to 4) to "Q_SEDENTARY", (1 to 5) to "HR_ALERT", (2 to 5) to "Q_HR_ALERT",
        (2 to 13) to "Q_DAY_SUMMARY?", (2 to 18) to "Q_HALF_HOURS?", (2 to 19) to "Q_MINUTES?", (2 to 29) to "Q_FEATURES?",
        (7 to 4) to "SLEEP_LIST", (7 to 5) to "SLEEP_SUMMARY", (7 to 6) to "SLEEP_STAGES", (7 to 7) to "SLEEP_LATEST", (7 to 8) to "SLEEP_7_8?",
    )

    fun name(group: Int, cmd: Int): String = names[group to cmd] ?: "?"
    fun label(group: Int, cmd: Int): String = "%d/%d %s".format(group, cmd, name(group, cmd))
}

object CrpProtocol {
    const val HEADER_SIZE = 6
    private const val H0 = 0xFD
    private const val H1 = 0xDA

    /** Build `FD DA 1x len group cmd payload`. Refuses anything outside [CrpCmd.ALLOWED]. */
    fun encodeFrame(command: Command): ByteArray {
        val group = command.group
        if (group < 0) throw ProtocolException("not a CRP command: ${command.label}")
        if ((group to command.cmd) !in CrpCmd.ALLOWED) {
            throw ProtocolException("refusing to send CRP ${CrpCmd.label(group, command.cmd)}: not on the safe list")
        }
        return rawFrame(group, command.cmd, command.payload)
    }

    /** Framing without the safety check; used by tests and decoders only. */
    internal fun rawFrame(group: Int, cmd: Int, payload: ByteArray): ByteArray {
        val len = payload.size + HEADER_SIZE
        if (len > 0x1FF) throw ProtocolException("CRP frame of $len bytes too long")
        val out = ByteArray(len)
        out[0] = H0.toByte()
        out[1] = H1.toByte()
        out[2] = (0x10 or ((len shr 8) and 1)).toByte()
        out[3] = (len and 0xFF).toByte()
        out[4] = group.toByte()
        out[5] = cmd.toByte()
        payload.copyInto(out, HEADER_SIZE)
        return out
    }

    /** Total frame length from a header, or -1 if [b] doesn't start a CRP frame. */
    fun frameLength(b: ByteArray): Int {
        if (b.size < 4 || (b[0].toInt() and 0xFF) != H0 || (b[1].toInt() and 0xFF) != H1) return -1
        val b2 = b[2].toInt() and 0xFF
        if (b2 and 0xFE != 0x10) return -1
        val len = ((b2 and 1) shl 8) or (b[3].toInt() and 0xFF)
        return if (len < HEADER_SIZE) -1 else len
    }

    fun decodeFrame(bytes: ByteArray): Frame {
        val len = frameLength(bytes)
        if (len < 0) throw ProtocolException("invalid CRP header: ${bytes.toHex()}")
        if (len != bytes.size) throw ProtocolException("CRP size field says $len, got ${bytes.size} bytes")
        return Frame(bytes[5].toInt() and 0xFF, bytes.copyOfRange(HEADER_SIZE, bytes.size), group = bytes[4].toInt() and 0xFF)
    }

    // ------------------------------------------------------------------ commands

    /** Same GMT+8 quirk as classic Moyoung, but the epoch is little-endian here. */
    fun setTime(local: LocalDateTime): Command {
        val t = local.toEpochSecond(ZoneOffset.ofHours(8))
        val p = byteArrayOf(t.toByte(), (t shr 8).toByte(), (t shr 16).toByte(), (t shr 24).toByte(), 8)
        return Command(CrpCmd.SET_TIME, p, "SET_TIME $local", CrpCmd.GROUP_DEVICE)
    }

    fun findDevice(enable: Boolean) =
        Command(CrpCmd.FIND_DEVICE, byteArrayOf(if (enable) 1 else 0), if (enable) "FIND on" else "FIND off", CrpCmd.GROUP_ACTION)

    fun measureHeartRate(start: Boolean) =
        Command(CrpCmd.MEASURE_HR, byteArrayOf(if (start) 1 else 0), if (start) "HR_START" else "HR_STOP", CrpCmd.GROUP_DEVICE)

    /** 1/11 [01]: exactly what Da Halo sent. No stop command was captured; the band ends it itself. */
    fun measureSpO2() = Command(CrpCmd.MEASURE_SPO2, byteArrayOf(1), "SPO2_START", CrpCmd.GROUP_DEVICE)

    /** 1/14 [01]: exactly what Da Halo sent. No stop command was captured; the band ends it itself. */
    fun measureStress() = Command(CrpCmd.MEASURE_STRESS, byteArrayOf(1), "STRESS_START", CrpCmd.GROUP_DEVICE)

    fun queryFirmware() = Command(CrpCmd.QUERY_FIRMWARE, ByteArray(0), "FIRMWARE?", CrpCmd.GROUP_SYSTEM)
    fun queryBattery() = Command(CrpCmd.QUERY_BATTERY, ByteArray(0), "BATTERY?", CrpCmd.GROUP_SYSTEM)

    fun querySleep(day: Int): Command {
        require(day in 0..14) { "day must be 0..14" }
        return Command(CrpCmd.QUERY_SLEEP, byteArrayOf(day.toByte()), "SLEEP day $day", CrpCmd.GROUP_HISTORY)
    }

    // ---- LC116 / Da Halo capture ----

    /** 1/41 [00]: ask the band's key state. Da Halo got [00 01]. */
    fun queryBindState() = Command(CrpCmd.BIND_KEY, byteArrayOf(0), "BIND state?", CrpCmd.GROUP_DEVICE)

    /** 1/41 [01, len, ascii]: present the key Da Halo uses. Da Halo got [01 00] with its current key. */
    fun presentBindKey(key: String): Command {
        require(key.matches(Regex("[0-9]{8}"))) { "key must be 8 digits, like in the Da Halo capture" }
        val k = key.toByteArray(Charsets.US_ASCII)
        return Command(CrpCmd.BIND_KEY, byteArrayOf(1, k.size.toByte()) + k, "BIND key", CrpCmd.GROUP_DEVICE)
    }

    fun queryFwHash() = Command(CrpCmd.QUERY_FW_HASH, ByteArray(0), "FW hash?", CrpCmd.GROUP_SYSTEM)
    fun queryAlarms() = Command(CrpCmd.ALARM, byteArrayOf(CrpCmd.ALARM_OP_LIST.toByte()), "ALARMS?", CrpCmd.GROUP_ACTION)

    /**
     * 9/1 [00, slot, enabled, repeat, hour, minute, 0, 0, mask]. Only weekly alarms (at least one
     * weekday) are allowed: that is the only kind captured. Da Halo used repeat=2 and set bit 7 of
     * the mask, so this does the same.
     */
    fun setAlarm(alarm: BandAlarm): Command {
        if (alarm.days.isEmpty()) throw ProtocolException("one-shot alarms not captured on CRP yet; pick at least one weekday")
        require(alarm.slot in 0..15 && alarm.hour in 0..23 && alarm.minute in 0..59) { "alarm out of range" }
        val body = byteArrayOf(
            alarm.slot.toByte(), if (alarm.enabled) 1 else 0, 2, alarm.hour.toByte(), alarm.minute.toByte(), 0, 0,
            (MoyoungProtocol.weekdayMask(alarm.days) or 0x80).toByte(),
        )
        return Command(CrpCmd.ALARM, byteArrayOf(CrpCmd.ALARM_OP_SET.toByte()) + body, "SET_ALARM ${alarm.describe()}", CrpCmd.GROUP_ACTION)
    }

    fun isAlarmList(f: Frame) =
        f.group == CrpCmd.GROUP_ACTION && f.cmd == CrpCmd.ALARM && f.payload.isNotEmpty() && f.payload[0].toInt() == CrpCmd.ALARM_OP_LIST

    /** [03, n, n x 8-byte body] -> alarms. */
    fun decodeAlarmList(f: Frame): List<BandAlarm> {
        if (!isAlarmList(f)) throw ProtocolException("not a 9/1 alarm list: ${f.payload.toHex()}")
        val p = f.payload
        if (p.size < 2) throw ProtocolException("alarm list too short")
        val n = p[1].toInt() and 0xFF
        if (p.size != 2 + 8 * n) throw ProtocolException("alarm list says $n alarm(s) but has ${p.size - 2} bytes")
        return (0 until n).map { MoyoungProtocol.decodeAlarmBody(p.copyOfRange(2 + 8 * it, 10 + 8 * it)) }
    }

    fun queryVibration() = Command(CrpCmd.VIBRATION, byteArrayOf(CrpCmd.VIB_OP_QUERY.toByte()), "VIBRATION?", CrpCmd.GROUP_ACTION)

    fun setVibration(level: Int): Command {
        if (level !in CrpCmd.VIBRATION_LEVELS) throw ProtocolException("vibration level must be in ${CrpCmd.VIBRATION_LEVELS}")
        return Command(CrpCmd.VIBRATION, byteArrayOf(CrpCmd.VIB_OP_SET.toByte(), level.toByte()), "VIBRATION = $level", CrpCmd.GROUP_ACTION)
    }

    fun isVibrationReply(f: Frame) = f.group == CrpCmd.GROUP_ACTION && f.cmd == CrpCmd.VIBRATION &&
        f.payload.size >= 2 && f.payload[0].toInt() == CrpCmd.VIB_OP_QUERY

    fun decodeVibration(f: Frame): Int {
        if (!isVibrationReply(f)) throw ProtocolException("not a 9/0 vibration reply: ${f.payload.toHex()}")
        return f.payload[1].toInt() and 0xFF
    }

    fun querySleep7(cmd: Int): Command {
        require(cmd in setOf(CrpCmd.SLEEP_LIST, CrpCmd.SLEEP_7_7, CrpCmd.SLEEP_7_8))
        return Command(cmd, ByteArray(0), "SLEEP 7/$cmd", CrpCmd.GROUP_SLEEP7)
    }

    /** A band timestamp (same encoding as [setTime]: local time written as if it were GMT+8). */
    fun bandTime(ts: Long): LocalDateTime = LocalDateTime.ofEpochSecond(ts, 0, ZoneOffset.ofHours(8))

    private fun u32(b: ByteArray, i: Int): Long =
        (b[i].toLong() and 0xFF) or ((b[i + 1].toLong() and 0xFF) shl 8) or ((b[i + 2].toLong() and 0xFF) shl 16) or ((b[i + 3].toLong() and 0xFF) shl 24)

    /** The band's own sleep session (7/7), first seen 12 Dec after a night: start and end of the sleep. */
    data class BandSleep(
        val start: LocalDateTime,
        val end: LocalDateTime,
        /** From 7/5, when read: minutes asleep and efficiency in %. */
        val asleepMin: Int? = null,
        val efficiency: Int? = null,
        /** From 7/6, when read: the stages, start to end. */
        val blocks: List<SleepBlock> = emptyList(),
    )

    /**
     * 7/7 reply, 13 bytes: [u32 ? (0)] [u32 start] [u32 end] [u8 ? (0)], times as in [bandTime].
     * All zeros until the band has recorded a night. It filled in when the sleep ended
     * (start and end matched the per-minute log to within 2 minutes).
     */
    fun decodeSleepSession(payload: ByteArray): BandSleep? {
        if (payload.size != 13) return null
        val start = u32(payload, 4)
        val end = u32(payload, 8)
        if (start == 0L || end <= start || end - start > 20 * 3600) return null
        return BandSleep(bandTime(start), bandTime(end))
    }

    /** 7/4 reply: 30 x u32 slots, sleep start times, newest last; 0 = empty. */
    fun decodeSleepStarts(payload: ByteArray): List<LocalDateTime> =
        (0 until payload.size / 4).map { u32(payload, it * 4) }.filter { it != 0L }.map(::bandTime)

    /** Slot numbers of the 7/4 list that hold a sleep, with their start times. */
    fun sleepSlots(payload: ByteArray): List<Pair<Int, LocalDateTime>> =
        (0 until payload.size / 4).mapNotNull { i -> u32(payload, i * 4).takeIf { it != 0L }?.let { i to bandTime(it) } }

    /** 7/5 [slot]: Da Halo asks it with the 7/4 slot of the night (0x1D = 29, the newest). */
    fun querySleepSummary(slot: Int): Command {
        require(slot in 0..29)
        return Command(CrpCmd.SLEEP_SUMMARY, byteArrayOf(slot.toByte()), "SLEEP summary slot $slot", CrpCmd.GROUP_SLEEP7)
    }

    /** 7/6 [slot]: the stages of that night. */
    fun querySleepStages(slot: Int): Command {
        require(slot in 0..29)
        return Command(CrpCmd.SLEEP_STAGES, byteArrayOf(slot.toByte()), "SLEEP stages slot $slot", CrpCmd.GROUP_SLEEP7)
    }

    data class SleepSummary(val slot: Int, val start: LocalDateTime, val end: LocalDateTime, val asleepMin: Int, val efficiency: Int)

    /**
     * 7/5 reply, 22 bytes: [slot] [01] [u32 start] [u32 end] [f32 LE minutes asleep] [f32 LE efficiency 0..1] [4 x 00].
     * Confirmed on the first capture: efficiency = asleep / (end - start).
     */
    fun decodeSleepSummary(payload: ByteArray): SleepSummary? {
        if (payload.size < 18) return null
        val start = u32(payload, 2)
        val end = u32(payload, 6)
        if (start == 0L || end <= start || end - start > 20 * 3600) return null
        val asleep = java.lang.Float.intBitsToFloat(u32(payload, 10).toInt())
        val eff = java.lang.Float.intBitsToFloat(u32(payload, 14).toInt())
        return SleepSummary(
            payload[0].toInt() and 0xFF, bandTime(start), bandTime(end),
            asleep.takeIf { it.isFinite() && it >= 0 }?.toInt() ?: 0,
            // Rounded down, as Da Halo shows it (0.9697 -> 96 %).
            (eff.takeIf { it.isFinite() } ?: 0f).times(100).toInt().coerceIn(0, 100),
        )
    }

    /**
     * 7/6 reply: [slot] then (stage, hour, minute) triples. Each stage starts at that clock time
     * and lasts until the next; the last entry (awake) is the end. Stage codes as in Gadgetbridge's
     * Moyoung driver: 0 awake, 1 light, 2 deep, 3 REM. Times are walked forward from [start]
     * (they pass midnight). Null if the shape is wrong.
     */
    fun decodeSleepStages(payload: ByteArray, start: LocalDateTime, end: LocalDateTime): List<SleepBlock>? {
        if (payload.size < 4 || (payload.size - 1) % 3 != 0) return null
        val entries = mutableListOf<Pair<SleepStage, LocalDateTime>>()
        var t = start.withSecond(0)
        for (i in 1 until payload.size step 3) {
            val code = payload[i].toInt() and 0xFF
            val h = payload[i + 1].toInt() and 0xFF
            val m = payload[i + 2].toInt() and 0xFF
            if (h > 23 || m > 59) return null
            var at = t.toLocalDate().atTime(h, m)
            if (at.isBefore(t)) at = at.plusDays(1)
            if (java.time.Duration.between(start, at).toHours() > 20) return null
            entries += SleepStage.of(code) to at
            t = at
        }
        val blocks = entries.zipWithNext { (stage, from), (_, to) -> SleepBlock(stage, from, to) }.toMutableList()
        // The last entry marks the end; if the band's end is later, the last stage runs to it.
        val last = entries.last()
        if (last.first != SleepStage.AWAKE && end.isAfter(last.second)) blocks += SleepBlock(last.first, last.second, end)
        return blocks.filter { it.end.isAfter(it.start) }
    }

    fun queryTimingHrState() = Command(CrpCmd.QUERY_TIMING_HR_STATE, ByteArray(0), "HR monitor interval?", CrpCmd.GROUP_HISTORY)
    fun querySupportSpO2() = Command(CrpCmd.QUERY_SUPPORT_SPO2, ByteArray(0), "SpO2 support?", CrpCmd.GROUP_HISTORY)
    fun queryTimingHr(day: Int, frameIndex: Int) = Command(
        CrpCmd.QUERY_TIMING_HR, byteArrayOf(day.toByte(), frameIndex.toByte()), "HR timeline day $day frame $frameIndex", CrpCmd.GROUP_HISTORY,
    )

    private val DAY_INDEXED = setOf(
        CrpCmd.QUERY_SLEEP, CrpCmd.QUERY_TIMING_HR, CrpCmd.QUERY_DAY_SUMMARY, CrpCmd.QUERY_TIMING_HRV, CrpCmd.QUERY_HALF_HOURS, CrpCmd.QUERY_MINUTES,
    )
    private val PAGED = setOf(CrpCmd.QUERY_TIMING_HR, CrpCmd.QUERY_TIMING_HRV, CrpCmd.QUERY_MINUTES)

    /** Reply matcher: same group/cmd; for day-indexed queries the first payload byte echoes the day. */
    fun matches(reply: Frame, request: Command): Boolean {
        if (reply.group != request.group || reply.cmd != request.cmd) return false
        // 7/5 and 7/6 echo the slot they were asked for.
        if (request.group == CrpCmd.GROUP_SLEEP7 && request.cmd in setOf(CrpCmd.SLEEP_SUMMARY, CrpCmd.SLEEP_STAGES)) {
            return reply.payload.isNotEmpty() && reply.payload[0] == request.payload[0]
        }
        val dayIndexed = request.group == CrpCmd.GROUP_HISTORY && request.cmd in DAY_INDEXED
        if (!dayIndexed) return true
        if (reply.payload.isEmpty() || reply.payload[0] != request.payload[0]) return false
        // Paged logs also echo the page: pages of the same day must not be mixed up.
        return request.cmd !in PAGED || (reply.payload.size > 1 && reply.payload[1] == request.payload[1])
    }

    // ------------------------------------------------------------------ decoders

    /** 1/9 result; PulseLoop/vendor accept 40..200, other values (0, 0xFF) mean "no reading". */
    fun decodeHeartRate(f: Frame): Int? {
        if (f.group != CrpCmd.GROUP_DEVICE || f.cmd != CrpCmd.MEASURE_HR || f.payload.isEmpty()) return null
        val v = f.payload[0].toInt() and 0xFF
        return if (v in 40..200) v else null
    }

    /** 1/11 result: percent. Da Halo got 0x61 = 97. Values outside 70..100 (0, 0xFF) mean "no reading". */
    fun decodeSpO2(f: Frame): Int? {
        if (f.group != CrpCmd.GROUP_DEVICE || f.cmd != CrpCmd.MEASURE_SPO2 || f.payload.isEmpty()) return null
        val v = f.payload[0].toInt() and 0xFF
        return if (v in 70..100) v else null
    }

    /** 1/14 result: stress score. Da Halo got 0x2D = 45. 0 and values above 100 (0xFF) mean "no reading". */
    fun decodeStress(f: Frame): Int? {
        if (f.group != CrpCmd.GROUP_DEVICE || f.cmd != CrpCmd.MEASURE_STRESS || f.payload.isEmpty()) return null
        val v = f.payload[0].toInt() and 0xFF
        return if (v in 1..100) v else null
    }

    /**
     * 2/15 reply: [day, page, 144 x bpm]. Day 0 = today, 1 = yesterday … (Da Halo asks 0..6).
     * Page 0 = 00:00–11:55, page 1 = 12:00–23:55, 5-minute slots; 0 = no value. A day the band
     * has no log for comes back as just [day, page] (seen for days 1..6 on the new band).
     */
    class HrTimelinePage(val day: Int, val page: Int, val bpm: IntArray)

    fun decodeTimingHr(f: Frame): HrTimelinePage {
        if (f.group != CrpCmd.GROUP_HISTORY || f.cmd != CrpCmd.QUERY_TIMING_HR) throw ProtocolException("not a 2/15 reply")
        val p = f.payload
        if (p.size != 2 && p.size != 2 + 144) throw ProtocolException("2/15 reply has ${p.size} bytes, expected 2 or 146")
        val bpm = IntArray(144) { i -> (p.getOrNull(2 + i)?.toInt()?.and(0xFF) ?: 0).let { if (it in 30..220) it else 0 } }
        return HrTimelinePage(p[0].toInt() and 0xFF, p[1].toInt() and 0xFF, bpm)
    }

    /**
     * 1/0 user profile, as Da Halo sends it on every connect: height, weight, age, sex, step
     * length. The band uses it for distance and calories. Sex: 0 = male, 1 = female
     * (confirmed against Da Halo's profile screen).
     */
    data class Profile(val heightCm: Int, val weightKg: Int, val age: Int, val sex: Int, val stepCm: Int)

    fun setUserInfo(p: Profile): Command {
        require(p.heightCm in 100..230 && p.weightKg in 30..200 && p.age in 10..99 && p.sex in 0..1 && p.stepCm in 30..120) { "profile out of range" }
        val b = byteArrayOf(p.heightCm.toByte(), p.weightKg.toByte(), p.age.toByte(), p.sex.toByte(), p.stepCm.toByte())
        return Command(CrpCmd.USER_INFO, b, "USER_INFO", CrpCmd.GROUP_DEVICE)
    }

    // ---- band-side settings (Da Halo captures, 2026-12-11 18:47 and 22:24–22:25 Prague) ----

    /**
     * Band's own sedentary reminder. Da Halo: [01|00, 0A, 16, 3C, 32] = on/off, 10:00–22:00,
     * every 60 min, (probably) under 50 steps. Only the hours are changed here, as Da Halo did
     * (20 → 22); interval and step count stay as captured.
     */
    data class Sedentary(val on: Boolean, val startHour: Int, val endHour: Int, val intervalMin: Int = 60, val steps: Int = 50)

    fun querySedentary() = Command(CrpCmd.SEDENTARY, ByteArray(0), "sedentary?", CrpCmd.GROUP_HISTORY)

    fun setSedentary(s: Sedentary): Command {
        require(s.startHour in 0..23 && s.endHour in 1..24 && s.startHour < s.endHour) { "hours out of range" }
        require(s.intervalMin == 60 && s.steps == 50) { "only the captured interval (60 min) and step count (50)" }
        val p = byteArrayOf(if (s.on) 1 else 0, s.startHour.toByte(), s.endHour.toByte(), 0x3C, 0x32)
        return Command(CrpCmd.SEDENTARY, p, "SEDENTARY ${if (s.on) "on" else "off"} ${s.startHour}-${s.endHour}", CrpCmd.GROUP_DEVICE)
    }

    fun decodeSedentary(f: Frame): Sedentary {
        val p = f.payload
        if (f.group != CrpCmd.GROUP_HISTORY || f.cmd != CrpCmd.SEDENTARY || p.size != 5) throw ProtocolException("not a 2/4 reply: ${p.toHex()}")
        val u = p.map { it.toInt() and 0xFF }
        return Sedentary(u[0] != 0, u[1], u[2], u[3], u[4])
    }

    /** Band's own high heart-rate alert: [on, bpm]. Da Halo set 160 (A0) and 161 (A1). */
    data class HrAlert(val on: Boolean, val bpm: Int)

    fun queryHrAlert() = Command(CrpCmd.HR_ALERT, ByteArray(0), "HR alert?", CrpCmd.GROUP_HISTORY)

    fun setHrAlert(a: HrAlert): Command {
        require(a.bpm in 100..200) { "alert level must be 100..200 bpm" }
        return Command(CrpCmd.HR_ALERT, byteArrayOf(if (a.on) 1 else 0, a.bpm.toByte()), "HR_ALERT ${if (a.on) "on" else "off"} ${a.bpm}", CrpCmd.GROUP_DEVICE)
    }

    fun decodeHrAlert(f: Frame): HrAlert {
        val p = f.payload
        if (f.group != CrpCmd.GROUP_HISTORY || f.cmd != CrpCmd.HR_ALERT || p.size != 2) throw ProtocolException("not a 2/5 reply: ${p.toHex()}")
        return HrAlert(p[0].toInt() != 0, p[1].toInt() and 0xFF)
    }

    /** HRV auto-measure interval code. Only the two captured values. */
    val HRV_INTERVALS = mapOf(1 to "every 5 min", 6 to "every 30 min")

    fun queryHrvInterval() = Command(CrpCmd.TIMING_HRV, ByteArray(0), "HRV interval?", CrpCmd.GROUP_HISTORY)

    fun setHrvInterval(code: Int): Command {
        require(code in HRV_INTERVALS) { "HRV interval code must be one of ${HRV_INTERVALS.keys} (as captured)" }
        return Command(CrpCmd.TIMING_HRV, byteArrayOf(code.toByte()), "HRV every ${HRV_INTERVALS[code]}", CrpCmd.GROUP_DEVICE)
    }

    fun decodeHrvInterval(f: Frame): Int {
        if (f.group != CrpCmd.GROUP_HISTORY || f.cmd != CrpCmd.TIMING_HRV || f.payload.size != 1) throw ProtocolException("not a 2/7 reply")
        return f.payload[0].toInt() and 0xFF
    }

    // ---- history logs Da Halo reads; formats from the 18:49 capture, meanings unconfirmed ----

    /** 2/13 [day]: one 16-byte record per day. Da Halo asks days 0..6. */
    fun queryDaySummary(day: Int): Command {
        require(day in 0..6) { "day must be 0..6 (as captured)" }
        return Command(CrpCmd.QUERY_DAY_SUMMARY, byteArrayOf(day.toByte()), "day summary day $day", CrpCmd.GROUP_HISTORY)
    }

    /** 2/16 [day, page]: 4 pages x 72 u16 LE values, one per 5 min. Da Halo asks days 0..6, pages 0..3. */
    /** Little-endian u16 values, as in the 2/16 HRV log. */
    fun decodeU16Le(body: ByteArray): IntArray =
        IntArray(body.size / 2) { (body[2 * it].toInt() and 0xFF) or ((body[2 * it + 1].toInt() and 0xFF) shl 8) }

    fun queryHrvLog(day: Int, page: Int): Command {
        require(day in 0..6 && page in 0..3) { "day 0..6, page 0..3 (as captured)" }
        return Command(CrpCmd.QUERY_TIMING_HRV, byteArrayOf(day.toByte(), page.toByte()), "HRV log day $day page $page", CrpCmd.GROUP_HISTORY)
    }

    /** 2/18 [day]: 48 half-hour values. Da Halo asks days 0..6. */
    fun queryHalfHourLog(day: Int): Command {
        require(day in 0..6) { "day must be 0..6 (as captured)" }
        return Command(CrpCmd.QUERY_HALF_HOURS, byteArrayOf(day.toByte()), "half-hour log day $day", CrpCmd.GROUP_HISTORY)
    }

    /** 2/19 [day, page]: 8 pages x 180 minutes. Da Halo asks days 0..6, pages 0..7. */
    fun queryMinuteLog(day: Int, page: Int): Command {
        require(day in 0..6 && page in 0..7) { "day 0..6, page 0..7 (as captured)" }
        return Command(CrpCmd.QUERY_MINUTES, byteArrayOf(day.toByte(), page.toByte()), "minute log day $day page $page", CrpCmd.GROUP_HISTORY)
    }

    /** 2/29: no payload, answers a 20-byte list. */
    fun queryFeatures() = Command(CrpCmd.QUERY_FEATURES, ByteArray(0), "features?", CrpCmd.GROUP_HISTORY)

    /** A page of a day log: [body] is null when the band has no log for that day (header only). */
    class LogPage(val day: Int, val page: Int, val body: ByteArray?)

    /**
     * Splits a day-log reply into header and body. [headerSize] is 1 for 2/13 and 2/18, 2 for the
     * paged 2/16 and 2/19. [bodySize] is the length seen in the capture; anything else is refused.
     */
    fun decodeLogPage(f: Frame, cmd: Int, headerSize: Int, bodySize: Int): LogPage {
        if (f.group != CrpCmd.GROUP_HISTORY || f.cmd != cmd) throw ProtocolException("not a 2/$cmd reply")
        val p = f.payload
        val day = p.getOrNull(0)?.toInt()?.and(0xFF) ?: throw ProtocolException("empty 2/$cmd reply")
        val page = if (headerSize == 2) p.getOrNull(1)?.toInt()?.and(0xFF) ?: throw ProtocolException("2/$cmd reply without page") else 0
        return when (p.size) {
            headerSize -> LogPage(day, page, null)
            headerSize + bodySize -> LogPage(day, page, p.copyOfRange(headerSize, p.size))
            else -> throw ProtocolException("2/$cmd reply has ${p.size} bytes, expected $headerSize or ${headerSize + bodySize}")
        }
    }

    /** 2/18 body: 48 x u16 little-endian. */
    fun decodeHalfHours(body: ByteArray): IntArray {
        if (body.size != 96) throw ProtocolException("half-hour log must be 96 bytes")
        return IntArray(48) { i -> (body[2 * i].toInt() and 0xFF) or ((body[2 * i + 1].toInt() and 0xFF) shl 8) }
    }

    /** 3/7 push: false = band not on the wrist (spot measurements then return nothing). */
    fun decodeWearState(f: Frame): Boolean? =
        if (f.group == CrpCmd.GROUP_SYSTEM && f.cmd == CrpCmd.WEAR_STATE && f.payload.isNotEmpty()) (f.payload[0].toInt() and 0xFF) != 0 else null

    /** 3/3 reply: bare UTF-8, possibly NUL-padded. */
    fun decodeFirmware(payload: ByteArray): String {
        val dec = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val s = try {
            dec.decode(ByteBuffer.wrap(payload)).toString()
        } catch (_: CharacterCodingException) {
            throw ProtocolException("firmware reply is not UTF-8: ${payload.toHex()}")
        }
        val t = s.trim { it.isWhitespace() || it == '\u0000' }
        if (t.isEmpty() || t.any { it.isISOControl() }) throw ProtocolException("firmware reply is not text: ${payload.toHex()}")
        return t
    }

    /**
     * 2/14 sleep reply: [dayIndex] + N x [stage, hour, minute]. Port of PulseLoop's
     * CRPDecoder.decodeSleep (vendor e1/j): each record is a transition; times are walked as
     * elapsed minutes (wrapping midnight) from the first record. Dating: the band's "today"
     * turns over at 20:00; wake day = bandToday - dayIndex; the first record is placed on the
     * evening before when the night crosses midnight or starts at/after 20:00.
     * Records with impossible times or > 24 h gaps are skipped, like the vendor.
     */
    fun parseSleep(payload: ByteArray, now: LocalDateTime): Pair<Int, List<SleepEntry>> {
        if (payload.isEmpty() || payload.size % 3 != 1) {
            throw ProtocolException("sleep payload must be 1 + 3n bytes, got ${payload.size}")
        }
        val day = payload[0].toInt() and 0xFF
        if (day > 14) throw ProtocolException("sleep day index $day out of range")
        data class Rec(val elapsed: Int, val stage: Int)
        val recs = mutableListOf<Rec>()
        var firstMin = -1
        var lastMin = 0
        var elapsed = 0
        var prevH = 0
        var prevM = 0
        for (k in 0 until (payload.size - 1) / 3) {
            val o = 1 + 3 * k
            val stage = payload[o].toInt() and 0xFF
            val h = payload[o + 1].toInt() and 0xFF
            val m = payload[o + 2].toInt() and 0xFF
            if (h > 23 || m > 59) continue
            if (recs.isEmpty()) {
                firstMin = h * 60 + m
                lastMin = firstMin
                recs += Rec(0, stage)
            } else {
                val wrappedH = if (prevH > h) h + 24 else h
                val dur = (wrappedH - prevH) * 60 + m - prevM
                if (dur < 0 || dur > 24 * 60) continue
                elapsed += dur
                lastMin = h * 60 + m
                recs += Rec(elapsed, stage)
            }
            prevH = h
            prevM = m
        }
        if (recs.isEmpty()) return day to emptyList()
        val bandToday = if (now.hour >= 20) now.toLocalDate().plusDays(1) else now.toLocalDate()
        val wakeDay = bandToday.minusDays(day.toLong())
        val eveningBefore = firstMin > lastMin || firstMin >= 20 * 60
        val anchor = wakeDay.atStartOfDay().plusMinutes((if (eveningBefore) firstMin - 1440 else firstMin).toLong())
        return day to recs.map { SleepEntry(SleepStage.of(it.stage), it.stage, anchor.plusMinutes(it.elapsed.toLong())) }
    }

    /** PulseLoop skips sleep queries within 5 minutes of the 20:00 turnover (wrong-day risk). */
    fun nearSleepRollover(now: LocalDateTime): Boolean = kotlin.math.abs(now.hour * 60 + now.minute - 20 * 60) < 5
}
