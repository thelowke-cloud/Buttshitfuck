package com.bandprobe.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.bandprobe.health.StreamLinkProtocol

/** The link to the stream widget on the PC: address, pairing token, status and what it asked for. */
@Composable
fun StreamLinkCard(vm: ProbeViewModel) {
    val link = vm.hub.link
    val on by link.enabled.collectAsState()
    val address by link.address.collectAsState()
    val token by link.token.collectAsState()
    val status by link.status.collectAsState()
    val recent by link.recent.collectAsState()
    val reasons by vm.health.liveReasons.collectAsState()
    val bpm by vm.health.liveSeries.collectAsState()
    var text by remember(address) { mutableStateOf(address) }
    var expanded by remember { mutableStateOf(false) }
    HealthCard("Stream PC link", trailing = { Switch(checked = on, onCheckedChange = link::setEnabled) }) {
        Text(status, style = MaterialTheme.typography.bodyMedium)
        if (reasons.isNotEmpty()) {
            Text(
                "❤️ ${bpm.lastOrNull() ?: "–"} bpm · live: " + reasons.joinToString(", ") { it.label.lowercase() },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        if (on) Toggle("Live heart rate for stream now", com.bandprobe.health.HealthController.LiveReason.MANUAL in reasons) { v ->
            vm.health.setLiveReason(com.bandprobe.health.HealthController.LiveReason.MANUAL, v)
        }
        if (!on && !expanded) {
            Text(
                "Your heart rate live on stream, and your stream widget can buzz the band (match found, agent select, BRB over).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (on || expanded) {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(48) },
                label = { Text("PC address on your Wi-Fi") },
                placeholder = { Text("10.0.0.5:7777") },
                singleLine = true,
                isError = text.isNotBlank() && StreamLinkProtocol.parseTarget(text) == null,
                supportingText = { if (text.isNotBlank() && StreamLinkProtocol.parseTarget(text) == null) Text("Home-network IP and port only, e.g. 10.0.0.5:7777") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            if (text.trim() != address) OutlinedButton(onClick = { link.setAddress(text) }) { Text("Save address") }
            Text("Pairing token (type it into the widget's settings)", style = MaterialTheme.typography.labelLarge)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SelectionContainer(Modifier.weight(1f)) { Text(token, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium) }
                TextButton(onClick = link::newToken) { Text("New token") }
            }
            if (recent.isNotEmpty()) {
                Text("Recent", style = MaterialTheme.typography.labelLarge)
                recent.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            Text(
                "Only talks to this one address on your home network, never the internet. Keep \"Don't let Android pause the app\" on " +
                    "(Goals & notifications) so it stays linked with the screen off.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            TextButton(onClick = { expanded = true }) { Text("Set up") }
        }
    }
}
