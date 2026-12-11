package com.bandprobe.band

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID

/*
 * Pure encode/decode functions for the Moyoung ("Da Fit" / "Da Halo") BLE protocol.
 *
 * No Android imports in this file: it is unit-tested on the JVM and meant to be copied
 * into Budík unchanged.
 *
 * Everything here is ported from Gadgetbridge's Moyoung driver (AGPL-3.0):
 *   devices/moyoung/MoyoungConstants.java
 *   service/devices/moyoung/MoyoungPacketIn.java / MoyoungPacketOut.java
 *   service/devices/moyoung/MoyoungDeviceSupport.java
 *   service/devices/moyoung/FetchDataOperation.java
 * Only commands that appear there are defined. Do NOT add firmware/OTA, shutdown,
 * factory-reset or watch-face commands to this file.
 */

// ---------------------------------------------------------------------------------------------
// UUIDs
// ---------------------------------------------------------------------------------------------

object MoyoungUuids {
    private fun short(hex: String): UUID = UUID.fromString("0000$hex-0000-1000-8000-00805f9b34fb")

    /** Proprietary Moyoung service. */
    val SERVICE: UUID = short("feea")
    /** Today's steps {steps:uint24, distance:uint24, calories:uint24}, READ + NOTIFY. */
    val CHAR_STEPS: UUID = short("fee1")
    /** Phone -> band, frames written in MTU-sized chunks. */
    val CHAR_DATA_OUT: UUID = short("fee2")
    /** Band -> phone, notifications carrying frame fragments. */
    val CHAR_DATA_IN: UUID = short("fee3")

    val SERVICE_DEVICE_INFO: UUID = short("180a")
    val CHAR_MANUFACTURER_NAME: UUID = short("2a29")
    val CHAR_MODEL_NUMBER: UUID = short("2a24")
    val CHAR_SERIAL_NUMBER: UUID = short("2a25")
    val CHAR_FIRMWARE_REVISION: UUID = short("2a26")
    val CHAR_HARDWARE_REVISION: UUID = short("2a27")
    val CHAR_SOFTWARE_REVISION: UUID = short("2a28")

    val SERVICE_BATTERY: UUID = short("180f")
    val CHAR_BATTERY_LEVEL: UUID = short("2a19")

    val SERVICE_HEART_RATE: UUID = short("180d")
    val CHAR_HEART_RATE_MEASUREMENT: UUID = short("2a37")

    /** Client Characteristic Configuration Descriptor. */
    val CCCD: UUID = short("2902")
}

// ---------------------------------------------------------------------------------------------
// Command bytes (all from MoyoungConstants.java)
// ---------------------------------------------------------------------------------------------

object MoyoungCmd {
    const val SET_ALARM_CLOCK = 0x11            // 17  legacy alarm set
    const val QUERY_ALARM_CLOCK = 0x21          // 33  alarm query (response: same cmd, n*8 bytes)
    const val SYNC_TIME = 0x31                  // 49
    const val SYNC_SLEEP = 0x32                 // 50  today's sleep
    const val SYNC_PAST_SLEEP_AND_STEP = 0x33   // 51  arg 1..4
    const val QUERY_PAST_HEART_RATE_1 = 0x35    // 53
    const val QUERY_MOVEMENT_HEART_RATE = 0x37  // 55
    const val FIND_MY_WATCH = 0x61              // 97  vibrate the band
    const val TRIGGER_MEASURE_HEARTRATE = 0x6D  // 109 {0} start / {0xFF} stop -> {bpm}
    const val ADVANCED_QUERY = 0xB9             // advanced command family

    // CMD_SYNC_PAST_SLEEP_AND_STEP arguments
    const val ARG_YESTERDAY_STEPS = 1
    const val ARG_DAY_BEFORE_YESTERDAY_STEPS = 2
    const val ARG_YESTERDAY_SLEEP = 3
    const val ARG_DAY_BEFORE_YESTERDAY_SLEEP = 4

