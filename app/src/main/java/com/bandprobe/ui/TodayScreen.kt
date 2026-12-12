package com.bandprobe.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bandprobe.band.MoyoungClient.ConnState
import com.bandprobe.health.HealthSettings
import com.bandprobe.health.HrStats
import com.bandprobe.health.Metric
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

@Composable
fun TodayScreen(
    vm: ProbeViewModel,
    permissionsOk: Boolean,
    requestPermissions: () -> Unit,
    notificationsOk: Boolean,
    requestNotifications: () -> Unit,
    goTo: (Tab) -> Unit,
) {
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column {
                Text(LocalDate.now().format(DateTimeFormatter.ofPattern("EEEE, d MMMM")), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Today", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            }
        }
        if (!permissionsOk) item {
            HealthCard("Bluetooth permission needed") {
                Text("The app needs Bluetooth access to talk to your band.")
                Button(onClick = requestPermissions) { Text("Grant") }
            }
        }
        item { ConnectionBar(vm, goTo) }
        item { StepsCard(vm) }
        item { HeartCard(vm, goTo) }
        item { BandCard(vm, goTo) }
        item { BandSettingsCard(vm) }
        item { RawLogsCard(vm) }
        item { SettingsCard(vm, notificationsOk, requestNotifications) }
        item {
            Text(
                "Not a medical device. Values come from the band's own sensors.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

@Composable
private fun StepsCard(vm: ProbeViewModel) {
    val today by vm.health.today.collectAsState()
    val history by vm.health.stepsHistory.collectAsState()
    val settings by vm.health.settings.collectAsState()
    val steps = today.steps
    val goal = settings.stepGoal
    HealthCard("Steps") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            GoalRing(progress = (steps?.steps ?: 0).toFloat() / goal.coerceAtLeast(1), size = 128.dp) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("${steps?.steps ?: "–"}", fontSize = 26.sp, fontWeight = FontWeight.Bold)
                    Text("of $goal", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.width(20.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Stat("Distance", steps?.let { "%.2f km".format(it.distanceMeters / 1000.0) } ?: "–")
                Stat("Calories", steps?.let { "${it.calories} kcal" } ?: "–")
                val left = steps?.let { goal - it.steps }
                Stat("To goal", when { left == null -> "–"; left <= 0 -> "done 🎉"; else -> "$left steps" })
            }
        }
        val days = (6 downTo 0).map { LocalDate.now().minusDays(it.toLong()) }
        val values = days.map { d -> if (d == LocalDate.now()) steps?.steps ?: history[d]?.steps ?: 0 else history[d]?.steps ?: 0 }
        if (values.count { it > 0 } >= 1) {
            HorizontalDivider()
            Text("Last 7 days", style = MaterialTheme.typography.labelLarge)
            DayBars(
                labels = days.map { if (it == LocalDate.now()) "Today" else it.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault()) },
                values = values,
                goal = goal,
            )
            val past = values.dropLast(1).filter { it > 0 }
            if (past.isNotEmpty()) Text("Daily average ${past.average().toInt()} steps over ${past.size} day(s)", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun Stat(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun HeartCard(vm: ProbeViewModel, goTo: (Tab) -> Unit) {
    val today by vm.health.today.collectAsState()
    val measurements by vm.health.measurements.collectAsState()
    val stats = HrStats.of(today.hr)
    HealthCard("Heart rate", trailing = {
        OutlinedButton(onClick = { goTo(Tab.MEASURE); vm.health.measure(Metric.HR) }) { Text("Measure") }
    }) {
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            val last = measurements.firstOrNull { it.metric == Metric.HR }
            val live = today.liveBpm?.takeIf { System.currentTimeMillis() - today.liveAt < 60_000 }
            Stat(if (live != null) "Live" else "Last", live?.let { "$it bpm" } ?: last?.let { "${it.value} bpm" } ?: "–")
            if (stats != null) {
                Stat("Low", "${stats.min}")
                Stat("Avg", "${stats.avg}")
                Stat("High", "${stats.max}")
            }
        }
        val settings by vm.health.settings.collectAsState()
        val liveStatus by vm.health.liveStatus.collectAsState()
        val series by vm.health.liveSeries.collectAsState()
        Toggle("Live heart rate, every second", settings.liveHr) { on -> vm.health.updateSettings { it.copy(liveHr = on) } }
        if (settings.liveHr) {
            if (liveStatus == null && series.size >= 2) Sparkline(series, Modifier.fillMaxWidth().height(40.dp))
            Text(
                liveStatus?.replaceFirstChar { it.uppercase() }
                    ?: "Uses the band's battery a lot faster. Pauses ${"%02d".format(HealthSettings.LIVE_PAUSE_FROM)}:00–${"%02d".format(HealthSettings.LIVE_PAUSE_UNTIL)}:00 for sleep tracking and at ${HealthSettings.LIVE_MIN_BATTERY} % battery.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val hr = today.hr
        if (hr != null) HrDayChart(hr)
        else Text(
            "The band logs your heart rate every 5 minutes on its own. Sync to load today's log.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BandCard(vm: ProbeViewModel, goTo: (Tab) -> Unit) {
    val today by vm.health.today.collectAsState()
    val state by vm.client.state.collectAsState()
    val ready = state == ConnState.Ready
    val buzzing by vm.health.buzzing.collectAsState()
    HealthCard("Band") {
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            Stat("Battery", today.battery?.let { "$it %" + if (today.charging) " ⚡" else "" } ?: "–")
            Stat("Wearing", when (today.worn) { true -> "yes"; false -> "no"; null -> "–" })
            Stat("Next alarm", nextAlarmText(today.alarms) ?: "–")
        }
        Text("Vibration strength", style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (l in 0..3) {
                FilterChip(
                    selected = today.vibration == l,
                    enabled = ready && !buzzing,
                    onClick = { vm.health.setVibration(l) },
                    label = { Text(listOf("Off", "Gentle", "Medium", "Strong")[l]) },
                )
            }
        }
        if (today.vibration == 0) Text(
            "Vibration is off: the band's alarms and reminders may not buzz. Tap Find band to check.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = vm.health::findBand, enabled = ready && !buzzing) { Text(if (buzzing) "📳 Buzzing…" else "📳 Find band") }
            OutlinedButton(onClick = { goTo(Tab.ALARMS) }) { Text("⏰ Alarms") }
        }
        if (today.syncProblems.isNotEmpty()) {
            Text(
                "Last sync had problems:\n" + today.syncProblems.joinToString("\n"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** The next enabled alarm from the band's list, as "Mon 06:30". */
fun nextAlarmText(alarms: List<com.bandprobe.band.BandAlarm>?): String? {
    val now = LocalDateTime.now()
    val next = alarms.orEmpty().filter { it.enabled && it.days.isNotEmpty() }.flatMap { a ->
        (0..7).mapNotNull { d ->
            val date = now.toLocalDate().plusDays(d.toLong())
            val t = date.atTime(a.hour, a.minute)
            if (date.dayOfWeek in a.days && t.isAfter(now)) t else null
        }.take(1)
    }.minOrNull() ?: return null
    val day = when (next.toLocalDate()) {
        now.toLocalDate() -> "Today"
        now.toLocalDate().plusDays(1) -> "Tomorrow"
        else -> next.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault())
    }
    return "$day %02d:%02d".format(next.hour, next.minute)
}

@Composable
private fun SettingsCard(vm: ProbeViewModel, notificationsOk: Boolean, requestNotifications: () -> Unit) {
    val s by vm.health.settings.collectAsState()
    val ctx = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    HealthCard("Goals & notifications", trailing = {
        androidx.compose.material3.TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide" else "Edit") }
    }) {
        if (!expanded) {
            Text(
                buildList {
                    add("Goal ${s.stepGoal} steps")
                    if (s.moveMinutes > 0) add("move reminder every ${s.moveMinutes} min")
                    if (s.hrHigh > 0) add("HR alert ≥ ${s.hrHigh}")
                }.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
            )
            if (!notificationsOk) Button(onClick = requestNotifications) { Text("Allow notifications") }
            return@HealthCard
        }
        if (!notificationsOk) {
            Text("Notifications are off for this app.", color = MaterialTheme.colorScheme.error)
            Button(onClick = requestNotifications) { Text("Allow notifications") }
        }
        var goalText by remember(s.stepGoal) { mutableStateOf(s.stepGoal.toString()) }
        OutlinedTextField(
            value = goalText,
            onValueChange = { t ->
                goalText = t.filter(Char::isDigit).take(6)
                goalText.toIntOrNull()?.takeIf { it in 500..100_000 }?.let { g -> vm.health.updateSettings { it.copy(stepGoal = g) } }
            },
            label = { Text("Daily step goal") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        ProfileSection(vm)
        HorizontalDivider()
        Toggle("Step goal reached", s.notifyGoal) { v -> vm.health.updateSettings { it.copy(notifyGoal = v) } }
        Toggle("Band battery low (20 %)", s.notifyBattery) { v -> vm.health.updateSettings { it.copy(notifyBattery = v) } }
        Toggle("Band taken off the wrist", s.notifyWear) { v -> vm.health.updateSettings { it.copy(notifyWear = v) } }
        Toggle("Band disconnected", s.notifyLink) { v -> vm.health.updateSettings { it.copy(notifyLink = v) } }
        Toggle("Reconnect automatically", s.autoReconnect) { v -> vm.health.updateSettings { it.copy(autoReconnect = v) } }
        Toggle("Stay connected when the app is closed", s.background) { v -> vm.health.updateSettings { it.copy(background = v) } }
        if (s.background) Toggle("Start after the phone restarts", s.startOnBoot) { v -> vm.health.updateSettings { it.copy(startOnBoot = v) } }
        Choice("Read the band's logs every", HealthSettings.SYNC_CHOICES, s.syncMinutes, { "$it min" }) { v ->
            vm.health.updateSettings { it.copy(syncMinutes = v) }
        }
        Choice("Move reminder (buzzes the band, 09–21 h)", listOf(0, 30, 45, 60, 90), s.moveMinutes, { if (it == 0) "Off" else "$it min" }) { v ->
            vm.health.updateSettings { it.copy(moveMinutes = v) }
        }
        Text("Fires when you took fewer than ${HealthSettings.MOVE_MIN_STEPS} steps in that time.", style = MaterialTheme.typography.bodySmall)
        InstagramSection(vm)
        Choice("High heart-rate alert", listOf(0, 110, 120, 140, 160), s.hrHigh, { if (it == 0) "Off" else "≥ $it" }) { v ->
            vm.health.updateSettings { it.copy(hrHigh = v) }
        }
        if (s.background) {
            Text(
                "A permanent notification keeps the band connected, so goals, reminders and alerts work with the app closed. " +
                    "Its Disconnect button frees the band (e.g. for Da Halo) until you tap Connect.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            BatteryOptimizationRow()
        } else {
            Text(
                "Reminders and alerts work only while the app is open.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        HorizontalDivider()
        OutlinedButton(onClick = {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, "Band Probe health export")
                .putExtra(Intent.EXTRA_TEXT, vm.health.exportText())
            ctx.startActivity(Intent.createChooser(send, "Export health data"))
        }) { Text("Export my data") }
    }
}

@Composable
fun Toggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun <T> Choice(label: String, options: List<T>, selected: T, text: (T) -> String, onSelect: (T) -> Unit) {
    Text(label, style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { o -> FilterChip(selected = o == selected, onClick = { onSelect(o) }, label = { Text(text(o)) }) }
    }
}

/** Short weekday names in the band's order (Mon first) for alarm chips. */
val WEEK: List<DayOfWeek> = DayOfWeek.entries

/**
 * Android may pause background apps to save battery (Doze). Ask to exempt this one so the
 * periodic sync and the move reminder keep their timing. Bluetooth notifications from the band
 * get through either way.
 */
@Composable
private fun BatteryOptimizationRow() {
    val ctx = LocalContext.current
    val pm = ctx.getSystemService(android.os.PowerManager::class.java)
    var exempt by remember { mutableStateOf(pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true) }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        exempt = pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true
        onPauseOrDispose { }
    }
    if (exempt) {
        Text("✅ Android won't pause the app for battery saving.", style = MaterialTheme.typography.bodySmall)
    } else {
        OutlinedButton(onClick = {
            val i = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:${ctx.packageName}"))
            runCatching { ctx.startActivity(i) }
                .onFailure { ctx.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }) { Text("Don't let Android pause the app") }
    }
}

/**
 * Height, weight, age, sex and step length, sent to the band (1/0) for its distance and
 * calorie numbers, as Da Halo does on every connect. Kept on this phone only.
 */
@Composable
private fun ProfileSection(vm: ProbeViewModel) {
    val p by vm.health.profile.collectAsState()
    var height by remember(p) { mutableStateOf(p?.heightCm?.toString() ?: "") }
    var weight by remember(p) { mutableStateOf(p?.weightKg?.toString() ?: "") }
    var age by remember(p) { mutableStateOf(p?.age?.toString() ?: "") }
    var step by remember(p) { mutableStateOf(p?.stepCm?.toString() ?: "") }
    var sex by remember(p) { mutableStateOf(p?.sex ?: 0) }
    Text("Your body (for the band's distance and calories)", style = MaterialTheme.typography.labelLarge)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        NumberField("Height cm", height, Modifier.weight(1f)) { height = it }
        NumberField("Weight kg", weight, Modifier.weight(1f)) { weight = it }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        NumberField("Age", age, Modifier.weight(1f)) { age = it }
        NumberField("Step cm", step, Modifier.weight(1f)) { step = it }
    }
    Choice("Sex", listOf(0, 1), sex, { if (it == 0) "Male" else "Female" }) { sex = it }
    val new = runCatching {
        com.bandprobe.band.CrpProtocol.Profile(height.toInt(), weight.toInt(), age.toInt(), sex, step.toInt())
            .also { com.bandprobe.band.CrpProtocol.setUserInfo(it) }
    }.getOrNull()
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        height.toIntOrNull()?.takeIf { it in 100..230 }?.let { h ->
            androidx.compose.material3.TextButton(onClick = { step = (h * 0.415).toInt().toString() }) { Text("Step from height") }
        }
        Button(onClick = { new?.let(vm.health::setProfile) }, enabled = new != null && new != p) { Text(if (p == null) "Save & send" else "Update band") }
    }
    Text(
        if (p == null) "Not set: the band uses whatever Da Halo sent last."
        else "Sent to the band on every sync. Stays on this phone.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun NumberField(label: String, value: String, modifier: Modifier, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(it.filter(Char::isDigit).take(3)) },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier,
    )
}

/** Buzz the band for Instagram messages: toggle, Notification access, options and the last one seen. */
@Composable
private fun InstagramSection(vm: ProbeViewModel) {
    val s by vm.health.settings.collectAsState()
    val last by vm.health.lastAppAlert.collectAsState()
    val ctx = LocalContext.current
    var access by remember { mutableStateOf(listenerAllowed(ctx)) }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        access = listenerAllowed(ctx)
        onPauseOrDispose { }
    }
    HorizontalDivider()
    Toggle("Buzz the band for Instagram messages", s.buzzInstagram) { v -> vm.health.updateSettings { it.copy(buzzInstagram = v) } }
    if (!s.buzzInstagram) return
    if (!access) {
        Text(
            "Band Probe needs Notification access to see that Instagram posted something. It only looks at which app " +
                "and what kind of notification, never the text, and nothing leaves the phone.",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            "If Android says it's a restricted setting: Settings → Apps → Band Probe → ⋮ → Allow restricted settings, then try again.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(onClick = {
            val i = Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            runCatching { ctx.startActivity(i) }
        }) { Text("Allow notification access") }
    } else {
        Text("✅ Notification access allowed.", style = MaterialTheme.typography.bodySmall)
    }
    Toggle("Only direct messages", s.buzzMessagesOnly) { v -> vm.health.updateSettings { it.copy(buzzMessagesOnly = v) } }
    Toggle("Quiet from 22:00 to 08:00", s.buzzQuietNight) { v -> vm.health.updateSettings { it.copy(buzzQuietNight = v) } }
    Text(
        "Two short buzzes, at most one every ${com.bandprobe.health.AppAlerts.COOLDOWN_MS / 1000} s. Only while the band is connected.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedButton(onClick = { vm.health.testAppBuzz() }) { Text("Try the buzz") }
    last?.let { Text("Last: $it", style = MaterialTheme.typography.bodySmall) }
}

private fun listenerAllowed(ctx: android.content.Context): Boolean =
    androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)
