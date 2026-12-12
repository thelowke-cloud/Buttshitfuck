package com.bandprobe.health

import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Kinds of spot measurements the app can take and keep. */
enum class Metric(val title: String, val unit: String, val emoji: String) {
    HR("Heart rate", "bpm", "❤️"),
    SPO2("Blood oxygen", "%", "🫁"),
    STRESS("Stress", "", "🧠"),
}

data class Measurement(val metric: Metric, val at: Instant, val value: Int)

/**
 * Day logs the band keeps that Da Halo reads; their meaning is still being worked out, so they
 * are stored raw. [slots] values per day. [mergeNonZero]: a 0 in new data keeps the stored value
 * (the log only grows during the day); otherwise the newest reading replaces the old one.
 */
enum class DayLog(val dir: String, val slots: Int, val mergeNonZero: Boolean, val title: String, val pages: Int) {
    // "hrv5": the older "hrv" files held the raw bytes of this log (two per value) and are ignored.
    HRV("hrv5", 288, true, "HRV (2/16, 5-min slots)", 4),
    MINUTES("minutes", 1440, true, "Per-minute log (2/19)", 8),
    HALF_HOURS("halfhours", 48, false, "Half-hour log (2/18)", 1),
    SUMMARY("summary", 16, false, "Day summary (2/13, raw bytes)", 1),
}

data class DaySteps(val date: LocalDate, val steps: Int, val meters: Int, val kcal: Int)

/**
 * Health history, on this phone only: plain text files in the app's private folder, nothing
 * leaves the device (the app has no internet permission). One line per record so a half-written
 * file loses at most one line.
 *
 *  - measurements.csv   metric,epochMillis,value
 *  - steps.csv          date,steps,meters,kcal   (last value of each day wins)
 *  - hr/<date>.csv      288 comma-separated bpm (5-minute slots of the band's own HR log, 0 = none)
 *  - <DayLog.dir>/<date>.csv   raw day logs, see [DayLog]
 *  - sleep_raw.txt      time cmd hex, for every non-empty 7/x sleep reply (format unknown yet)
 */
class HealthStore(private val dir: File) {

    private val measurementsFile get() = File(dir, "measurements.csv")
    private val stepsFile get() = File(dir, "steps.csv")
    private val hrDir get() = File(dir, "hr")

    @Synchronized
    fun addMeasurement(m: Measurement) {
        dir.mkdirs()
        measurementsFile.appendText(encodeMeasurement(m) + "\n")
    }

    @Synchronized
    fun measurements(): List<Measurement> =
        if (!measurementsFile.exists()) emptyList()
        else measurementsFile.readLines().mapNotNull(::decodeMeasurement).sortedByDescending { it.at }

    @Synchronized
    fun deleteMeasurement(m: Measurement) {
        val keep = measurements().filterNot { it == m }.sortedBy { it.at }
        dir.mkdirs()
        measurementsFile.writeText(keep.joinToString("") { encodeMeasurement(it) + "\n" })
    }

    /** Keeps one row per day; a later reading of the same day replaces the earlier one. */
    @Synchronized
    fun saveSteps(d: DaySteps) {
        val all = stepsByDay().toMutableMap()
        all[d.date] = d
        dir.mkdirs()
        stepsFile.writeText(all.values.sortedBy { it.date }.joinToString("") { encodeSteps(it) + "\n" })
    }

    @Synchronized
    fun stepsByDay(): Map<LocalDate, DaySteps> =
        if (!stepsFile.exists()) emptyMap()
        else stepsFile.readLines().mapNotNull(::decodeSteps).associateBy { it.date }

    /** Merges a day's HR log: a slot that is 0 in the new data keeps the stored value. */
    @Synchronized
    fun saveHrDay(date: LocalDate, bpm: IntArray) {
        require(bpm.size == SLOTS_PER_DAY)
        val old = hrDay(date)
        val merged = IntArray(SLOTS_PER_DAY) { i -> if (bpm[i] != 0) bpm[i] else old?.get(i) ?: 0 }
        hrDir.mkdirs()
        File(hrDir, "$date.csv").writeText(merged.joinToString(","))
    }

    @Synchronized
    fun hrDay(date: LocalDate): IntArray? {
        val f = File(hrDir, "$date.csv")
        if (!f.exists()) return null
        return decodeHrDay(f.readText())
    }

    @Synchronized
    fun saveLog(kind: DayLog, date: LocalDate, values: IntArray) {
        require(values.size == kind.slots)
        val old = if (kind.mergeNonZero) log(kind, date) else null
        val merged = IntArray(kind.slots) { i -> if (values[i] != 0 || old == null) values[i] else old[i] }
        val d = File(dir, kind.dir).apply { mkdirs() }
        File(d, "$date.csv").writeText(merged.joinToString(","))
    }

    @Synchronized
    fun log(kind: DayLog, date: LocalDate): IntArray? {
        val f = File(File(dir, kind.dir), "$date.csv")
        if (!f.exists()) return null
        val p = f.readText().trim().split(',')
        if (p.size != kind.slots) return null
        return IntArray(kind.slots) { p[it].trim().toIntOrNull() ?: 0 }
    }

    /**
     * True once a past day's file was written after that day ended: the band won't add to it,
     * so the sync can skip it. [kind] null = the HR log.
     */
    @Synchronized
    fun isComplete(kind: DayLog?, date: LocalDate, zone: ZoneId): Boolean {
        val f = if (kind == null) File(hrDir, "$date.csv") else File(File(dir, kind.dir), "$date.csv")
        if (!f.exists()) return false
        return Instant.ofEpochMilli(f.lastModified()).atZone(zone).toLocalDate().isAfter(date)
    }