    // CMD_ADVANCED_QUERY sub-commands
    const val ARG_ADVANCED_SET_ALARM = 0x05
    const val ARG_ADVANCED_QUERY_ALARMS = 0x15
    const val ARG_ALARM_SET = 0x00
    const val ARG_ALARM_DELETE = 0x02
    const val ARG_ALARM_FROM_WATCH = 0x04

    private val names = mapOf(
        SET_ALARM_CLOCK to "SET_ALARM",
        QUERY_ALARM_CLOCK to "QUERY_ALARMS",
        SYNC_TIME to "SYNC_TIME",
        SYNC_SLEEP to "SYNC_SLEEP_TODAY",
        SYNC_PAST_SLEEP_AND_STEP to "SYNC_PAST_SLEEP_STEP",
        QUERY_PAST_HEART_RATE_1 to "PAST_HR_1",
        QUERY_MOVEMENT_HEART_RATE to "MOVEMENT_HR",
        FIND_MY_WATCH to "FIND_BAND",
        TRIGGER_MEASURE_HEARTRATE to "MEASURE_HR",
        ADVANCED_QUERY to "ADVANCED",
        // Known incoming-only / other packets, names only for the log
        0x32 to "SYNC_SLEEP_TODAY",
        0x34 to "LAST_DYNAMIC_RATE",
        0x36 to "PAST_HR_2",
        0x53 to "RETURN_MAIN_SCREEN",
        0x62 to "FIND_MY_PHONE",
        0x64 to "WEATHER_REQUEST",
        0x66 to "CAMERA",
        0x67 to "PHONE_OPERATION",
        0x68 to "TRAINING_START_STOP",
        0x6B to "MEASURE_SPO2",
        0x69 to "MEASURE_BP",
        0xB2 to "WORKOUT_V2",
    )

    fun name(cmd: Int): String = names[cmd and 0xFF] ?: "?"
    fun label(cmd: Int): String = "0x%02X %s".format(cmd and 0xFF, name(cmd))
}

// ---------------------------------------------------------------------------------------------
// Frame layer
// ---------------------------------------------------------------------------------------------

/**
 * V1 = manufacturer name "MOYOUNG": size byte 2 is the constant 16, total length <= 255.
 * V2 = manufacturer name "MOYOUNG-V2": byte 2 is 32 + (length >> 8).
 * UNKNOWN = not detected yet (manufacturer name missing or something else).
 */
enum class ProtocolVersion { V1, V2, UNKNOWN }

/**
 * Which protocol family the band speaks, decided by the proprietary GATT service it exposes:
 * MOYOUNG = service 0xFEEA ("Da Fit", Gadgetbridge's driver), CRP = service 0xFDDA (Moyoung's
 * newer "crrepa" SDK, see CrpProtocol.kt).
 */
enum class BandFamily { MOYOUNG, CRP }

/**
 * A complete decoded frame (header and size stripped). Moyoung frames have only [cmd];
 * CRP frames also have a [group] (>= 0).
 */
class Frame(val cmd: Int, val payload: ByteArray, val group: Int = -1) {
    val label: String get() = if (group >= 0) CrpCmd.label(group, cmd) else MoyoungCmd.label(cmd)
    override fun toString() = "Frame($label, ${payload.toHex()})"
    override fun equals(other: Any?) =
        other is Frame && other.cmd == cmd && other.group == group && other.payload.contentEquals(payload)
    override fun hashCode() = 31 * (31 * cmd + group) + payload.contentHashCode()
}

/** A request to send: command (+ CRP group) + payload + a human label for the log. */
class Command(
    val cmd: Int,
    val payload: ByteArray = ByteArray(0),
    val label: String = MoyoungCmd.name(cmd),
    val group: Int = -1,
) {
    val family: BandFamily get() = if (group >= 0) BandFamily.CRP else BandFamily.MOYOUNG
    val cmdLabel: String get() = if (group >= 0) CrpCmd.label(group, cmd) else MoyoungCmd.label(cmd)
    override fun toString() = "Command($cmdLabel $label, ${payload.toHex()})"
}

class ProtocolException(message: String) : Exception(message)

