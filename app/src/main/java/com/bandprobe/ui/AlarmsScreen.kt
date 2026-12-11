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
    val results by vm.results.collectAsState()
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
            val wake = results[Action.WAKE]
            HealthCard("Hard-to-ignore wake-up") {
                Text(
                    "The phone buzzes the band, gentle at first and then harder, until you walk 20 steps or take the band off. " +
                        "For now it starts when you tap it; your Budík app will start it at alarm time.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { vm.wakeEscalating() }, enabled = ready && wake?.running != true) { Text("Try it now") }
                    if (wake?.running == true) OutlinedButton(onClick = { vm.cancel(Action.WAKE) }) { Text("Stop") }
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
