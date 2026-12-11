package com.bandprobe.band

import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/*
 * Sleep history decoding, ported from Gadgetbridge:
 *   FetchDataOperation.handlePacket()      (which request maps to which day, daysAgoOffset)
 *   MoyoungDeviceSupport.handleSleepHistory() (triples, "start_h >= 20 is the evening before")
 *
 * Payload = repeated {stage, start_hour, start_minute}. Each triple is a transition: the stage
 * lasts until the next triple. Stage codes: 0 awake (SOBER), 1 light, 2 deep (RESTFUL), 3 REM.
 */

enum class SleepStage(val code: Int, val label: String) {
    AWAKE(0, "awake"), LIGHT(1, "light"), DEEP(2, "deep"), REM(3, "REM"), UNKNOWN(-1, "unknown");

    companion object {
        fun of(code: Int) = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

/** Which sleep request a payload came from. */
enum class SleepRequest(val daysAgo: Int, val label: String) {
    TODAY(0, "today (0x32)"),
    YESTERDAY(1, "yesterday (0x33 03)"),
    DAY_BEFORE(2, "day before (0x33 04)"),
}

data class SleepEntry(val stage: SleepStage, val rawStage: Int, val time: LocalDateTime)

data class SleepBlock(val stage: SleepStage, val start: LocalDateTime, val end: LocalDateTime) {
    val duration: Duration get() = Duration.between(start, end)
}

data class SleepSession(
    /** Which request the data came from, e.g. "today (0x32)" or "CRP day 0". */
    val source: String,
    val start: LocalDateTime,
    val end: LocalDateTime,
    val blocks: List<SleepBlock>,
    /** True if the last entry is not "awake", so the real end time is unknown. */
    val openEnded: Boolean,
    val warnings: List<String>,
) {
    val totalSleep: Duration get() = blocks.filter { it.stage != SleepStage.AWAKE }.fold(Duration.ZERO) { a, b -> a + b.duration }
    val inBed: Duration get() = Duration.between(start, end)
    fun stageTotals(): Map<SleepStage, Duration> =
        blocks.groupBy { it.stage }.mapValues { (_, v) -> v.fold(Duration.ZERO) { a, b -> a + b.duration } }
}

object MoyoungSleep {

    /**
     * Gadgetbridge: "For sleep, the watch considers 20h/8pm and later to be 'yesterday'", so
     * past-day requests made at 20:00 or later are shifted by one day. Today's request is not.
     */
    fun daysAgoFor(request: SleepRequest, now: LocalDateTime): Int {
        if (request == SleepRequest.TODAY) return 0
        val offset = if (now.hour + 4 >= 24) 1 else 0
        return request.daysAgo - offset
    }

    /** Strip the leading arg byte of a CMD_SYNC_PAST_SLEEP_AND_STEP response. */
    fun sleepDataFromFrame(frame: Frame): ByteArray = when (frame.cmd) {
        MoyoungCmd.SYNC_SLEEP -> frame.payload
        MoyoungCmd.SYNC_PAST_SLEEP_AND_STEP -> {
            if (frame.payload.isEmpty()) throw ProtocolException("empty 0x33 response (no arg byte)")
            frame.payload.copyOfRange(1, frame.payload.size)
        }
        else -> throw ProtocolException("not a sleep frame: ${MoyoungCmd.label(frame.cmd)}")
    }

    /** Decode triples into timestamped transitions. */
    fun parseEntries(data: ByteArray, request: SleepRequest, now: LocalDateTime): List<SleepEntry> {
        if (data.size % 3 != 0) throw ProtocolException("sleep payload should be divisible by 3, got ${data.size} bytes")
        val day: LocalDate = now.toLocalDate().minusDays(daysAgoFor(request, now).toLong())
        return (0 until data.size / 3).map { i ->
            val type = data[3 * i].toInt() and 0xFF
            val h = data[3 * i + 1].toInt() and 0xFF
            val m = data[3 * i + 2].toInt() and 0xFF
            if (h > 23 || m > 59) throw ProtocolException("entry $i has invalid time $h:$m")
            var t = LocalDateTime.of(day, LocalTime.of(h, m))
            if (h >= 20) t = t.minusDays(1) // evening sleep belongs to the night before
            SleepEntry(SleepStage.of(type), type, t)
        }
    }

    /** Turn the transitions of one request into a session, or null if there is no sleep data. */
    fun buildSession(entries: List<SleepEntry>, source: String): SleepSession? {
        if (entries.isEmpty()) return null
        val warnings = mutableListOf<String>()
        val unknown = entries.filter { it.stage == SleepStage.UNKNOWN }.map { it.rawStage }.distinct()
        if (unknown.isNotEmpty()) warnings += "unknown stage code(s): $unknown"
        val sorted = if (entries.zipWithNext().any { (a, b) -> b.time < a.time }) {
            warnings += "entries were not in time order; sorted"
            entries.sortedBy { it.time }
        } else entries
        val blocks = sorted.zipWithNext().mapNotNull { (a, b) ->
            if (b.time == a.time) null else SleepBlock(a.stage, a.time, b.time)
        }
        val last = sorted.last()
        val openEnded = last.stage != SleepStage.AWAKE
        if (openEnded) warnings += "last entry is ${last.stage.label}, not awake: end time unknown, last stage not counted"
        return SleepSession(source, sorted.first().time, last.time, blocks, openEnded, warnings)
    }

    /** Session that ends latest: "last night" for the timeline. */
    fun lastNight(sessions: List<SleepSession>): SleepSession? = sessions.maxByOrNull { it.end }

    fun formatDuration(d: Duration): String = "%dh %02dm".format(d.toHours(), d.toMinutesPart())
}