object MoyoungProtocol {
    const val HEADER_0 = 0xFE
    const val HEADER_1 = 0xEA
    const val HEADER_SIZE = 5 // FE EA size_hi size_lo cmd

    /** Gadgetbridge: "Protocol version is determined by reading manufacturer name." */
    fun detectVersion(manufacturerName: String?): ProtocolVersion {
        val m = manufacturerName?.trim()?.uppercase() ?: return ProtocolVersion.UNKNOWN
        return when {
            m.startsWith("MOYOUNG-V2") -> ProtocolVersion.V2
            m.startsWith("MOYOUNG") -> ProtocolVersion.V1
            else -> ProtocolVersion.UNKNOWN
        }
    }

    /**
     * Build a frame. Port of MoyoungPacketOut.buildPacket(). Gadgetbridge picks the "16" size
     * marker when the write chunk is 20 bytes, and 32+hi otherwise; here the choice is explicit.
     */
    fun encodeFrame(cmd: Int, payload: ByteArray, version: ProtocolVersion): ByteArray {
        val len = payload.size + HEADER_SIZE
        val out = ByteArray(len)
        out[0] = HEADER_0.toByte()
        out[1] = HEADER_1.toByte()
        when (version) {
            ProtocolVersion.V1 -> {
                if (len > 0xFF) throw ProtocolException("frame of $len bytes does not fit the V1 size byte")
                out[2] = 16
            }
            ProtocolVersion.V2, ProtocolVersion.UNKNOWN -> {
                if (len > 0x1FFF) throw ProtocolException("frame of $len bytes too long")
                out[2] = (32 + (len shr 8)).toByte()
            }
        }
        out[3] = (len and 0xFF).toByte()
        out[4] = cmd.toByte()
        payload.copyInto(out, HEADER_SIZE)
        return out
    }

    fun encodeFrame(command: Command, version: ProtocolVersion): ByteArray {
        if (command.group >= 0) throw ProtocolException("${command.cmdLabel} is a CRP command, not classic Moyoung")
        return encodeFrame(command.cmd, command.payload, version)
    }

    /**
     * Total frame length from the first fragment, or -1 if the header is invalid.
     * Port of MoyoungPacketIn.parsePacketLength(); accepts both size styles.
     */
    fun parseFrameLength(bytes: ByteArray): Int {
        if (bytes.size < 4) return -1
        if (bytes[0] != HEADER_0.toByte() || bytes[1] != HEADER_1.toByte()) return -1
        val b2 = bytes[2].toInt() and 0xFF
        val hi = when {
            b2 == 16 -> 0
            b2 < 32 -> return -1
            else -> b2 - 32
        }
        val len = (hi shl 8) or (bytes[3].toInt() and 0xFF)
        return if (len < HEADER_SIZE) -1 else len
    }

    /** Decode a complete frame. Port of MoyoungPacketIn.parsePacket(). */
    fun decodeFrame(bytes: ByteArray): Frame {
        val len = parseFrameLength(bytes)
        if (len < 0) throw ProtocolException("invalid header: ${bytes.toHex()}")
        if (len != bytes.size) throw ProtocolException("size field says $len, got ${bytes.size} bytes")
        return Frame(bytes[4].toInt() and 0xFF, bytes.copyOfRange(HEADER_SIZE, bytes.size))
    }

    /** Split a frame into write chunks. Port of MoyoungPacketOut.getFragment(). */
    fun chunk(frame: ByteArray, chunkSize: Int): List<ByteArray> {
        require(chunkSize > 0) { "chunk size must be > 0" }
        return (frame.indices step chunkSize).map { frame.copyOfRange(it, minOf(it + chunkSize, frame.size)) }
    }

    // -----------------------------------------------------------------------------------------
    // Command encoders
    // -----------------------------------------------------------------------------------------

    /** The band keeps time as seconds "in GMT+8": the local wall clock re-interpreted as UTC+8. */
    fun localToWatchTime(local: LocalDateTime): Long = local.toEpochSecond(ZoneOffset.ofHours(8))

