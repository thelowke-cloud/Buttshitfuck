package com.bandprobe.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * Small single-series charts drawn with Canvas (no chart library: the app has no extra
 * dependencies). One hue per chart (the theme's primary), thin marks, recessive grid, values
 * in text colors, tap/drag to read an exact value.
 */

/** Progress ring for the step goal; the number sits in the middle. */
@Composable
fun GoalRing(progress: Float, size: Dp, center: @Composable () -> Unit) {
    val track = MaterialTheme.colorScheme.surfaceVariant
    val fill = MaterialTheme.colorScheme.primary
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(size)) {
            val stroke = 12.dp.toPx()
            val inset = stroke / 2
            val arcSize = Size(this.size.width - stroke, this.size.height - stroke)
            drawArc(track, -90f, 360f, false, Offset(inset, inset), arcSize, style = Stroke(stroke))
            val sweep = 360f * progress.coerceIn(0f, 1f)
            if (sweep > 0f) drawArc(fill, -90f, sweep, false, Offset(inset, inset), arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
        }
        center()
    }
}

/** A day of the band's 5-minute HR log (288 slots, 0 = no value). */
@Composable
fun HrDayChart(bpm: IntArray, modifier: Modifier = Modifier, height: Dp = 140.dp) =
    DayLineChart(bpm, "bpm", modifier, height, "No heart-rate log for this day yet.")

/** "HH:MM" of slot [i] of [n] equal slots covering [span] minutes from minute-of-day [start]. */
fun slotTime(i: Int, n: Int, start: Int = 0, span: Int = 1440): String { val m = (start + i * span / n) % 1440; return "%02d:%02d".format(m / 60, m % 60) }

/** Five axis labels (start, quarters, end) as hours, e.g. 20 00 04 08 12. */
fun axisHours(start: Int, span: Int): List<String> = (0..4).map { q -> "%02d".format(((start + q * span / 4) / 60) % 24).let { if (start == 0 && span == 1440 && q == 4) "24" else it } }

@Composable
fun AxisRow(labels: List<String>, leftPad: Boolean) {
    Row(Modifier.fillMaxWidth()) {
        if (leftPad) Text("    ", fontSize = 10.sp)
        labels.forEachIndexed { i, l ->
            Text(
                l, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
                textAlign = when (i) { 0 -> androidx.compose.ui.text.style.TextAlign.Start; labels.lastIndex -> androidx.compose.ui.text.style.TextAlign.End; else -> androidx.compose.ui.text.style.TextAlign.Center },
            )
        }
    }
}

/**
 * One value per equal time slot over a day (0 = no value). Gaps stay gaps (the line breaks).
 * Tap or drag to read a slot. Hour labels every 6 h.
 */