    /**
     * The band's full record of one night: 7/5 and 7/6 replies (hex), one line per night,
     * "start|summary|stages". A night read again replaces its line.
     */
    @Synchronized
    fun saveBandSleep(start: java.time.LocalDateTime, summaryHex: String, stagesHex: String) {
        val f = File(dir, "band_sleep.txt")
        val key = start.toString()
        val keep = if (f.exists()) f.readLines().filter { it.isNotBlank() && it.substringBefore('|') != key } else emptyList()
        dir.mkdirs()
        f.writeText((keep + "$key|$summaryHex|$stagesHex").joinToString("\n", postfix = "\n"))
    }

    @Synchronized
    fun bandSleepLines(): List<String> = File(dir, "band_sleep.txt").let { if (it.exists()) it.readLines().filter { l -> l.isNotBlank() } else emptyList() }

    /** Keeps every non-empty sleep reply until the format is decoded. Skips exact repeats. */
    @Synchronized
    fun addSleepRaw(at: Instant, label: String, hex: String) {
        val f = File(dir, "sleep_raw.txt")
        if (f.exists() && f.readLines().lastOrNull { it.contains(" $label ") }?.endsWith(hex) == true) return
        dir.mkdirs()
        f.appendText("${at} $label $hex\n")
    }

    @Synchronized
    fun sleepRaw(): List<String> = File(dir, "sleep_raw.txt").let { if (it.exists()) it.readLines() else emptyList() }

    /** One day's raw logs as text, for sharing while the formats are worked out. */
    @Synchronized
    fun rawDayText(date: LocalDate): String = buildString {
        appendLine("# Band Probe raw logs for $date")
        hrDay(date)?.let { appendLine("hr(2/15, 288 x 5 min): ${it.joinToString(",")}") }
        DayLog.entries.forEach { k -> log(k, date)?.let { appendLine("${k.dir}(${k.title}): ${it.joinToString(",")}") } }
        val sleep = sleepRaw()
        if (sleep.isNotEmpty()) { appendLine("sleep raw:"); sleep.takeLast(30).forEach { appendLine(it) } }
    }

    /** All files as one CSV-ish text, for sharing a backup. */
    @Synchronized
    fun exportText(): String = buildString {
        appendLine("# Band Probe health export")
        appendLine("# measurements: metric,epochMillis,value")
        if (measurementsFile.exists()) append(measurementsFile.readText())
        appendLine("# steps: date,steps,meters,kcal")
        if (stepsFile.exists()) append(stepsFile.readText())
        hrDir.listFiles()?.sortedBy { it.name }?.forEach {
            appendLine("# hr ${it.nameWithoutExtension} (288 five-minute slots)")
            appendLine(it.readText())
        }
        DayLog.entries.forEach { k ->
            File(dir, k.dir).listFiles()?.sortedBy { it.name }?.forEach {
                appendLine("# ${k.dir} ${it.nameWithoutExtension} (${k.title})")
                appendLine(it.readText())
            }
        }
        val sleep = sleepRaw()
        if (sleep.isNotEmpty()) { appendLine("# sleep raw"); sleep.forEach { appendLine(it) } }
    }

    companion object {
        const val SLOTS_PER_DAY = 288

        fun encodeMeasurement(m: Measurement) = "${m.metric.name},${m.at.toEpochMilli()},${m.value}"

        fun decodeMeasurement(line: String): Measurement? {
            val p = line.trim().split(',')
            if (p.size != 3) return null
            val metric = Metric.entries.firstOrNull { it.name == p[0] } ?: return null
            val at = p[1].toLongOrNull() ?: return null
            val v = p[2].toIntOrNull() ?: return null
            return Measurement(metric, Instant.ofEpochMilli(at), v)
        }

        fun encodeSteps(d: DaySteps) = "${d.date},${d.steps},${d.meters},${d.kcal}"

        fun decodeSteps(line: String): DaySteps? {
            val p = line.trim().split(',')
            if (p.size != 4) return null
            val date = runCatching { LocalDate.parse(p[0]) }.getOrNull() ?: return null
            val n = p.drop(1).map { it.toIntOrNull() ?: return null }
            return DaySteps(date, n[0], n[1], n[2])
        }

        fun decodeHrDay(text: String): IntArray? {
            val p = text.trim().split(',')
            if (p.size != SLOTS_PER_DAY) return null
            return IntArray(SLOTS_PER_DAY) { p[it].trim().toIntOrNull() ?: 0 }
        }

        fun dateOf(at: Instant, zone: ZoneId): LocalDate = at.atZone(zone).toLocalDate()
    }
}

/** Simple stats over the non-zero slots of a day's HR log. */
data class HrStats(val min: Int, val avg: Int, val max: Int, val count: Int, val latest: Int, val latestSlot: Int) {
    companion object {
        fun of(bpm: IntArray?): HrStats? {
            if (bpm == null) return null
            val idx = bpm.indices.filter { bpm[it] > 0 }
            if (idx.isEmpty()) return null
            val v = idx.map { bpm[it] }
            return HrStats(v.min(), v.average().toInt(), v.max(), v.size, bpm[idx.last()], idx.last())
        }
    }
}