    fun watchTimeToLocal(watchTime: Long): LocalDateTime =
        LocalDateTime.ofEpochSecond(watchTime, 0, ZoneOffset.ofHours(8))

    /** CMD_SYNC_TIME {time >> 24, time >> 16, time >> 8, time, 8}. */
    fun syncTime(local: LocalDateTime): Command {
        val t = localToWatchTime(local)
        val p = byteArrayOf(
            (t shr 24).toByte(), (t shr 16).toByte(), (t shr 8).toByte(), t.toByte(), 8,
        )
        return Command(MoyoungCmd.SYNC_TIME, p, "SYNC_TIME $local")
    }

    /** CMD_FIND_MY_WATCH {}: the band vibrates a few times on its own. */
    fun findBand() = Command(MoyoungCmd.FIND_MY_WATCH, ByteArray(0), "FIND_BAND")

    /** CMD_TRIGGER_MEASURE_HEARTRATE {start ? 0 : -1}; result arrives as the same cmd {bpm}. */
    fun heartRateMeasure(start: Boolean) =
        Command(MoyoungCmd.TRIGGER_MEASURE_HEARTRATE, byteArrayOf(if (start) 0 else -1), if (start) "HR_START" else "HR_STOP")

    fun queryAlarms() = Command(MoyoungCmd.QUERY_ALARM_CLOCK, ByteArray(0), "QUERY_ALARMS")

    /** Legacy alarm set: CMD_SET_ALARM_CLOCK + 8-byte alarm body. */
    fun setAlarmLegacy(alarm: BandAlarm) =
        Command(MoyoungCmd.SET_ALARM_CLOCK, encodeAlarmBody(alarm), "SET_ALARM(0x11) slot ${alarm.slot}")

    /** New alarm set: CMD_ADVANCED_QUERY {0x05, 0x00} + 8-byte alarm body. */
    fun setAlarmAdvanced(alarm: BandAlarm) = Command(
        MoyoungCmd.ADVANCED_QUERY,
        byteArrayOf(MoyoungCmd.ARG_ADVANCED_SET_ALARM.toByte(), MoyoungCmd.ARG_ALARM_SET.toByte()) + encodeAlarmBody(alarm),
        "SET_ALARM(0xB9) slot ${alarm.slot}",
    )

    /** CMD_ADVANCED_QUERY {0x05, 0x02, slot}: Gadgetbridge uses it for unused slots. */
    fun deleteAlarmAdvanced(slot: Int) = Command(
        MoyoungCmd.ADVANCED_QUERY,
        byteArrayOf(MoyoungCmd.ARG_ADVANCED_SET_ALARM.toByte(), MoyoungCmd.ARG_ALARM_DELETE.toByte(), slot.toByte()),
        "DELETE_ALARM(0xB9) slot $slot",
    )

    fun syncSleepToday() = Command(MoyoungCmd.SYNC_SLEEP, ByteArray(0), "SLEEP today")

    fun syncPast(arg: Int): Command {
        require(arg in 1..4) { "arg must be 1..4" }
        val label = when (arg) {
            MoyoungCmd.ARG_YESTERDAY_STEPS -> "STEPS yesterday"
            MoyoungCmd.ARG_DAY_BEFORE_YESTERDAY_STEPS -> "STEPS day-before"
            MoyoungCmd.ARG_YESTERDAY_SLEEP -> "SLEEP yesterday"
            else -> "SLEEP day-before"
        }
        return Command(MoyoungCmd.SYNC_PAST_SLEEP_AND_STEP, byteArrayOf(arg.toByte()), label)
    }

    fun queryMovementHeartRate() = Command(MoyoungCmd.QUERY_MOVEMENT_HEART_RATE, ByteArray(0), "MOVEMENT_HR")

    fun queryPastHeartRate1(index: Int) =
        Command(MoyoungCmd.QUERY_PAST_HEART_RATE_1, byteArrayOf(index.toByte()), "PAST_HR_1[$index]")

    // -----------------------------------------------------------------------------------------
    // Alarms
    // -----------------------------------------------------------------------------------------