@Composable
fun DayLineChart(
    bpm: IntArray,
    unit: String,
    modifier: Modifier = Modifier,
    height: Dp = 140.dp,
    emptyText: String = "No data for this day yet.",
    startMinute: Int = 0,
    spanMinutes: Int = 1440,
) {
    val line = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.outlineVariant
    val cursorColor = MaterialTheme.colorScheme.onSurfaceVariant
    val values = bpm.filter { it > 0 }
    var selected by remember(bpm) { mutableStateOf<Int?>(null) }
    if (values.isEmpty()) {
        Text(emptyText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val lo = ((values.min() - 5) / 10) * 10
    val hi = ((values.max() + 14) / 10) * 10
    Column(modifier) {
        val sel = selected
        Text(
            if (sel != null && bpm[sel] > 0) "${slotTime(sel, bpm.size, startMinute, spanMinutes)}  ·  ${bpm[sel]} $unit".trim()
            else if (sel != null) "${slotTime(sel, bpm.size, startMinute, spanMinutes)}  ·  no value"
            else "Tap the chart to read a value",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row {
            Column(Modifier.height(height), verticalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceBetween) {
                Text("$hi", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("$lo", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Canvas(
                Modifier
                    .weight(1f)
                    .height(height)
                    .pointerInput(bpm) {
                        detectTapGestures { o -> selected = (o.x / size.width * bpm.size).toInt().coerceIn(0, bpm.size - 1) }
                    }
                    .pointerInput(bpm) {
                        detectDragGestures { change, _ ->
                            selected = (change.position.x / size.width * bpm.size).toInt().coerceIn(0, bpm.size - 1)
                        }
                    },
            ) {
                val w = size.width
                val h = size.height
                fun x(i: Int) = (i + 0.5f) / bpm.size * w
                fun y(v: Int) = h - (v - lo).toFloat() / (hi - lo) * h
                // Recessive grid: 6-hour verticals, top/bottom lines.
                for (q in 0..4) {
                    val gx = q / 4f * w
                    drawLine(grid, Offset(gx, 0f), Offset(gx, h), strokeWidth = 1f)
                }
                drawLine(grid, Offset(0f, h), Offset(w, h), strokeWidth = 1f)
                val path = Path()
                var pen = false
                for (i in bpm.indices) {
                    val v = bpm[i]
                    if (v <= 0) { pen = false; continue }
                    if (!pen) path.moveTo(x(i), y(v)) else path.lineTo(x(i), y(v))
                    pen = true
                }
                drawPath(path, line, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
                // Isolated points (no neighbor) would be invisible as a line: draw a dot.
                for (i in bpm.indices) {
                    if (bpm[i] > 0 && bpm.getOrElse(i - 1) { 0 } <= 0 && bpm.getOrElse(i + 1) { 0 } <= 0) {
                        drawCircle(line, 2.5.dp.toPx(), Offset(x(i), y(bpm[i])))
                    }
                }
                selected?.let { s ->
                    drawLine(cursorColor, Offset(x(s), 0f), Offset(x(s), h), strokeWidth = 1.dp.toPx())
                    if (bpm[s] > 0) {
                        drawCircle(line, 5.dp.toPx(), Offset(x(s), y(bpm[s])))
                        drawCircle(androidx.compose.ui.graphics.Color.White, 2.dp.toPx(), Offset(x(s), y(bpm[s])))
                    }
                }
            }
        }
        AxisRow(axisHours(startMinute, spanMinutes), leftPad = true)
    }
}

/**
 * Bars for a few days (e.g. steps per day). The goal is a dashed-looking thin line; the last
 * bar (today) is labelled with its value, the others on tap.
 */
@Composable
fun DayBars(labels: List<String>, values: List<Int>, goal: Int, modifier: Modifier = Modifier, height: Dp = 110.dp) {
    val bar = MaterialTheme.colorScheme.primary
    val faint = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
    val grid = MaterialTheme.colorScheme.outlineVariant
    var selected by remember(values) { mutableStateOf(values.lastIndex) }
    val top = maxOf(goal, values.maxOrNull() ?: 0, 1)
    Column(modifier) {
        Text(
            "${labels.getOrElse(selected) { "" }}: ${values.getOrElse(selected) { 0 }} steps",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Canvas(
            Modifier.fillMaxWidth().height(height).pointerInput(values) {
                detectTapGestures { o -> selected = (o.x / size.width * values.size).toInt().coerceIn(0, values.lastIndex) }
            },
        ) {
            val n = values.size
            val slot = size.width / n
            val gap = 2.dp.toPx() + slot * 0.25f
            val r = 4.dp.toPx()
            for (i in 0 until n) {
                val h = values[i].toFloat() / top * size.height
                if (h <= 0f) continue
                val left = i * slot + gap / 2
                // Rounded top only: draw a rounded rect and square off the bottom.
                drawRoundRect(if (i == selected) bar else faint, Offset(left, size.height - h), Size(slot - gap, h), CornerRadius(r, r))
                if (h > r) drawRect(if (i == selected) bar else faint, Offset(left, size.height - r), Size(slot - gap, r))
            }
            if (goal > 0) {
                val gy = size.height - goal.toFloat() / top * size.height
                var x = 0f
                while (x < size.width) {
                    drawLine(grid, Offset(x, gy), Offset(minOf(x + 6.dp.toPx(), size.width), gy), strokeWidth = 1.dp.toPx())
                    x += 10.dp.toPx()
                }
            }
            drawLine(grid, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 1f)
        }
        Row(Modifier.fillMaxWidth()) {
            labels.forEachIndexed { i, l ->
                Text(
                    l, fontSize = 10.sp, modifier = Modifier.weight(1f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    fontWeight = if (i == selected) FontWeight.Bold else FontWeight.Normal,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Tiny trend line for a list of values (oldest first). */
@Composable
fun Sparkline(values: List<Int>, modifier: Modifier = Modifier) {
    val line = MaterialTheme.colorScheme.primary
    if (values.size < 2) return
    Canvas(modifier) {
        val lo = values.min().toFloat()
        val hi = values.max().toFloat().let { if (it == lo) lo + 1 else it }
        val step = size.width / (values.size - 1)
        val path = Path()
        values.forEachIndexed { i, v ->
            val p = Offset(i * step, size.height - (v - lo) / (hi - lo) * size.height)
            if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
        }
        drawPath(path, line, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
        val last = values.last()
        drawCircle(line, 3.dp.toPx(), Offset(size.width, size.height - (last - lo) / (hi - lo) * size.height))
    }
}

/**
 * A day as thin bars, one per slot (e.g. 1440 minutes or 48 half hours), scaled to the day's
 * maximum. Tap or drag to read a slot.
 */
@Composable
fun DayBarStrip(values: IntArray, modifier: Modifier = Modifier, height: Dp = 64.dp, format: (Int) -> String = { "$it" }) {
    val bar = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.outlineVariant
    val cursor = MaterialTheme.colorScheme.onSurfaceVariant
    var selected by remember(values) { mutableStateOf<Int?>(null) }
    val top = (values.maxOrNull() ?: 0).coerceAtLeast(1)
    Column(modifier) {
        Text(
            selected?.let { "${slotTime(it, values.size)}  ·  ${format(values[it])}" } ?: "Tap to read a value",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Canvas(
            Modifier.fillMaxWidth().height(height)
                .pointerInput(values) { detectTapGestures { o -> selected = (o.x / size.width * values.size).toInt().coerceIn(0, values.lastIndex) } }
                .pointerInput(values) {
                    detectDragGestures { c, _ -> selected = (c.position.x / size.width * values.size).toInt().coerceIn(0, values.lastIndex) }
                },
        ) {
            val slot = size.width / values.size
            for (q in 0..4) drawLine(grid, Offset(q / 4f * size.width, 0f), Offset(q / 4f * size.width, size.height), strokeWidth = 1f)
            for (i in values.indices) {
                val h = values[i].toFloat() / top * size.height
                if (h <= 0f) continue
                val w = if (slot > 4f) slot - 2.dp.toPx().coerceAtMost(slot / 3) else slot.coerceAtLeast(1f)
                drawRect(bar, Offset(i * slot, size.height - h), Size(w, h))
            }
            drawLine(grid, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 1f)
            selected?.let { drawLine(cursor, Offset((it + 0.5f) * slot, 0f), Offset((it + 0.5f) * slot, size.height), strokeWidth = 1.dp.toPx()) }
        }
        Row(Modifier.fillMaxWidth()) {
            listOf("00", "06", "12", "18", "24").forEachIndexed { i, l ->
                Text(
                    l, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f),
                    textAlign = when (i) { 0 -> androidx.compose.ui.text.style.TextAlign.Start; 4 -> androidx.compose.ui.text.style.TextAlign.End; else -> androidx.compose.ui.text.style.TextAlign.Center },
                )
            }
        }
    }
}
