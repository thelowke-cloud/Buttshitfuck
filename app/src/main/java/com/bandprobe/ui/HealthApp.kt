package com.bandprobe.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bandprobe.band.MoyoungClient.ConnState
import java.time.Duration
import java.time.Instant

enum class Tab(val label: String, val icon: String) {
    TODAY("Today", "🏠"),
    SLEEP("Sleep", "🌙"),
    MEASURE("Measure", "❤️"),
    ALARMS("Alarms", "⏰"),
    LAB("Lab", "🧪"),
}

/** The app shell: five tabs. Lab is the original test screen, unchanged. */
@Composable
fun HealthApp(
    vm: ProbeViewModel,
    permissionsOk: Boolean,
    requestPermissions: () -> Unit,
    notificationsOk: Boolean,
    requestNotifications: () -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(Tab.TODAY) }
    // A widget tap asks for a tab.
    androidx.compose.runtime.LaunchedEffect(Unit) {
        MainActivity.openTab.collect { name ->
            Tab.entries.firstOrNull { it.name == name }?.let { tab = it }
            if (name != null) MainActivity.openTab.value = null
        }
    }
    Scaffold(
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t,
                        onClick = { tab = t },
                        icon = { Text(t.icon, fontSize = 20.sp) },
                        label = { Text(t.label) },
                    )
                }
            }
        },
    ) { inner ->
        Box(Modifier.fillMaxSize().padding(inner).consumeWindowInsets(inner)) {
            when (tab) {
                Tab.TODAY -> TodayScreen(vm, permissionsOk, requestPermissions, notificationsOk, requestNotifications, goTo = { tab = it })
                Tab.SLEEP -> SleepScreen(vm, goTo = { tab = it })
                Tab.MEASURE -> MeasureScreen(vm, goTo = { tab = it })
                Tab.ALARMS -> AlarmsScreen(vm, goTo = { tab = it })
                Tab.LAB -> ProbeScreen(vm, permissionsOk, requestPermissions)
            }
        }
    }
}

/** A titled card used by all health tabs. */
@Composable
fun HealthCard(title: String, modifier: Modifier = Modifier, trailing: @Composable () -> Unit = {}, content: @Composable ColumnScope.() -> Unit) {
    Card(modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (title.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                trailing()
            }
            content()
        }
    }
}

/**
 * Connection status line shared by the health tabs: dot + state, battery, last sync, and the
 * one button that makes sense right now (Connect / Sync / set up in Lab).
 */
@Composable
fun ConnectionBar(vm: ProbeViewModel, goTo: (Tab) -> Unit) {
    val state by vm.client.state.collectAsState()
    val today by vm.health.today.collectAsState()
    val lastMac by vm.lastMac.collectAsState()
    val settings by vm.health.settings.collectAsState()
    val ready = state == ConnState.Ready
    val (dot, text) = when (val s = state) {
        ConnState.Ready -> Color(0xFF2E7D32) to "Connected"
        is ConnState.Connecting -> Color(0xFFF9A825) to "Connecting…"
        is ConnState.Setup -> Color(0xFFF9A825) to "Setting up…"
        is ConnState.Failed -> Color(0xFFC62828) to "Not connected"
        is ConnState.Disconnected -> Color(0xFF9E9E9E) to
            if (s.reason == "user" || !settings.autoReconnect || lastMac == null) "Disconnected" else "Disconnected · retrying"
        ConnState.Idle -> Color(0xFF9E9E9E) to "Not connected"
    }
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(dot))
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(text, fontWeight = FontWeight.SemiBold)
                val sub = buildList {
                    today.battery?.let { add("🔋 $it %" + if (today.charging) " ⚡" else "") }
                    when (today.worn) { true -> add("on wrist"); false -> add("off wrist"); null -> {} }
                    today.syncing?.let { add("$it…") } ?: today.lastSync?.let { add("synced ${ago(it)}") }
                }.joinToString("  ·  ")
                if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall)
            }
            when {
                ready -> TextButton(onClick = vm.health::sync, enabled = today.syncing == null) { Text("Sync") }
                state is ConnState.Connecting || state is ConnState.Setup -> {}
                lastMac != null -> FilledTonalButton(onClick = { vm.connect(lastMac!!) }) { Text("Connect") }
                else -> FilledTonalButton(onClick = { goTo(Tab.LAB) }) { Text("Set up") }
            }
        }
    }
}

fun ago(t: Instant): String {
    val s = Duration.between(t, Instant.now()).seconds
    return when {
        s < 60 -> "just now"
        s < 3600 -> "${s / 60} min ago"
        s < 86_400 -> "${s / 3600} h ago"
        else -> "${s / 86_400} d ago"
    }
}
