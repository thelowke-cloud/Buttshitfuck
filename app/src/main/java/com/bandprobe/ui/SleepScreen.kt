package com.bandprobe.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bandprobe.health.Activity
import com.bandprobe.health.NIGHT_MINUTES
import com.bandprobe.health.Night
import com.bandprobe.health.SleepEstimate
import com.bandprobe.health.SleepEstimator
import com.bandprobe.health.latestNightDate
import com.bandprobe.health.nightLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

enum class SleepMode(val label: String, val nights: Int) { DAY("Day", 1), WEEK("Week", 7), MONTH("Month", 30) }

private enum class NightChart(val label: String) { STAGES("Stages"), ACTIVITY("Activity"), HR("Heart rate"), HRV("HRV") }

private const val NIGHT_START = 20 * 60
private val HM = DateTimeFormatter.ofPattern("HH:mm")
private val DAY_MONTH = DateTimeFormatter.ofPattern("d MMM")

/**
 * Sleep tab. Built from logs the band already keeps; the band's own stage record (7/x) is shown
 * once decoded. Until then the night is an estimate from the per-minute movement log.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SleepScreen(vm: ProbeViewModel, goTo: (Tab) -> Unit) {
    val today by vm.health.today.collectAsState()
    var mode by rememberSaveable { mutableStateOf(SleepMode.DAY) }
    val latest = latestNightDate(LocalDateTime.now())
    var dateText by rememberSaveable { mutableStateOf(latest.toString()) }
    val date = LocalDate.parse(dateText)
    fun setDate(d: LocalDate) { dateText = minOf(d, latest).toString() }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Text("Sleep", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold) }
        item { ConnectionBar(vm, goTo) }
        item {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SleepMode.entries.forEachIndexed { i, m ->
                    SegmentedButton(
                        selected = mode == m,
                        onClick = { mode = m },
                        shape = SegmentedButtonDefaults.itemShape(i, SleepMode.entries.size),
                    ) { Text(m.label) }
                }
            }
        }
        item {
            val step = mode.nights.toLong()
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { setDate(date.minusDays(step)) }) { Text("‹", fontSize = 22.sp) }
                Text(
                    if (mode == SleepMode.DAY) nightLabel(date)
                    else "${date.minusDays(step - 1).format(DAY_MONTH)} – ${date.format(DAY_MONTH)}",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                TextButton(onClick = { setDate(date.plusDays(step)) }, enabled = date < latest) { Text("›", fontSize = 22.sp) }
            }
        }
        if (mode == SleepMode.DAY) {
            item { NightView(vm, date, reloadKey = today.lastSync) }
        } else {
            item { RangeView(vm, date, mode.nights, reloadKey = today.lastSync, open = { setDate(it); mode = SleepMode.DAY }) }
        }
        item { StagesCard(vm, reloadKey = today.lastSync) }
        item {
            Text(
                "Fell asleep / woke up come from the band's own sleep record when it has one (\"from the band\"), " +
                    "otherwise from its per-minute movement log (still for 11 min = asleep). Awake time is the minutes " +
                    "you moved in between. " +
                    "Nights run 20:00–12:00 and are named after the morning.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ---------------------------------------------------------------------------------- one night

@Composable
private fun NightView(vm: ProbeViewModel, date: LocalDate, reloadKey: Any?) {
    val loaded by produceState<Pair<Night, SleepEstimate?>?>(null, date, reloadKey) {
        value = withContext(Dispatchers.IO) { vm.health.night(date).let { it to SleepEstimator.estimate(it) } }
    }
    val (night, est) = loaded ?: run {
        HealthCard("") { Text("Loading…", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        return
    }
    var picked by rememberSaveable { mutableStateOf<NightChart?>(null) }
    val charts = NightChart.entries.filter { it != NightChart.STAGES || est?.hasStages == true }
    val chart = picked?.takeIf { it in charts } ?: charts.first()
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        HealthCard("") {
            Text("Time asleep", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                est?.let { SleepEstimator.formatMinutes(it.asleepMin) } ?: "-- h -- min",
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.Bold,
            )
            when {
                est != null -> {
                    if (est.latencyMin != null) Text(
                        "In bed ${night.timeAt(est.onset).format(HM)}  ·  fell asleep ${night.timeAt(est.onset + est.latencyMin).format(HM)}  ·  " +
                            "woke up ${night.timeAt(est.wake).format(HM)}  (from the band)",
                        style = MaterialTheme.typography.bodyMedium,
                    ) else Text(
                        "Fell asleep ${night.timeAt(est.onset).format(HM)}  ·  " +
                            (if (est.ongoing) "still asleep? (latest data ${night.timeAt(est.wake).format(HM)})" else "woke up ${night.timeAt(est.wake).format(HM)}") +
                            (if (est.fromBand) "  (from the band)" else "  (estimate)"),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    StatGrid(
                        listOf(
                            "Time in bed" to SleepEstimator.formatMinutes(est.inBedMin),
                            "Awake" to "${est.awakeMin} min",
                            "Fell asleep after" to (est.latencyMin?.let { "$it min" } ?: "--"),
                            "Sleep efficiency" to "${est.efficiency} %",
                            "Lowest heart rate" to (est.lowestHr?.let { "$it bpm" } ?: "--"),
                            "Average heart rate" to (est.avgHr?.let { "$it bpm" } ?: "--"),
                            "Average HRV" to (est.avgHrv?.let { "$it" } ?: "--"),
                        ),
                    )
                }
                night.hasData -> Text(
                    "No main sleep found in this night's data yet (it needs about ${SleepEstimator.MIN_SLEEP} still minutes).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> Text(
                    "No data for this night. Wear the band to bed: it logs by itself, and the app reads the logs " +
                        "when it syncs (on connect and every few minutes while connected).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        HealthCard("") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                charts.forEach { c -> FilterChip(selected = chart == c, onClick = { picked = c }, label = { Text(c.label) }) }
            }
            when (chart) {
                NightChart.STAGES -> if (est != null) SleepTimeline(
                    com.bandprobe.band.SleepSession("band", night.timeAt(est.onset), night.timeAt(est.wake), est.blocks, false, emptyList()),
                )
                NightChart.ACTIVITY -> NightActivityChart(night.minutes, est)
                NightChart.HR -> DayLineChart(night.hr, "bpm", startMinute = NIGHT_START, spanMinutes = NIGHT_MINUTES, emptyText = "No heart-rate log for this night.")
                NightChart.HRV -> DayLineChart(night.hrv, "ms", startMinute = NIGHT_START, spanMinutes = NIGHT_MINUTES, emptyText = "No HRV log for this night.")
            }
        }
        if (est?.hasStages == true) SleepRatioCard(est)
        est?.let { e -> com.bandprobe.health.SleepScorer.score(night, e) }?.let { SleepScoreCard(it) }
    }
}

/** Score card like Da Halo's, plus which parts cost points. */
@Composable
private fun SleepScoreCard(sc: com.bandprobe.health.SleepScore) {
    HealthCard("Sleep quality score") {
        Row(verticalAlignment = Alignment.Bottom) {
            Text("${sc.score}", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
            Text("  score", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            Text(sc.label, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
        }
        Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
            Box(Modifier.fillMaxWidth(sc.score / 100f).height(6.dp).clip(RoundedCornerShape(3.dp)).background(MaterialTheme.colorScheme.primary))
        }
        val lost = sc.parts.filter { it.points > 0 }
        Text(
            if (lost.isEmpty()) "No points lost." else "Points lost: " + lost.joinToString(", ") { "${it.name.lowercase()} (${it.why})" },
            style = MaterialTheme.typography.bodySmall,
        )
        Text("Timing: ${sc.timing.label}", style = MaterialTheme.typography.bodyMedium)
        Text(
            "Modelled on Da Halo's score (\"based on the Pittsburgh Sleep Quality Index\"). Matched Da Halo on the first night compared; " +
                "send Da Halo's score for a few more nights to check it.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Minutes and share of each stage, like Da Halo's "Sleep Ratio". */
@Composable
private fun SleepRatioCard(est: SleepEstimate) {
    val mins = est.stageMinutes()
    val total = mins.values.sum().coerceAtLeast(1)
    HealthCard("Sleep ratio") {
        mins.forEach { (stage, m) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stage.label.replaceFirstChar { it.uppercase() }, modifier = Modifier.width(64.dp), style = MaterialTheme.typography.bodyMedium)
                Box(Modifier.weight(1f).height(10.dp).clip(RoundedCornerShape(5.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                    Box(Modifier.fillMaxWidth(m.toFloat() / total).height(10.dp).clip(RoundedCornerShape(5.dp)).background(stageColor(stage)))
                }
                Text(
                    "  %d h %02d min · %d %%".format(m / 60, m % 60, Math.round(m * 100f / total)),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.width(128.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.End,
                )
            }
        }
    }
}

@Composable
private fun StatGrid(items: List<Pair<String, String>>) {
    items.chunked(2).forEach { row ->
        Row(Modifier.fillMaxWidth()) {
            row.forEach { (label, value) ->
                Column(Modifier.weight(1f).height(52.dp)) {
                    Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(value, style = MaterialTheme.typography.titleMedium)
                }
            }
            if (row.size == 1) Spacer(Modifier.weight(1f))
        }
    }
}

/** Shades of the primary color for the three activity levels (ordinal: lighter = calmer). */
@Composable
private fun activityColor(a: Activity): Color {
    val p = MaterialTheme.colorScheme.primary
    return when (a) {
        Activity.LITTLE -> p.copy(alpha = 0.30f)
        Activity.MODERATE -> p.copy(alpha = 0.60f)
        Activity.FREQUENT -> p
        Activity.NONE -> Color.Transparent
    }
}

/**
 * The night minute by minute: one thin bar per minute, height = movement, shade = level. The
 * estimated sleep is the band behind the bars. Tap to read a minute.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NightActivityChart(minutes: IntArray, est: SleepEstimate?, height: Dp = 120.dp) {
    if (minutes.none { it != 0 }) {
        Text("No movement log for this night.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val colors = Activity.entries.associateWith { activityColor(it) }
    val band = MaterialTheme.colorScheme.secondaryContainer
    val grid = MaterialTheme.colorScheme.outlineVariant
    val cursor = MaterialTheme.colorScheme.onSurfaceVariant
    var selected by remember(minutes) { mutableStateOf<Int?>(null) }
    Column {
        Text(
            selected?.let { m ->
                val v = SleepEstimator.movement(minutes[m])
                "${slotTime(m, NIGHT_MINUTES, NIGHT_START, NIGHT_MINUTES)}  ·  " + (v?.let { "movement $it · ${SleepEstimator.activity(minutes[m]).label}" } ?: "no data")
            } ?: (est?.let { "Shaded: estimated sleep" } ?: "Tap the chart to read a minute"),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Canvas(
            Modifier.fillMaxWidth().height(height).pointerInput(minutes) {
                detectTapGestures { o -> selected = (o.x / size.width * minutes.size).toInt().coerceIn(0, minutes.lastIndex) }
            },
        ) {
            val w = size.width
            val h = size.height
            val slot = w / minutes.size
            est?.let { drawRect(band, Offset(it.onset * slot, 0f), Size((it.wake - it.onset) * slot, h)) }
            for (q in 0..4) drawLine(grid, Offset(q / 4f * w, 0f), Offset(q / 4f * w, h), strokeWidth = 1f)
            for (m in minutes.indices) {
                val v = SleepEstimator.movement(minutes[m]) ?: continue
                val bh = (v.coerceAtLeast(1) / 20f).coerceAtMost(1f) * h
                drawRect(colors.getValue(SleepEstimator.activity(minutes[m])), Offset(m * slot, h - bh), Size(slot.coerceAtLeast(1f), bh))
            }
            drawLine(grid, Offset(0f, h), Offset(w, h), strokeWidth = 1f)
            selected?.let { drawLine(cursor, Offset((it + 0.5f) * slot, 0f), Offset((it + 0.5f) * slot, h), strokeWidth = 1.dp.toPx()) }
        }
        AxisRow(axisHours(NIGHT_START, NIGHT_MINUTES), leftPad = false)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            listOf(Activity.LITTLE, Activity.MODERATE, Activity.FREQUENT).forEach { a ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).clip(RoundedCornerShape(2.dp)).background(colors.getValue(a)))
                    Spacer(Modifier.width(4.dp))
                    Text(a.label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------- week / month

@Composable
private fun RangeView(vm: ProbeViewModel, last: LocalDate, count: Int, reloadKey: Any?, open: (LocalDate) -> Unit) {
    val nights by produceState<List<Pair<LocalDate, SleepEstimate?>>?>(null, last, count, reloadKey) {
        value = withContext(Dispatchers.IO) {
            (count - 1 downTo 0).map { back ->
                val d = last.minusDays(back.toLong())
                d to SleepEstimator.estimate(vm.health.night(d))
            }
        }
    }
    val list = nights ?: run {
        HealthCard("") { Text("Loading…", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        return
    }
    val found = list.mapNotNull { it.second }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        HealthCard("") {
            Text("Average time asleep", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                if (found.isEmpty()) "-- h -- min" else SleepEstimator.formatMinutes(found.map { it.asleepMin }.average().toInt()),
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.Bold,
            )
            StatGrid(
                listOf(
                    "Avg. fell asleep" to (SleepEstimator.averageTime(found.map { it.onset })?.format(HM) ?: "--"),
                    "Avg. woke up" to (SleepEstimator.averageTime(found.filter { !it.ongoing }.map { it.wake })?.format(HM) ?: "--"),
                    "Avg. efficiency" to (if (found.isEmpty()) "--" else "${found.map { it.efficiency }.average().toInt()} %"),
                    "Nights recorded" to "${found.size} of $count",
                ),
            )
        }
        HealthCard("Time asleep") {
            NightBars(list, open)
        }
        HealthCard("Asleep from – to") {
            SleepWindows(list, open)
        }
    }
}

private fun barLabel(d: LocalDate, count: Int, i: Int): String =
    if (count <= 7) d.dayOfWeek.getDisplayName(java.time.format.TextStyle.NARROW, java.util.Locale.getDefault())
    else if (i % 5 == 0 || i == count - 1) "${d.dayOfMonth}" else ""

/** Hours asleep per night, with a thin 8 h guide. Tap a bar to open that night. */
@Composable
private fun NightBars(list: List<Pair<LocalDate, SleepEstimate?>>, open: (LocalDate) -> Unit, height: Dp = 140.dp) {
    val bar = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.outlineVariant
    val top = maxOf(10 * 60, list.maxOfOrNull { it.second?.asleepMin ?: 0 } ?: 0)
    Text("Tap a bar to open that night", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Canvas(
        Modifier.fillMaxWidth().height(height).pointerInput(list) {
            detectTapGestures { o -> open(list[(o.x / size.width * list.size).toInt().coerceIn(0, list.lastIndex)].first) }
        },
    ) {
        val slot = size.width / list.size
        val guide = size.height - 8 * 60f / top * size.height
        drawLine(grid, Offset(0f, guide), Offset(size.width, guide), strokeWidth = 1.dp.toPx())
        list.forEachIndexed { i, (_, e) ->
            val v = e?.asleepMin ?: return@forEachIndexed
            val h = v.toFloat() / top * size.height
            val bw = (slot * 0.6f).coerceAtLeast(2f)
            drawRect(bar, Offset(i * slot + (slot - bw) / 2, size.height - h), Size(bw, h))
        }
        drawLine(grid, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 1f)
    }
    BarLabels(list)
    Text("Line: 8 h", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun BarLabels(list: List<Pair<LocalDate, SleepEstimate?>>) {
    Row(Modifier.fillMaxWidth()) {
        list.forEachIndexed { i, (d, _) ->
            Text(
                barLabel(d, list.size, i), fontSize = 10.sp, maxLines = 1, softWrap = false,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
    }
}

/** When each night's sleep started and ended, on a 20:00 (top) to 12:00 (bottom) axis. */
@Composable
private fun SleepWindows(list: List<Pair<LocalDate, SleepEstimate?>>, open: (LocalDate) -> Unit, height: Dp = 160.dp) {
    val bar = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.outlineVariant
    Row {
        Canvas(
            Modifier.weight(1f).height(height).pointerInput(list) {
                detectTapGestures { o -> open(list[(o.x / size.width * list.size).toInt().coerceIn(0, list.lastIndex)].first) }
            },
        ) {
            val slot = size.width / list.size
            for (q in 0..4) drawLine(grid, Offset(0f, q / 4f * size.height), Offset(size.width, q / 4f * size.height), strokeWidth = 1f)
            list.forEachIndexed { i, (_, e) ->
                e ?: return@forEachIndexed
                val y0 = e.onset.toFloat() / NIGHT_MINUTES * size.height
                val y1 = e.wake.toFloat() / NIGHT_MINUTES * size.height
                val bw = (slot * 0.6f).coerceAtLeast(2f)
                drawRoundRect(bar, Offset(i * slot + (slot - bw) / 2, y0), Size(bw, (y1 - y0).coerceAtLeast(2f)), androidx.compose.ui.geometry.CornerRadius(bw / 2))
            }
        }
        Column(Modifier.height(height).width(36.dp), verticalArrangement = Arrangement.SpaceBetween) {
            axisHours(NIGHT_START, NIGHT_MINUTES).forEach { Text("$it:00", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
    Row { Box(Modifier.weight(1f)) { BarLabels(list) }; Spacer(Modifier.width(36.dp)) }
}

// ---------------------------------------------------------------------------------- band stages

@Composable
private fun StagesCard(vm: ProbeViewModel, reloadKey: Any?) {
    val raw by produceState<List<String>>(emptyList(), reloadKey) { value = withContext(Dispatchers.IO) { vm.health.sleepRaw() } }
    val sessions by produceState(emptyList<com.bandprobe.band.CrpProtocol.BandSleep>(), reloadKey) { value = withContext(Dispatchers.IO) { vm.health.bandSleeps() } }
    if (sessions.any { it.blocks.isNotEmpty() }) return
    HealthCard("Sleep stages (awake · REM · light · deep)") {
        val last = sessions.lastOrNull()
        Text(
            if (last != null)
                "The band recorded ${sessions.size} night(s), latest ${last.start.format(HM)} → ${last.end.format(HM)} on ${last.end.format(DAY_MONTH)}. " +
                    "Its stage details aren't readable yet (that reply is still all zeros): a bug report taken while Da Halo shows " +
                    "the sleep screen should show how Da Halo asks for them."
            else if (raw.isEmpty())
                "The band works out stages by itself, but it hasn't recorded a night yet (its sleep replies are all zeros). " +
                    "The app keeps checking every sync."
            else
                "The band has recorded sleep: ${raw.size} reply(s) saved, latest ${raw.last().substringBefore(' ').take(16).replace('T', ' ')}. " +
                    "The format still has to be decoded: compare with Da Halo's sleep screen and send a bug report, then the stages show here.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