    /**
     * 8-byte alarm body: {slot, enabled, repeat, hour, minute, ym, day, weekdayMask}.
     * weekdayMask: SUN=1, MON=2, TUE=4, WED=8, THU=16, FRI=32, SAT=64.
     * repeat: 0 single, 1 every day, 2 other. ym/day only for single alarms:
     * ym = ((year - 2015) << 4) + month(1..12).
     */
    fun encodeAlarmBody(alarm: BandAlarm): ByteArray {
        require(alarm.slot in 0..255) { "slot out of range" }
        require(alarm.hour in 0..23 && alarm.minute in 0..59) { "time out of range" }
        val mask = weekdayMask(alarm.days)
        val repeat = when (mask) {
            0 -> 0
            0x7F -> 1
            else -> 2
        }
        var ym = 0
        var day = 0
        if (mask == 0) {
            val d = alarm.oneShotDate ?: throw ProtocolException("one-shot alarm needs a date")
            ym = ((d.year - 2015) shl 4) + d.monthValue
            day = d.dayOfMonth
        }
        return byteArrayOf(
            alarm.slot.toByte(), if (alarm.enabled) 1 else 0, repeat.toByte(),
            alarm.hour.toByte(), alarm.minute.toByte(), ym.toByte(), day.toByte(), mask.toByte(),
        )
    }

    fun decodeAlarmBody(b: ByteArray): BandAlarm {
        if (b.size != 8) throw ProtocolException("alarm entry must be 8 bytes, got ${b.size}")
        val mask = b[7].toInt() and 0x7F
        val ym = b[5].toInt() and 0xFF
        val day = b[6].toInt() and 0xFF
        val date = if (mask == 0 && ym != 0 && day != 0) {
            runCatching { LocalDate.of(2015 + (ym shr 4), ym and 0x0F, day) }.getOrNull()
        } else null
        return BandAlarm(
            slot = b[0].toInt() and 0xFF,
            enabled = b[1].toInt() != 0,
            hour = b[3].toInt() and 0xFF,
            minute = b[4].toInt() and 0xFF,
            days = daysFromMask(mask),
            oneShotDate = date,
            repeatFlag = b[2].toInt() and 0xFF,
            raw = b.copyOf(),
        )
    }

    /** True if [frame] is an alarm list (CMD_QUERY_ALARM_CLOCK, or 0xB9 0x15 from newer firmware). */
    fun isAlarmResponse(frame: Frame): Boolean =
        frame.cmd == MoyoungCmd.QUERY_ALARM_CLOCK ||
            (frame.cmd == MoyoungCmd.ADVANCED_QUERY && frame.payload.isNotEmpty() &&
                (frame.payload[0].toInt() and 0xFF) == MoyoungCmd.ARG_ADVANCED_QUERY_ALARMS)

    /** Port of MoyoungDeviceSupport.handleGetAlarmsResponse(). */
    fun decodeAlarmList(frame: Frame): List<BandAlarm> {
        val p = frame.payload
        val entries: Int
        val offset: Int
        if (p.size % 8 == 3) {
            // {0x15, 0x04, count, entries...}
            if ((p[0].toInt() and 0xFF) != MoyoungCmd.ARG_ADVANCED_QUERY_ALARMS)
                throw ProtocolException("unexpected alarm sub-type 0x%02X".format(p[0]))
            if ((p[1].toInt() and 0xFF) != MoyoungCmd.ARG_ALARM_FROM_WATCH)
                throw ProtocolException("unexpected alarm argument 0x%02X".format(p[1]))
            entries = p[2].toInt() and 0xFF
            offset = 3
            if (offset + entries * 8 > p.size) throw ProtocolException("alarm count $entries does not fit ${p.size} bytes")
        } else if (p.size % 8 == 0) {
            entries = p.size / 8
            offset = 0
        } else {
            throw ProtocolException("alarm payload has invalid size ${p.size}")
        }
        return (0 until entries).map { decodeAlarmBody(p.copyOfRange(offset + it * 8, offset + it * 8 + 8)) }
    }

