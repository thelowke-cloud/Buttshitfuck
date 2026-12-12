package com.bandprobe.health

import com.bandprobe.band.CrpProtocol
import com.bandprobe.band.SleepBlock
import com.bandprobe.band.SleepStage
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/*
 * Sleep, built from logs the band already keeps (2/19 per-minute log, 2/15 HR, 2/16 HRV).
 *
 * The band's own sleep record (7/4, 7/7, 7/8) is still undecoded: it has been all zeros because
 * no night was recorded yet. Until it is, this file ESTIMATES the main sleep from the per-minute
 * log, read as movement (low 7 bits, 0..20; its meaning is not confirmed yet). The estimate gives
 * fell-asleep/woke-up times, time asleep, awake time and efficiency, but no REM/light/deep stages.
 *
 * A "night" is 20:00 the evening before until 12:00 on [Night.date] (Da Halo's chart uses the
 * same 20:00–12:00 axis). It is named after the morning you wake up.
 */

/** Minutes from 20:00 the evening before to 12:00 on the day. */
const val NIGHT_MINUTES = 16 * 60
private const val NIGHT_START_MIN_OF_DAY = 20 * 60

/** How busy one minute was, as the band's per-minute log shows it. */
enum class Activity(val label: String) { NONE("no data"), LITTLE("little activity"), MODERATE("moderate activity"), FREQUENT("frequent activity") }

data class Night(
    /** The morning this night ends on. */
    val date: LocalDate,
    /** [NIGHT_MINUTES] raw per-minute values (0 = no data). */
    val minutes: IntArray,
    /** 192 five-minute HR slots, bpm, 0 = none. */
    val hr: IntArray,
    /** 192 five-minute HRV slots, 0 = none. */
    val hrv: IntArray,
    /** The band's own record of this night's sleep (7/7), if it made one. */
    val band: CrpProtocol.BandSleep? = null,
) {
    val start: LocalDateTime get() = date.minusDays(1).atTime(20, 0)
    val hasData: Boolean get() = minutes.any { it != 0 } || hr.any { it > 0 }

    /** Wall-clock time of minute [m] of this night. */
    fun timeAt(m: Int): LocalDateTime = start.plusMinutes(m.toLong())

    companion object {
        /**
         * Joins the evening part of the previous day's logs (20:00–24:00) with the morning part
         * of [date]'s (00:00–12:00). Missing days count as no data.
         */
        fun of(
            date: LocalDate,
            minutesOf: (LocalDate) -> IntArray?,
            hrOf: (LocalDate) -> IntArray?,
            hrvOf: (LocalDate) -> IntArray?,
            bandSleeps: List<CrpProtocol.BandSleep> = emptyList(),
        ): Night {
            val prev = date.minusDays(1)
            val from = prev.atTime(20, 0)
            val to = date.atTime(12, 0)
            return Night(
                date,
                join(minutesOf(prev), minutesOf(date), 1440),
                join(hrOf(prev), hrOf(date), 288),
                join(hrvOf(prev), hrvOf(date), 288),
                bandSleeps.filter { it.start >= from && it.start < to }.maxByOrNull { Duration.between(it.start, it.end) },
            )
        }

        /** Last 4 h of [evening] + first 12 h of [morning], for logs with [perDay] slots. */
        fun join(evening: IntArray?, morning: IntArray?, perDay: Int): IntArray {
            val from = perDay * NIGHT_START_MIN_OF_DAY / 1440
            val eveningSlots = perDay - from
            val out = IntArray(perDay * NIGHT_MINUTES / 1440)
            if (evening != null && evening.size == perDay) evening.copyInto(out, 0, from, perDay)
            if (morning != null && morning.size == perDay) morning.copyInto(out, eveningSlots, 0, out.size - eveningSlots)
            return out
        }
    }
}

