package com.bandprobe.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bandprobe.band.BandAlarm
import com.bandprobe.band.MoyoungClient.ConnState
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Locale

@Composable
fun AlarmsScreen(vm: ProbeViewModel, goTo: (Tab) -> Unit) {
    val today by vm.health.today.collectAsState()
    val msg by vm.health.alarmMessage.collectAsState()
    val state by vm.client.state.collectAsState()
    val ready = state == ConnState.Ready
    var editing by remember { mutableStateOf<BandAlarm?>(null) }
    val alarms = today.alarms.orEmpty().sortedWith(compareBy({ it.hour }, { it.minute }))

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Text("Alarms", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold) }
        item { ConnectionBar(vm, goTo) }
        item { SmartAlarmCard(vm, ready) }
        item { NapCard(vm, ready) }
        item {
            HealthCard("On the band", trailing = { TextButton(onClick = vm.health::refreshAlarms, enabled = ready) { Text("Refresh") } }) {
                nextAlarmText(today.alarms)?.let { Text("Next: $it", style = MaterialTheme.typography.titleMedium) }
                Text(
                    "These ring on the band even when the phone is off. The band buzzes a few times and stops by itself.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                msg?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
        if (today.alarms == null) item {
            Text(if (ready) "Tap Refresh to read the alarms from the band." else "Connect to see the band's alarms.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(alarms, key = { it.slot }) { a ->
            AlarmRow(a, enabled = ready, onToggle = { vm.health.saveAlarm(a.copy(enabled = it)) }, onEdit = { editing = a })
        }
        item {
            val nextSlot = (alarms.maxOfOrNull { it.slot } ?: -1) + 1
            Button(
                onClick = { editing = BandAlarm(nextSlot, true, 7, 0, DayOfWeek.entries.take(5).toSet()) },
                enabled = ready && today.alarms != null && nextSlot <= 15,
            ) { Text("＋ Add alarm") }
        }
        item {
            Text(
                "Deleting an alarm hasn't been captured from Da Halo yet, so turn it off instead.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item {
            val wake by vm.health.wake.collectAsState()
            HealthCard("Hard-to-ignore wake-up") {
                Text(
                    "What the smart alarm does at wake time: the phone buzzes the band, gentle at first and then harder, " +
                        "until you walk 20 steps or take the band off (or tap Stop).",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { vm.health.wakeUp("Test") }, enabled = ready && wake?.running != true) { Text("Try it now") }
                    if (wake?.running == true) OutlinedButton(onClick = vm.health::stopWake) { Text("Stop") }
                }
                wake?.let { Text(it.text, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }

    editing?.let { a -> AlarmDialog(a, isNew = alarms.none { it.slot == a.slot }, onDismiss = { editing = null }) { vm.health.saveAlarm(it); editing = null } }
}

@Composable
private fun AlarmRow(a: BandAlarm, enabled: Boolean, onToggle: (Boolean) -> Unit, onEdit: () -> Unit) {
    HealthCard("", modifier = Modifier.clickable(enabled = enabled, onClick = onEdit)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "%02d:%02d".format(a.hour, a.minute),
                    fontSize = 36.sp,
                    fontWeight = FontWeight.Light,
                    color = if (a.enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(daysText(a.days), style = MaterialTheme.typography.bodyMedium)
            }
            Switch(checked = a.enabled, onCheckedChange = onToggle, enabled = enabled)
        }
    }
}

fun daysText(days: Set<DayOfWeek>): String = when {
    days.size == 7 -> "Every day"
    days == DayOfWeek.entries.take(5).toSet() -> "Weekdays"
    days == setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY) -> "Weekends"
    days.isEmpty() -> "Once"
    else -> DayOfWeek.entries.filter { it in days }.joinToString(" ") { it.getDisplayName(TextStyle.SHORT, Locale.getDefault()) }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun AlarmDialog(alarm: BandAlarm, isNew: Boolean, onDismiss: () -> Unit, onSave: (BandAlarm) -> Unit) {
    val tp = rememberTimePickerState(initialHour = alarm.hour, initialMinute = alarm.minute, is24Hour = true)
    var days by remember { mutableStateOf(alarm.days) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) "New alarm" else "Edit alarm") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TimeInput(state = tp)
                Text("Repeat", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DayOfWeek.entries.forEach { d ->
                        FilterChip(
                            selected = d in days,
                            onClick = { days = if (d in days) days - d else days + d },
                            label = { Text(d.getDisplayName(TextStyle.SHORT, Locale.getDefault()).take(2)) },
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = { days = DayOfWeek.entries.take(5).toSet() }) { Text("Weekdays") }
                    TextButton(onClick = { days = DayOfWeek.entries.toSet() }) { Text("Every day") }
                }
                if (days.isEmpty()) Text("Pick at least one day (one-time alarms aren't supported yet).", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = days.isNotEmpty(), onClick = { onSave(alarm.copy(hour = tp.hour, minute = tp.minute, days = days, enabled = true)) }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * The phone-driven smart alarm: wakes you up to [com.bandprobe.health.SmartAlarmConfig.window]
 * minutes early when the band's minute log shows you moving, at the latest at the set time.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SmartAlarmCard(vm: ProbeViewModel, ready: Boolean) {
    val c by vm.health.smartAlarm.collectAsState()
    val status by vm.health.smartStatus.collectAsState()
    val wake by vm.health.wake.collectAsState()
    var picking by remember { mutableStateOf(false) }
    val next = com.bandprobe.health.SmartAlarm.nextTarget(java.time.LocalDateTime.now(), c)
    HealthCard("Smart alarm", trailing = { Switch(checked = c.enabled, onCheckedChange = { vm.health.setSmartAlarm(c.copy(enabled = it)) }) }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).clickable { picking = true }) {
                Text(
                    "%02d:%02d".format(c.hour, c.minute),
                    fontSize = 36.sp,
                    fontWeight = FontWeight.Light,
                    color = if (c.enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    if (c.window == 0) "${daysText(c.days)} · at this time" else "${daysText(c.days)} · up to ${c.window} min earlier if you're stirring",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        Text("Wake me early by up to", style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            com.bandprobe.health.SmartAlarm.WINDOWS.forEach { w ->
                FilterChip(selected = c.window == w, onClick = { vm.health.setSmartAlarm(c.copy(window = w)) }, label = { Text(if (w == 0) "Exact" else "$w min") })
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            DayOfWeek.entries.forEach { d ->
                FilterChip(
                    selected = d in c.days,
                    onClick = { vm.health.setSmartAlarm(c.copy(days = if (d in c.days) c.days - d else c.days + d)) },
                    label = { Text(d.getDisplayName(TextStyle.SHORT, Locale.getDefault()).take(2)) },
                )
            }
        }
        if (c.enabled && next != null) {
            val start = com.bandprobe.health.SmartAlarm.windowStart(next, c)
            val day = next.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault())
            Text(
                if (c.window == 0) "Next: $day ${next.toLocalTime()}" else "Next: $day, watching from ${start.toLocalTime()}, latest ${next.toLocalTime()}",
                style = MaterialTheme.typography.titleSmall,
            )
        } else if (c.enabled) {
            Text("Pick at least one day.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        if (wake?.running == true || status != null) OutlinedButton(onClick = vm.health::stopWake) { Text("Stop") }
        Text(
            "Keep Band Probe connected overnight (background on). During the window the phone reads the band's minute-by-minute " +
                "movement every 2 minutes; 2 restless minutes out of 5 count as lighter sleep. If the band isn't connected at " +
                "the time, the phone rings instead.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!ready && c.enabled) Text("Band not connected right now.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
    if (picking) TimeDialog(c.hour, c.minute, onDismiss = { picking = false }) { h, m ->
        vm.health.setSmartAlarm(c.copy(hour = h, minute = m, enabled = true))
        picking = false
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimeDialog(hour: Int, minute: Int, onDismiss: () -> Unit, onSave: (Int, Int) -> Unit) {
    val tp = rememberTimePickerState(initialHour = hour, initialMinute = minute, is24Hour = true)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Latest wake-up time") },
        text = { TimeInput(state = tp) },
        confirmButton = { TextButton(onClick = { onSave(tp.hour, tp.minute) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Power nap: wake [length] minutes after the band sees you fall asleep. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NapCard(vm: ProbeViewModel, ready: Boolean) {
    val nap by vm.health.nap.collectAsState()
    var length by remember { mutableStateOf(20) }
    val running = nap?.running == true
    HealthCard("Power nap") {
        if (!running) {
            Text("Sleep for", style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                com.bandprobe.health.PowerNap.LENGTHS.forEach { m -> FilterChip(selected = length == m, onClick = { length = m }, label = { Text("$m min") }) }
            }
            Button(onClick = { vm.health.startNap(length) }, enabled = ready) { Text("Start $length-min nap") }
        } else {
            OutlinedButton(onClick = vm.health::stopNap) { Text("Stop") }
        }
        nap?.let { Text(it.text, style = MaterialTheme.typography.bodySmall) }
        Text(
            "The timer starts when you fall asleep: the phone reads the band's minute-by-minute movement every minute, and " +
                "${com.bandprobe.health.PowerNap.ONSET_STILL} minutes lying still in a row count as asleep. If that doesn't happen, the nap " +
                "ends ${com.bandprobe.health.PowerNap.FALL_ASLEEP_MAX} min after the planned time. 10–25 min wakes you before deep sleep; 90 min is a full sleep cycle.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