    fun weekdayMask(days: Set<DayOfWeek>): Int = days.fold(0) { acc, d ->
        acc or when (d) {
            DayOfWeek.SUNDAY -> 1
            DayOfWeek.MONDAY -> 2
            DayOfWeek.TUESDAY -> 4
            DayOfWeek.WEDNESDAY -> 8
            DayOfWeek.THURSDAY -> 16
            DayOfWeek.FRIDAY -> 32
            DayOfWeek.SATURDAY -> 64
        }
    }

    fun daysFromMask(mask: Int): Set<DayOfWeek> = buildSet {
        if (mask and 1 != 0) add(DayOfWeek.SUNDAY)
        if (mask and 2 != 0) add(DayOfWeek.MONDAY)
        if (mask and 4 != 0) add(DayOfWeek.TUESDAY)
        if (mask and 8 != 0) add(DayOfWeek.WEDNESDAY)
        if (mask and 16 != 0) add(DayOfWeek.THURSDAY)
        if (mask and 32 != 0) add(DayOfWeek.FRIDAY)
        if (mask and 64 != 0) add(DayOfWeek.SATURDAY)
    }

    /** Next date on which hh:mm happens (today if still ahead, otherwise tomorrow). */
    fun nextOneShotDate(now: LocalDateTime, hour: Int, minute: Int): LocalDate {
        val today = now.toLocalDate()
        return if (now.toLocalTime() < java.time.LocalTime.of(hour, minute)) today else today.plusDays(1)
    }

    // -----------------------------------------------------------------------------------------
    // Battery / heart rate / steps
    // -----------------------------------------------------------------------------------------

    /** Battery Level 0x2A19. Some Moyoung firmware adds 100 while charging. */
    fun decodeBattery(value: ByteArray): BatteryReading {
        if (value.isEmpty()) throw ProtocolException("empty battery value")
        val raw = value[0].toInt() and 0xFF
        return if (raw > 100) BatteryReading(raw - 100, charging = true, raw = raw) else BatteryReading(raw, false, raw)
    }

    /** Standard Heart Rate Measurement 0x2A37: flags bit0 selects uint8/uint16. */
    fun decodeStandardHeartRate(value: ByteArray): Int {
        if (value.size < 2) throw ProtocolException("HR measurement too short")
        val flags = value[0].toInt()
        return if (flags and 1 == 0) value[1].toInt() and 0xFF
        else {
            if (value.size < 3) throw ProtocolException("HR measurement too short for uint16")
            (value[1].toInt() and 0xFF) or ((value[2].toInt() and 0xFF) shl 8)
        }
    }

    /** CMD_TRIGGER_MEASURE_HEARTRATE response {bpm}. 0 and 255 are treated as invalid. */
    fun decodeHeartRateResult(frame: Frame): Int? {
        if (frame.cmd != MoyoungCmd.TRIGGER_MEASURE_HEARTRATE || frame.payload.isEmpty()) return null
        val bpm = frame.payload[0].toInt() and 0xFF
        return if (bpm == 0 || bpm == 0xFF) null else bpm
    }

    /** 9 bytes: steps, distance (m), calories as little-endian uint24 (GB handleStepsHistory). */
    fun decodeSteps(data: ByteArray): StepsReading {
        if (data.size != 9) throw ProtocolException("steps payload should have 9 bytes, not ${data.size}")
        fun u24(o: Int) = (data[o].toInt() and 0xFF) or ((data[o + 1].toInt() and 0xFF) shl 8) or ((data[o + 2].toInt() and 0xFF) shl 16)
        return StepsReading(steps = u24(0), distanceMeters = u24(3), calories = u24(6))
    }
}

// ---------------------------------------------------------------------------------------------
// Fragment reassembly
// ---------------------------------------------------------------------------------------------

/**
 * Reassembles notification fragments into frames, for either framing via [lengthOf]
 * (port of MoyoungPacketIn.putFragment, with
 * extra robustness: a new header restarts a stale frame, leftover bytes after a complete frame
 * are treated as the start of the next one, and a half-received frame expires after [staleMs]).
 */