data class SleepEstimate(
    /** Minute of the night (0 = 20:00) the main sleep starts and ends (exclusive). */
    val onset: Int,
    val wake: Int,
    val asleepMin: Int,
    val awakeMin: Int,
    /** Start and end come from the band's own sleep record, not from this estimate. */
    val fromBand: Boolean = false,
    /** The night isn't over yet and the sleep reaches the newest data: you may still be asleep. */
    val ongoing: Boolean,
    val lowestHr: Int?,
    val avgHr: Int?,
    val avgHrv: Int?,
    /** The band's stages (awake/light/deep/REM), when it sent them. */
    val blocks: List<SleepBlock> = emptyList(),
    /** Minutes from going to bed to the first sleep stage, when stages are known. */
    val latencyMin: Int? = null,
    /** The band's own efficiency figure, when it sent one. */
    val bandEfficiency: Int? = null,
) {
    val inBedMin: Int get() = wake - onset
    val efficiency: Int get() = bandEfficiency ?: if (inBedMin == 0) 0 else asleepMin * 100 / inBedMin
    val hasStages: Boolean get() = blocks.isNotEmpty()

    /**
     * Minutes per stage, in the order Da Halo lists them, from falling asleep to the last sleep
     * stage: like Da Halo, the awake time before falling asleep isn't counted as awake.
     */
    fun stageMinutes(): Map<SleepStage, Int> {
        val inSleep = sleepPart(blocks)
        return listOf(SleepStage.AWAKE, SleepStage.REM, SleepStage.LIGHT, SleepStage.DEEP).associateWith { st ->
            inSleep.filter { it.stage == st }.sumOf { it.duration.toMinutes().toInt() }
        }
    }

    companion object {
        /** The blocks from the first to the last non-awake one. */
        fun sleepPart(blocks: List<SleepBlock>): List<SleepBlock> {
            val first = blocks.indexOfFirst { it.stage != SleepStage.AWAKE }
            val last = blocks.indexOfLast { it.stage != SleepStage.AWAKE }
            return if (first < 0) emptyList() else blocks.subList(first, last + 1)
        }
    }
}

object SleepEstimator {
    /** A minute counts as still if the 11-minute average movement is at or below this. */
    const val STILL = 4.0
    /** Wakeful stretches up to this long inside a sleep block don't end it. */
    const val MAX_GAP = 30
    /** The main sleep must have at least this many still minutes. */
    const val MIN_SLEEP = 90

    fun movement(raw: Int): Int? = if (raw == 0) null else raw and 0x7F

    fun activity(raw: Int): Activity = when (val m = movement(raw)) {
        null -> Activity.NONE
        in 0..2 -> Activity.LITTLE
        in 3..8 -> Activity.MODERATE
        else -> Activity.FREQUENT
    }

    /** True per minute when the 11-minute average movement is low. Needs 6 values in the window. */
    fun still(minutes: IntArray): BooleanArray = BooleanArray(minutes.size) { m ->
        var sum = 0
        var n = 0
        for (k in (m - 5)..(m + 5)) {
            val v = minutes.getOrNull(k)?.let(::movement) ?: continue
            sum += v; n++
        }
        n >= 6 && movement(minutes[m]) != null && sum.toDouble() / n <= STILL
    }

    /**
     * The main sleep: runs of still minutes joined across gaps of up to [MAX_GAP] minutes, the
     * block with the most still minutes, if that has at least [MIN_SLEEP]. Null otherwise.
     */
    fun estimate(night: Night, now: LocalDateTime = LocalDateTime.now()): SleepEstimate? {
        val s = still(night.minutes)
        night.band?.let { b -> return fromBand(night, b, s) }
        var best: Triple<Int, Int, Int>? = null // start, end (exclusive), still count
        var start = -1
        var end = -1
        var count = 0
        fun close() {
            if (start >= 0 && count > (best?.third ?: 0)) best = Triple(start, end, count)
        }
        for (m in s.indices) {
            if (!s[m]) continue
            if (start >= 0 && m - end <= MAX_GAP) {
                end = m + 1; count++
            } else {
                close()
                start = m; end = m + 1; count = 1
            }
        }
        close()
        val (on, off, asleep) = best ?: return null
        if (asleep < MIN_SLEEP) return null
        val lastData = night.minutes.indexOfLast { it != 0 }
        val hrIn = slotsIn(night.hr, on, off).filter { it > 0 }
        val hrvIn = slotsIn(night.hrv, on, off).filter { it > 0 }
        return SleepEstimate(
            onset = on, wake = off, asleepMin = asleep, awakeMin = (off - on) - asleep,
            ongoing = now < night.timeAt(NIGHT_MINUTES) && lastData < off + 5,
            lowestHr = hrIn.minOrNull(),
            avgHr = hrIn.takeIf { it.isNotEmpty() }?.average()?.toInt(),
            avgHrv = hrvIn.takeIf { it.isNotEmpty() }?.average()?.toInt(),
        )
    }

