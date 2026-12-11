package com.bandprobe.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.bandprobe.band.MoyoungClient
import com.bandprobe.band.MoyoungClient.ConnState
import com.bandprobe.band.MoyoungSleep
import java.io.File
import java.time.DayOfWeek

@Composable
fun ProbeScreen(vm: ProbeViewModel, permissionsOk: Boolean, requestPermissions: () -> Unit) {
    val state by vm.client.state.collectAsState()
    val error by vm.uiError.collectAsState()

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item { HeaderCard(permissionsOk, requestPermissions) }
            item { ConnectionCard(vm, state) }
            if (state !is ConnState.Ready) {
                item { ScanCard(vm, state) }
            } else {
                item { HandshakeCard(vm) }
                item { SimpleActionCard(vm, Action.BATTERY) { Button(onClick = vm::readBattery) { Text("Read battery") } } }
                item { SimpleActionCard(vm, Action.INFO) { Button(onClick = vm::readInfo) { Text("Read device info") } } }
                item { SimpleActionCard(vm, Action.TIME) { Button(onClick = vm::syncTime) { Text("Sync time") } } }
                item {
                    SimpleActionCard(vm, Action.FIND) {
                        Button(onClick = { vm.findBand() }) { Text("Vibrate") }
                        OutlinedButton(onClick = { vm.findBand(15_000) }) { Text("Hold 15 s") }
                        OutlinedButton(onClick = vm::buzzFive) { Text("Buzz ×5 (3 s gaps)") }
                        TextButton(onClick = { vm.cancel(Action.FIND) }) { Text("Stop") }
                    }
                }
                item { VibrationCard(vm) }
                item { WakeCard(vm) }
                item { HeartRateCard(vm) }
                item { AlarmCard(vm) }
                item { SimpleActionCard(vm, Action.READ_ALARMS) { Button(onClick = vm::readAlarms) { Text("Read alarms") } } }
                item { SleepCard(vm) }
                item {
                    SimpleActionCard(
                        vm, Action.FETCH,
                        hint = "Classic band: each request Gadgetbridge's activity fetch sends, one at a time with 10 s timeouts. CRP band (LC116): read-only queries Da Halo uses.",
                    ) { Button(onClick = vm::gbFetchReplica) { Text("Run fetch replica") } }
                }
            }
        }
        LogPanel(vm)
    }

    if (error != null) {
        AlertDialog(
            onDismissRequest = vm::clearUiError,
            confirmButton = { TextButton(onClick = vm::clearUiError) { Text("OK") } },
            title = { Text("Error") },
            text = { Text(error ?: "") },
        )
    }
}

@Composable
private fun HeaderCard(permissionsOk: Boolean, requestPermissions: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text("Band Probe: LC116 / Moyoung", style = MaterialTheme.typography.titleMedium)
            Text(
                "⚠️ Force-stop Da Halo before connecting (Settings → Apps → Da Halo → Force stop). " +
                    "Only one app can talk to the band at a time.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (!permissionsOk) {
                Spacer(Modifier.height(6.dp))
                Text("Bluetooth permissions are missing.", color = MaterialTheme.colorScheme.error)
                Button(onClick = requestPermissions) { Text("Grant Bluetooth permissions") }
            }
        }
    }
}