class FrameAssembler(
    private val staleMs: Long = 3000,
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** Total frame length from a header, or -1 if [it] doesn't start a frame. */
    private val lengthOf: (ByteArray) -> Int = MoyoungProtocol::parseFrameLength,
) {
    sealed class Event {
        class Complete(val bytes: ByteArray) : Event()
        class Dropped(val reason: String, val bytes: ByteArray) : Event()
    }

    private var buffer = ByteArray(0)
    private var expected = -1
    private var lastFragmentAt = 0L

    val hasPartial: Boolean get() = buffer.isNotEmpty()

    fun reset() {
        buffer = ByteArray(0)
        expected = -1
    }

    fun push(fragment: ByteArray): List<Event> {
        val events = mutableListOf<Event>()
        val now = clock()
        if (buffer.isNotEmpty() && now - lastFragmentAt > staleMs) {
            events += Event.Dropped("incomplete frame expired after ${now - lastFragmentAt} ms (have ${buffer.size}/$expected)", buffer)
            reset()
        }
        lastFragmentAt = now
        var data = fragment
        while (data.isNotEmpty()) {
            if (buffer.isEmpty()) {
                val len = lengthOf(data)
                if (len < 0) {
                    events += Event.Dropped("fragment without a valid frame header", data)
                    return events
                }
                expected = len
            } else if (lengthOf(data) > 0) {
                // A fresh header while a frame is pending: the previous frame was truncated.
                events += Event.Dropped("new header before previous frame completed (have ${buffer.size}/$expected)", buffer)
                reset()
                continue
            }
            val need = expected - buffer.size
            val take = minOf(need, data.size)
            buffer += data.copyOfRange(0, take)
            data = data.copyOfRange(take, data.size)
            if (buffer.size == expected) {
                events += Event.Complete(buffer)
                reset()
            }
        }
        return events
    }
}

// ---------------------------------------------------------------------------------------------
// Models
// ---------------------------------------------------------------------------------------------

data class BandAlarm(
    val slot: Int,
    val enabled: Boolean,
    val hour: Int,
    val minute: Int,
    val days: Set<DayOfWeek>,
    /** Only for one-shot alarms (no weekdays). */
    val oneShotDate: LocalDate? = null,
    /** Decoded only: byte 2 as reported by the band (0 single, 1 daily, 2 other). */
    val repeatFlag: Int? = null,
    val raw: ByteArray? = null,
) {
    fun describe(): String {
        val time = "%02d:%02d".format(hour, minute)
        val rep = when {
            days.size == 7 -> "every day"
            days.isEmpty() -> "once" + (oneShotDate?.let { " on $it" } ?: "")
            else -> DayOfWeek.entries.filter { it in days }.joinToString(" ") { it.name.take(2).lowercase().replaceFirstChar(Char::uppercase) }
        }
        return "slot $slot: $time ${if (enabled) "ON " else "OFF"} $rep" + (raw?.let { "  [${it.toHex()}]" } ?: "")
    }

    override fun equals(other: Any?): Boolean = other is BandAlarm && slot == other.slot && enabled == other.enabled &&
        hour == other.hour && minute == other.minute && days == other.days && oneShotDate == other.oneShotDate

    override fun hashCode(): Int = listOf(slot, enabled, hour, minute, days, oneShotDate).hashCode()
}

data class BatteryReading(val percent: Int, val charging: Boolean, val raw: Int)

data class StepsReading(val steps: Int, val distanceMeters: Int, val calories: Int)

// ---------------------------------------------------------------------------------------------
// Hex helpers
// ---------------------------------------------------------------------------------------------

fun ByteArray.toHex(separator: String = " "): String = joinToString(separator) { "%02X".format(it.toInt() and 0xFF) }

fun String.hexToBytes(): ByteArray {
    val clean = filter { !it.isWhitespace() && it != ':' }
    require(clean.length % 2 == 0) { "odd hex length" }
    return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
