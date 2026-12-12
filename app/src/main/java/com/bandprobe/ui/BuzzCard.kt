package com.bandprobe.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import com.bandprobe.health.AppAlerts

/**
 * Which apps' notifications buzz the band, and how: Off or 1–3 short buzzes per app, plus
 * ringing for calls. Needs Notification access; only the app, channel, category and flags of a
 * notification are used, never its text.
 */
@Composable
fun BuzzCard(vm: ProbeViewModel) {
    val s by vm.health.settings.collectAsState()
    val alerts by vm.health.appAlerts.collectAsState()
    val ctx = LocalContext.current
    var access by remember { mutableStateOf(listenerAllowed(ctx)) }
    var expanded by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        access = listenerAllowed(ctx)
        onPauseOrDispose { }
    }
    val on = s.appBuzz.isNotEmpty() || s.buzzCalls
    HealthCard("Buzz for notifications", trailing = {
        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide" else "Edit") }
    }) {
        val summary = buildList {
            s.appBuzz.keys.forEach { add(vm.health.appName(it)) }
            if (s.buzzCalls) add("calls")
        }
        Text(if (summary.isEmpty()) "Off. Tap Edit to pick apps." else summary.joinToString(" · "), style = MaterialTheme.typography.bodyMedium)
        if (on && !access) AccessHint(ctx)
        if (!expanded) {
            alerts.firstOrNull()?.let { Text("Last: $it", style = MaterialTheme.typography.bodySmall) }
            return@HealthCard
        }
        if (!on && !access) AccessHint(ctx)
        if (access) Text("✅ Notification access allowed.", style = MaterialTheme.typography.bodySmall)

        val installed = remember { AppAlerts.KNOWN.filter { isInstalled(ctx, it.first) }.map { it.first } }
        val rows = (installed + s.appBuzz.keys).distinct()
        rows.forEach { pkg ->
            AppRow(vm.health.appName(pkg), s.appBuzz[pkg]) { n ->
                vm.health.updateSettings { it.copy(appBuzz = if (n == null) it.appBuzz - pkg else it.appBuzz + (pkg to n)) }
            }
        }
        TextButton(onClick = { adding = true }) { Text("＋ Another app") }
        Toggle("Phone calls: long buzzes until you answer", s.buzzCalls) { v -> vm.health.updateSettings { it.copy(buzzCalls = v) } }
        HorizontalDivider()
        Toggle("Only messages (not likes, follows…)", s.buzzMessagesOnly) { v -> vm.health.updateSettings { it.copy(buzzMessagesOnly = v) } }
        Toggle("Quiet from 22:00 to 08:00", s.buzzQuietNight) { v -> vm.health.updateSettings { it.copy(buzzQuietNight = v) } }
        Toggle("Follow the phone's Do Not Disturb", s.buzzFollowDnd) { v -> vm.health.updateSettings { it.copy(buzzFollowDnd = v) } }
        Text(
            "At most one buzz per app every ${AppAlerts.COOLDOWN_MS / 1000} s, only while the band is connected. Band Probe sees which app " +
                "and what kind of notification, never the text, and nothing leaves the phone.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Try:", style = MaterialTheme.typography.labelLarge)
            AppAlerts.PATTERNS.forEach { n -> OutlinedButton(onClick = { vm.health.testAppBuzz(n) }) { Text("×$n") } }
        }
        if (alerts.isNotEmpty()) {
            Text("Recent", style = MaterialTheme.typography.labelLarge)
            alerts.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
    if (adding) AddAppDialog(ctx, exclude = s.appBuzz.keys, onDismiss = { adding = false }) { pkg ->
        vm.health.updateSettings { it.copy(appBuzz = it.appBuzz + (pkg to 1)) }
        adding = false
    }
}

@Composable
private fun AppRow(name: String, count: Int?, onChange: (Int?) -> Unit) {
    Text(name, style = MaterialTheme.typography.labelLarge)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(selected = count == null, onClick = { onChange(null) }, label = { Text("Off") })
        AppAlerts.PATTERNS.forEach { n -> FilterChip(selected = count == n, onClick = { onChange(n) }, label = { Text("×$n") }) }
    }
}

@Composable
private fun AccessHint(ctx: Context) {
    Text(
        "Band Probe needs Notification access to see that an app posted something.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
    )
    Text(
        "If Android says it's a restricted setting: Settings → Apps → Band Probe → ⋮ → Allow restricted settings, then try again.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Button(onClick = { runCatching { ctx.startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } }) {
        Text("Allow notification access")
    }
}

@Composable
private fun AddAppDialog(ctx: Context, exclude: Set<String>, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val apps = remember {
        val pm = ctx.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        pm.queryIntentActivities(launcher, 0)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .distinctBy { it.first }
            .filter { it.first != ctx.packageName }
            .sortedBy { it.second.lowercase() }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Buzz for which app?") },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(apps.filter { it.first !in exclude }, key = { it.first }) { (pkg, label) ->
                    Column(Modifier.fillMaxWidth().clickable { onPick(pkg) }.padding(vertical = 10.dp)) { Text(label) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun isInstalled(ctx: Context, pkg: String): Boolean =
    runCatching { ctx.packageManager.getApplicationInfo(pkg, 0); true }.getOrDefault(false)

private fun listenerAllowed(ctx: Context): Boolean =
    androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)