@Composable
private fun ConnectionCard(vm: ProbeViewModel, state: ConnState) {
    val info by vm.client.deviceInfo.collectAsState()
    val link by vm.client.link.collectAsState()
    var versionOverride by remember { mutableStateOf(vm.client.versionOverride) }
    var force20 by remember { mutableStateOf(vm.client.force20ByteChunks) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            val (label, color) = when (state) {
                ConnState.Idle -> "Not connected" to Color.Gray
                is ConnState.Connecting -> "Connecting to ${state.address}…" to Color(0xFFE6A100)
                is ConnState.Setup -> "Setting up: ${state.step}…" to Color(0xFFE6A100)
                ConnState.Ready -> "Connected" to Color(0xFF2E7D32)
                is ConnState.Failed -> "Failed: ${state.reason}" to MaterialTheme.colorScheme.error
                is ConnState.Disconnected -> "Disconnected (${state.reason})" to Color.Gray
            }
            Text(label, color = color, fontWeight = FontWeight.Bold)
            link?.let { l ->
                val proto = if (l.family == com.bandprobe.band.BandFamily.CRP) "CRP (FDDA)" else "Moyoung FEEA ${l.detected} (using ${l.effective})"
                Mono("${l.address}  $proto  MTU ${l.mtu}  chunk ${l.chunkSize} B")
            }
            info?.let { i ->
                Mono("manufacturer: ${i.manufacturer ?: "-"}   model: ${i.model ?: "-"}")
                Mono("firmware: ${i.firmware ?: "-"}   software: ${i.software ?: "-"}")
            }
            if (state == ConnState.Ready || state is ConnState.Setup || state is ConnState.Connecting) {
                OutlinedButton(onClick = vm::disconnect) { Text("Disconnect") }
            }
            HorizontalDivider(Modifier.padding(vertical = 6.dp))
            Text("Debug overrides", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MoyoungClient.VersionOverride.entries.forEach { v ->
                    FilterChip(
                        selected = versionOverride == v,
                        onClick = { versionOverride = v; vm.setVersionOverride(v) },
                        label = { Text(if (v == MoyoungClient.VersionOverride.AUTO) "auto" else v.name) },
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = force20, onCheckedChange = { force20 = it; vm.setForce20(it) })
                Spacer(Modifier.width(8.dp))
                Text("Force 20-byte write chunks", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun ScanCard(vm: ProbeViewModel, state: ConnState) {
    val scanning by vm.client.scanning.collectAsState()
    val results by vm.client.scanResults.collectAsState()
    var mac by rememberSaveable { mutableStateOf(ProbeViewModel.DEFAULT_MAC) }
    val busy = state is ConnState.Connecting || state is ConnState.Setup

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { if (scanning) vm.stopScan() else vm.startScan() }, enabled = !busy) {
                    Text(if (scanning) "Stop scan" else "Scan")
                }
                if (scanning) Text("scanning…", Modifier.align(Alignment.CenterVertically))
            }
            results.forEach { r ->
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = !busy) { vm.connect(r.address) }.padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            (r.name ?: "(no name)") + if (r.looksLikeLc116) "  ★ LC116" else if (r.advertisesMoyoung) "  (Moyoung svc)" else "",
                            fontWeight = if (r.looksLikeLc116) FontWeight.Bold else FontWeight.Normal,
                        )
                        Mono("${r.address}  ${r.rssi} dBm")
                    }
                    Text("Connect", color = MaterialTheme.colorScheme.primary)
                }
            }
            if (results.isEmpty() && !scanning) Text("No devices yet. Press Scan.", style = MaterialTheme.typography.bodySmall)
            HorizontalDivider(Modifier.padding(vertical = 6.dp))
            Text("Or connect directly by MAC:", style = MaterialTheme.typography.labelMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = mac,
                    onValueChange = { mac = it.trim() },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
                )
                Spacer(Modifier.width(8.dp))
                Button(onClick = { vm.connect(mac) }, enabled = !busy) { Text("Connect") }
            }
            Spacer(Modifier.height(6.dp))
            BindKeyField(vm)
        }
    }
}

