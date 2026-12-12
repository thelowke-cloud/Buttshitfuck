package com.bandprobe.ui

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.os.Process
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.bandprobe.health.ScreenTime

/**
 * Screen-time nudges: the band buzzes after too long in chosen apps (scrolling, a phone game)
 * or on the phone after bedtime, and a plain timer for what the phone can't see (a PC game).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ScreenTimeCard(vm: ProbeViewModel) {
    val s by vm.health.settings.collectAsState()
    val now by vm.health.screenTime.collectAsState()
    val timer by vm.health.timer.collectAsState()
    val ctx = LocalContext.current
    var access by remember { mutableStateOf(usageAllowed(ctx)) }
    var expanded by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        access = usageAllowed(ctx)
        onPauseOrDispose { }
    }
    HealthCard("Screen time nudges", trailing = {
        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide" else "Edit") }
    }) {
        val summary = buildList {
            if (s.scrollApps.isNotEmpty()) add("${s.scrollApps.size} app(s) after ${s.scrollLimit} min")
            if (s.curfew >= 0) add("phone after ${curfewText(s.curfew)}")
        }
        Text(if (summary.isEmpty()) "Off. Tap Edit to pick apps." else summary.joinToString(" · "), style = MaterialTheme.typography.bodyMedium)
        now?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
        if (s.scrollApps.isNotEmpty() && !access) UsageHint(ctx)

        // Timer, always visible: quick to start before a game.
        Text("Timer (for things the phone can't see, like a game on the PC)", style = MaterialTheme.typography.labelLarge)
        if (timer != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(timer!!, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = { vm.health.extendTimer(15) }) { Text("+15 min") }
                OutlinedButton(onClick = vm.health::stopTimer) { Text("Stop") }
            }
        } else {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                vm.health.timerLengths.forEach { m -> OutlinedButton(onClick = { vm.health.startTimer(m) }) { Text(if (m < 60 || m % 60 != 0) "$m min" else "${m / 60} h") } }
            }
        }
        Text(
            "Also in the quick settings: pull down twice, tap ✏️ (edit) and drag the Band Probe \"Timer\" tile up.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!expanded) return@HealthCard

        HorizontalDivider()
        if (access) Text("✅ Usage access allowed.", style = MaterialTheme.typography.bodySmall) else if (s.scrollApps.isEmpty()) UsageHint(ctx)
        Text("Apps", style = MaterialTheme.typography.labelLarge)
        Text(
            if (s.scrollApps.isEmpty()) "None yet" else s.scrollApps.joinToString(", ") { vm.health.appName(it) },
            style = MaterialTheme.typography.bodyMedium,
        )
        TextButton(onClick = { picking = true }) { Text("Choose apps") }
        Text("Nudge after, in one go", style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ScreenTime.LIMITS.forEach { m -> FilterChip(selected = s.scrollLimit == m, onClick = { vm.health.updateSettings { it.copy(scrollLimit = m) } }, label = { Text("$m min") }) }
        }
        Text(
            "Then again every ${ScreenTime.REPEAT_MIN} min, stronger each time. Switching between the chosen apps or leaving for under " +
                "${ScreenTime.BREAK_MS / 60_000} min doesn't reset it.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text("Phone in bed: nudge when the screen is on 5+ min after", style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ScreenTime.CURFEWS.forEach { c -> FilterChip(selected = s.curfew == c, onClick = { vm.health.updateSettings { it.copy(curfew = c) } }, label = { Text(if (c < 0) "Off" else curfewText(c)) }) }
        }
        Text(
            "Until 05:00, then every ${ScreenTime.CURFEW_REPEAT_MIN} min. Only while the band is connected. Band Probe sees which app is in front, nothing inside it.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (picking) PickAppsDialog(ctx, s.scrollApps, onDismiss = { picking = false }) { set ->
        vm.health.updateSettings { it.copy(scrollApps = set) }
        picking = false
    }
}

private fun curfewText(c: Int) = "%02d:%02d".format(c / 60, c % 60)

@Composable
private fun UsageHint(ctx: Context) {
    Text("Band Probe needs Usage access to see which app is open.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    Text(
        "In the list, open Band Probe and allow it. If Android says it's a restricted setting: Settings → Apps → Band Probe → ⋮ → Allow restricted settings.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Button(onClick = { runCatching { ctx.startActivity(Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS)) } }) { Text("Allow usage access") }
}

@Composable
private fun PickAppsDialog(ctx: Context, selected: Set<String>, onDismiss: () -> Unit, onSave: (Set<String>) -> Unit) {
    var chosen by remember { mutableStateOf(selected) }
    val apps = remember {
        val pm = ctx.packageManager
        pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .distinctBy { it.first }
            .filter { it.first != ctx.packageName }
            .sortedWith(compareBy({ it.first !in selected }, { it.second.lowercase() }))
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Which apps count?") },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(apps, key = { it.first }) { (pkg, label) ->
                    Row(
                        Modifier.fillMaxWidth().clickable { chosen = if (pkg in chosen) chosen - pkg else chosen + pkg }.padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = pkg in chosen, onCheckedChange = null)
                        Column(Modifier.padding(start = 8.dp)) { Text(label) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(chosen) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun usageAllowed(ctx: Context): Boolean {
    val ops = ctx.getSystemService(AppOpsManager::class.java) ?: return false
    @Suppress("DEPRECATION")
    val mode = if (android.os.Build.VERSION.SDK_INT >= 29) {
        ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
    } else {
        ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
    }
    return mode == AppOpsManager.MODE_ALLOWED
}