    /**
     * The band's start and end; awake = minutes inside them that weren't still (with data). If
     * the band's record goes past the night's 12:00 end it is cut there.
     */
    private fun fromBand(night: Night, b: CrpProtocol.BandSleep, s: BooleanArray): SleepEstimate {
        val on = Duration.between(night.start, b.start).toMinutes().toInt().coerceIn(0, NIGHT_MINUTES)
        val off = Duration.between(night.start, b.end).toMinutes().toInt().coerceIn(on, NIGHT_MINUTES)
        if (b.blocks.isNotEmpty()) {
            // Awake = wake-ups after falling asleep (Da Halo shows none for a night that only
            // has awake time before sleep). The time before falling asleep is the latency.
            val awake = SleepEstimate.sleepPart(b.blocks).filter { it.stage == SleepStage.AWAKE }.sumOf { it.duration.toMinutes().toInt() }
            val firstSleep = b.blocks.firstOrNull { it.stage != SleepStage.AWAKE }?.start
            val hrIn = slotsIn(night.hr, on, off).filter { it > 0 }
            val hrvIn = slotsIn(night.hrv, on, off).filter { it > 0 }
            return SleepEstimate(
                onset = on, wake = off,
                asleepMin = b.asleepMin ?: SleepEstimate.sleepPart(b.blocks).filter { it.stage != SleepStage.AWAKE }.sumOf { it.duration.toMinutes().toInt() },
                awakeMin = awake,
                fromBand = true, ongoing = false,
                lowestHr = hrIn.minOrNull(),
                avgHr = hrIn.takeIf { it.isNotEmpty() }?.average()?.toInt(),
                avgHrv = hrvIn.takeIf { it.isNotEmpty() }?.average()?.toInt(),
                blocks = b.blocks,
                latencyMin = firstSleep?.let { Duration.between(b.start, it).toMinutes().toInt() },
                bandEfficiency = b.efficiency,
            )
        }
        val awake = (on until off).count { !s[it] && night.minutes[it] != 0 }
        val hrIn = slotsIn(night.hr, on, off).filter { it > 0 }
        val hrvIn = slotsIn(night.hrv, on, off).filter { it > 0 }
        return SleepEstimate(
            onset = on, wake = off, asleepMin = (off - on) - awake, awakeMin = awake,
            fromBand = true, ongoing = false,
            lowestHr = hrIn.minOrNull(),
            avgHr = hrIn.takeIf { it.isNotEmpty() }?.average()?.toInt(),
            avgHrv = hrvIn.takeIf { it.isNotEmpty() }?.average()?.toInt(),
        )
    }

    /** The slots of a night-long array that fall between minutes [from] and [to]. */
    fun slotsIn(slots: IntArray, from: Int, to: Int): List<Int> {
        if (slots.isEmpty()) return emptyList()
        val per = NIGHT_MINUTES.toDouble() / slots.size
        val a = (from / per).toInt().coerceIn(0, slots.size)
        val b = kotlin.math.ceil(to / per).toInt().coerceIn(a, slots.size)
        return slots.copyOfRange(a, b).toList()
    }

    /** Average clock time of night minutes, e.g. bedtimes over a week. */
    fun averageTime(nightMinutes: List<Int>): LocalTime? {
        if (nightMinutes.isEmpty()) return null
        val avg = nightMinutes.average().toInt()
        return LocalTime.of(20, 0).plusMinutes(avg.toLong())
    }

    fun formatMinutes(min: Int): String = "%d h %02d min".format(min / 60, min % 60)
}

/** Night named after its wake-up day; at/after 20:00 tonight's (still running) night is the latest. */
fun latestNightDate(now: LocalDateTime): LocalDate =
    if (now.toLocalTime() >= LocalTime.of(20, 0)) now.toLocalDate().plusDays(1) else now.toLocalDate()