@Composable
private fun BindKeyField(vm: ProbeViewModel) {
    val key by vm.bindKey.collectAsState()
    OutlinedTextField(
        value = key,
        onValueChange = vm::setBindKey,
        singleLine = true,
        label = { Text("CRP key (8 digits from the Da Halo capture)") },
        keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun WakeCard(vm: ProbeViewModel) {
    val family by vm.client.family.collectAsState()
    if (family != com.bandprobe.band.BandFamily.CRP) return
    SimpleActionCard(
        vm, Action.WAKE,
        hint = "Phone-driven alarm prototype: buzz, pause, repeat until the band counts 20 steps, you take the band off, Stop, or 5 min. The step counter is also read every 2 s and shown in the result.",
    ) {
        Button(onClick = { vm.wakeTest(20) }) { Text("Start (20 steps)") }
        OutlinedButton(onClick = { vm.wakeTest(20, onMs = 3_000, offMs = 12_000) }) { Text("3 s buzz / 12 s pause") }
        TextButton(onClick = { vm.cancel(Action.WAKE) }) { Text("Stop") }
    }
}

@Composable
private fun VibrationCard(vm: ProbeViewModel) {
    val family by vm.client.family.collectAsState()
    if (family != com.bandprobe.band.BandFamily.CRP) return
    SimpleActionCard(vm, Action.VIBRATION, hint = "Level used by alarms and find. Seen in Da Halo: 2 (default) and 3. 4 and 5 are experimental (never sent by Da Halo). Each set buzzes 3 s so you can compare.") {
        OutlinedButton(onClick = vm::readVibration) { Text("Read") }
        for (l in com.bandprobe.band.CrpCmd.VIBRATION_LEVELS) Button(onClick = { vm.setVibration(l) }) { Text("Set $l") }
        for (l in com.bandprobe.band.CrpCmd.VIBRATION_EXPERIMENTAL) {
            OutlinedButton(onClick = { vm.setVibration(l, experimental = true) }) { Text("Try $l ⚠️") }
        }
    }
}

@Composable
private fun HandshakeCard(vm: ProbeViewModel) {
    val family by vm.client.family.collectAsState()
    if (family != com.bandprobe.band.BandFamily.CRP) return
    SimpleActionCard(
        vm, Action.HANDSHAKE,
        hint = "Runs automatically on connect when a key is set. Without it the LC116 ignores HR, find, alarms and history.",
        extra = { BindKeyField(vm) },
    ) { Button(onClick = vm::handshake) { Text("Run handshake") } }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SimpleActionCard(
    vm: ProbeViewModel,
    action: Action,
    hint: String? = null,
    extra: @Composable () -> Unit = {},
    buttons: @Composable () -> Unit,
) {
    val results by vm.results.collectAsState()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(action.title, style = MaterialTheme.typography.titleSmall)
            hint?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { buttons() }
            extra()
            ResultView(results[action])
        }
    }
}

@Composable
private fun ResultView(r: ActionResult?) {
    if (r == null) return
    val color = when {
        r.running -> Color(0xFFE6A100)
        r.ok == true -> Color(0xFF2E7D32)
        r.ok == false -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurface
    }
    val prefix = when {
        r.running -> "⏳ "
        r.ok == true -> "✅ "
        r.ok == false -> "❌ "
        else -> ""
    }
    Text(prefix + r.text, color = color, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
}

@Composable
private fun HeartRateCard(vm: ProbeViewModel) {
    val active by vm.hrActive.collectAsState()
    val bpm by vm.bpm.collectAsState()
    SimpleActionCard(vm, Action.HR, extra = {
        Text(bpm ?: "-- bpm", style = MaterialTheme.typography.headlineMedium)
    }) {
        if (!active) Button(onClick = vm::startHeartRate) { Text("Start") }
        else OutlinedButton(onClick = { vm.stopHeartRate() }) { Text("Stop") }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun AlarmCard(vm: ProbeViewModel) {
    var slot by rememberSaveable { mutableIntStateOf(0) }
    var hour by rememberSaveable { mutableIntStateOf(6) }
    var minute by rememberSaveable { mutableIntStateOf(30) }
    var days by rememberSaveable { mutableStateOf(listOf(1, 2, 3, 4, 5)) } // ISO day numbers
    var enabled by rememberSaveable { mutableStateOf(true) }
    var mode by rememberSaveable { mutableStateOf(AlarmMode.BOTH) }
    var showPicker by remember { mutableStateOf(false) }

    val family by vm.client.family.collectAsState()
    SimpleActionCard(vm, Action.SET_ALARM, extra = {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (family == com.bandprobe.band.BandFamily.CRP) {
                Text(
                    "CRP (LC116): 9/1 alarm from the Da Halo capture. Weekly alarms only (pick at least one day). " +
                        "Mode chips are ignored. Delete isn't captured: set the slot OFF instead.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Slot")
                TextButton(onClick = { if (slot > 0) slot-- }) { Text("−") }
                Text("$slot", fontWeight = FontWeight.Bold)
                TextButton(onClick = { if (slot < 7) slot++ }) { Text("+") }
                Spacer(Modifier.width(12.dp))
                OutlinedButton(onClick = { showPicker = true }) { Text("%02d:%02d".format(hour, minute)) }
                Spacer(Modifier.width(12.dp))
                Switch(checked = enabled, onCheckedChange = { enabled = it })
                Text(if (enabled) " on" else " off")
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                DayOfWeek.entries.forEach { d ->
                    FilterChip(
                        selected = d.value in days,
                        onClick = { days = if (d.value in days) days - d.value else days + d.value },
                        label = { Text(d.name.take(2).lowercase().replaceFirstChar(Char::uppercase)) },
                    )
                }
            }
            Text(
                if (days.isEmpty()) "No days = one-shot alarm at the next %02d:%02d".format(hour, minute) else "Repeats on the selected days",
                style = MaterialTheme.typography.bodySmall,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                AlarmMode.entries.forEach { m ->
                    FilterChip(selected = mode == m, onClick = { mode = m }, label = { Text(m.label) })
                }
            }
        }
    }) {
        Button(onClick = {
            vm.setAlarm(slot, hour, minute, days.map { DayOfWeek.of(it) }.toSet(), enabled, mode)
        }) { Text("Set alarm") }
        OutlinedButton(onClick = { vm.deleteAlarm(slot) }) { Text("Delete slot") }
    }

    if (showPicker) {
        val tp = rememberTimePickerState(initialHour = hour, initialMinute = minute, is24Hour = true)
        AlertDialog(
            onDismissRequest = { showPicker = false },
            confirmButton = {
                TextButton(onClick = { hour = tp.hour; minute = tp.minute; showPicker = false }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { showPicker = false }) { Text("Cancel") } },
            text = { TimePicker(state = tp) },
        )
    }
}

@Composable
private fun SleepCard(vm: ProbeViewModel) {
    val sessions by vm.sleepSessions.collectAsState()
    SimpleActionCard(
        vm, Action.SLEEP,
        hint = "Requests today / yesterday / day before (30 s timeout each) and decodes the stages.",
        extra = {
            MoyoungSleep.lastNight(sessions)?.let { s ->
                Spacer(Modifier.height(8.dp))
                Text("Last night", style = MaterialTheme.typography.labelLarge)
                SleepTimeline(s)
            }
        },
    ) { Button(onClick = vm::syncSleep) { Text("Sync sleep") } }
}

@Composable
private fun LogPanel(vm: ProbeViewModel) {
    val entries by vm.log.entries.collectAsState()
    val context = LocalContext.current
    var expanded by rememberSaveable { mutableStateOf(true) }
    val listState = rememberLazyListState()
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { it.write(vm.log.export().toByteArray()) }
            }.onSuccess { vm.log.info("log saved to $uri") }
                .onFailure { vm.log.error("save failed: ${it.message}") }
        }
    }

    LaunchedEffect(entries.size, expanded) {
        if (expanded && entries.isNotEmpty()) listState.scrollToItem(entries.size - 1)
    }

    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { expanded = !expanded }) { Text((if (expanded) "▼" else "▲") + " Log (${entries.size})") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { copyLog(context, vm.log.export()) }) { Text("Copy") }
            TextButton(onClick = { shareLog(context, vm.log.export()) }) { Text("Share") }
            TextButton(onClick = { saveLauncher.launch("bandprobe-log-${System.currentTimeMillis() / 1000}.txt") }) { Text("Save") }
            TextButton(onClick = vm.log::clear) { Text("Clear") }
        }
        if (expanded) {
            LazyColumn(Modifier.fillMaxWidth().height(240.dp).padding(horizontal = 4.dp), state = listState) {
                items(entries) { e ->
                    val color = when (e.dir) {
                        "TX" -> Color(0xFF1565C0)
                        "RX" -> Color(0xFF2E7D32)
                        "ERR" -> Color(0xFFC62828)
                        "WARN" -> Color(0xFFE65100)
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Text(e.format(), fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = color, lineHeight = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun Mono(text: String) = Text(text, fontFamily = FontFamily.Monospace, fontSize = 11.sp)

private const val CLIP_LIMIT = 200_000

private fun copyLog(context: Context, text: String) {
    val clip = if (text.length > CLIP_LIMIT) "…(truncated, use Save for the full log)\n" + text.takeLast(CLIP_LIMIT) else text
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("BandProbe log", clip))
}

private fun shareLog(context: Context, text: String) {
    val dir = File(context.cacheDir, "logs").apply { mkdirs() }
    val file = File(dir, "bandprobe-log.txt").apply { writeText(text) }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, "BandProbe log")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(send, "Share log"))
}
