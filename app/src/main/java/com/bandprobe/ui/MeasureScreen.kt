package com.bandprobe.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bandprobe.band.MoyoungClient.ConnState
import com.bandprobe.health.Measurement
import com.bandprobe.health.Metric
import kotlinx.coroutines.delay
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
fun MeasureScreen(vm: ProbeViewModel, goTo: (Tab) -> Unit) {
    val measurements by vm.health.measurements.collectAsState()
    val measuring by vm.health.measuring.collectAsState()
    val lastResult by vm.health.lastResult.collectAsState()
    val state by vm.client.state.collectAsState()
    val ready = state == ConnState.Ready
    var filter by remember { mutableStateOf<Metric?>(null) }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Text("Measure", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold) }
        item { ConnectionBar(vm, goTo) }
        item {
            Text(
                "Sit still, wear the band snug just above the wrist bone, and don't talk during the measurement.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        lastResult?.let { r ->
            item { HealthCard("Result") { Text(r, style = MaterialTheme.typography.titleMedium) } }
        }
        Metric.entries.forEach { metric ->
            item(key = metric.name) {
                MetricCard(vm, metric, measurements.filter { it.metric == metric }, measuring?.takeIf { it.metric == metric }, busy = measuring != null, ready = ready)
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("History", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                FilterChip(selected = filter == null, onClick = { filter = null }, label = { Text("All") })
                Metric.entries.forEach { m -> FilterChip(selected = filter == m, onClick = { filter = m }, label = { Text(m.emoji) }) }
            }
        }
        val shown = measurements.filter { filter == null || it.metric == filter }.take(100)
        if (shown.isEmpty()) item {
            Text("No measurements yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(shown, key = { "${it.metric}-${it.at.toEpochMilli()}" }) { m -> HistoryRow(m) { vm.health.deleteMeasurement(m) } }
    }
}

private val timeFmt = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm")

@Composable
private fun MetricCard(
    vm: ProbeViewModel,
    metric: Metric,
    history: List<Measurement>,
    running: com.bandprobe.health.MeasureState?,
    busy: Boolean,
    ready: Boolean,
) {
    val last = history.firstOrNull()
    HealthCard("${metric.emoji}  ${metric.title}") {
        Row(verticalAlignment = Alignment.Bottom) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(last?.value?.toString() ?: "–", fontSize = 34.sp, fontWeight = FontWeight.Bold)
                    Text(" " + metric.unit, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 6.dp))
                }
                Text(
                    last?.let { it.at.atZone(ZoneId.systemDefault()).format(timeFmt) + "  ·  " + describe(metric, it.value) } ?: "not measured yet",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val trend = history.take(20).reversed().map { it.value }
            if (trend.size >= 2) Sparkline(trend, Modifier.width(90.dp).height(36.dp))
        }
        if (running != null) {
            var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
            LaunchedEffect(running.startedAt) { while (true) { now = System.currentTimeMillis(); delay(250) } }
            val elapsed = now - running.startedAt
            LinearProgressIndicator(
                progress = { (elapsed.toFloat() / running.expectedMs).coerceIn(0f, 0.97f) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                "Measuring… ${elapsed / 1000} s (usually ~${running.expectedMs / 1000} s)" +
                    (running.live?.let { "  ·  live $it bpm" } ?: "") +
                    (running.note?.let { "\n$it" } ?: ""),
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(onClick = vm.health::cancelMeasure) { Text("Cancel") }
            if (metric != Metric.HR) Text(
                "Cancel stops waiting; the band finishes its own measurement (no stop command is known).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Button(onClick = { vm.health.measure(metric) }, enabled = ready && !busy) { Text("Measure ${metric.title.lowercase()}") }
        }
        if (history.size >= 2) {
            val vals = history.map { it.value }
            Text("${history.size} readings · min ${vals.min()} · avg ${vals.average().toInt()} · max ${vals.max()}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Plain-language hint for a reading. General ranges, not medical advice. */
fun describe(metric: Metric, v: Int): String = when (metric) {
    Metric.HR -> when { v < 50 -> "low"; v <= 100 -> "normal resting range"; else -> "high for resting" }
    Metric.SPO2 -> when { v >= 95 -> "normal"; v >= 90 -> "a bit low"; else -> "low: measure again" }
    Metric.STRESS -> when { v < 30 -> "relaxed"; v < 60 -> "normal"; v < 80 -> "medium"; else -> "high" }
}

@Composable
private fun HistoryRow(m: Measurement, onDelete: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(m.metric.emoji, modifier = Modifier.width(32.dp))
            Column(Modifier.weight(1f)) {
                Text("${m.value} ${m.metric.unit}".trim() + "  ·  " + describe(m.metric, m.value), fontWeight = FontWeight.SemiBold)
                Text(m.at.atZone(ZoneId.systemDefault()).format(timeFmt), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (confirm) {
                TextButton(onClick = { confirm = false }) { Text("Keep") }
                TextButton(onClick = onDelete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            } else {
                TextButton(onClick = { confirm = true }) { Text("✕") }
            }
        }
        HorizontalDivider()
    }
}