fun nightLabel(date: LocalDate): String {
    val f = java.time.format.DateTimeFormatter.ofPattern("EEE d")
    val g = java.time.format.DateTimeFormatter.ofPattern("EEE d MMM")
    return "${date.minusDays(1).format(f)} → ${date.format(g)}"
}

/** Da Halo's "Timing" rating: when you fell asleep and woke up. */
enum class SleepTiming(val label: String) { GOOD("Good"), FAIR("Fair"), POOR("Poor") }

/** One part of the score: 0 (fine) to 3 (worst), with the reason shown in the app. */
data class ScorePart(val name: String, val points: Int, val why: String)

data class SleepScore(val score: Int, val label: String, val timing: SleepTiming, val parts: List<ScorePart>)

/**
 * A sleep quality score in the style of Da Halo's, which says it is "based on the Pittsburgh
 * Sleep Quality Index": duration, deep sleep ratio, time awake at night, wake-up time and so on.
 * Da Halo's formula isn't known. This one scores six parts 0–3 like the PSQI does and takes
 * [POINT] off 100 per point. [POINT] was fitted to the first night compared (Da Halo said 79), so
 * it has to be checked against more nights.
 */
object SleepScorer {
    const val POINT = 4.2

    fun timing(fellAsleep: LocalTime, wokeUp: LocalTime): SleepTiming {
        val asleepOk = fellAsleep >= LocalTime.of(21, 0) && fellAsleep <= LocalTime.of(23, 30)
        val wakeOk = wokeUp >= LocalTime.of(5, 0) && wokeUp <= LocalTime.of(8, 30)
        return when {
            asleepOk && wakeOk -> SleepTiming.GOOD
            asleepOk || wakeOk -> SleepTiming.FAIR
            else -> SleepTiming.POOR
        }
    }

    /** Needs the band's stages (for the deep sleep ratio). */
    fun score(night: Night, e: SleepEstimate): SleepScore? {
        if (!e.hasStages) return null
        val latency = e.latencyMin ?: 0
        val fellAsleep = night.timeAt(e.onset + latency).toLocalTime()
        val wokeUp = night.timeAt(e.wake).toLocalTime()
        val t = timing(fellAsleep, wokeUp)
        val h = e.asleepMin / 60.0
        val deepPct = e.stageMinutes()[SleepStage.DEEP]!! * 100 / e.asleepMin.coerceAtLeast(1)
        val parts = listOf(
            ScorePart(
                "Duration",
                when { h >= 7 && h <= 9 -> 0; h >= 6 && h <= 10 -> 1; h >= 5 -> 2; else -> 3 },
                if (h > 9) "over 9 h" else if (h < 7) "under 7 h" else "7–9 h",
            ),
            ScorePart("Efficiency", when { e.efficiency >= 85 -> 0; e.efficiency >= 75 -> 1; e.efficiency >= 65 -> 2; else -> 3 }, "${e.efficiency} %"),
            ScorePart("Falling asleep", when { latency <= 15 -> 0; latency <= 30 -> 1; latency <= 60 -> 2; else -> 3 }, "$latency min"),
            ScorePart("Awake at night", when { e.awakeMin <= 10 -> 0; e.awakeMin <= 30 -> 1; e.awakeMin <= 60 -> 2; else -> 3 }, "${e.awakeMin} min"),
            ScorePart("Deep sleep", when { deepPct >= 20 -> 0; deepPct >= 15 -> 1; deepPct >= 10 -> 2; else -> 3 }, "$deepPct %"),
            ScorePart(
                "Timing",
                when (t) { SleepTiming.GOOD -> 0; SleepTiming.FAIR -> 2; SleepTiming.POOR -> 3 },
                "asleep ${fellAsleep.toString().take(5)}, up ${wokeUp.toString().take(5)}",
            ),
        )
        val score = Math.round(100 - parts.sumOf { it.points } * POINT).toInt().coerceIn(0, 100)
        val label = when { score >= 90 -> "Excellent"; score >= 75 -> "Good"; score >= 60 -> "Fair"; else -> "Poor" }
        return SleepScore(score, label, t, parts)
    }
}
