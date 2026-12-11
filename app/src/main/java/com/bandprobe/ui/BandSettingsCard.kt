package com.bandprobe.ui

import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.bandprobe.band.CrpProtocol
import com.bandprobe.band.MoyoungClient.ConnState

/**
 * Settings the band runs by itself, so they work with the phone away: sedentary reminder (1/4),
 * high heart-rate alert (1/5) and how often it measures HRV (1/7). Same commands as Da Halo;
 * read back from the band after every change.
 */
@Composable
fun BandSettingsCard(vm: ProbeViewModel) {
    val bs by vm.health.bandSettings.collectAsState()
    val state by vm.client.state.collectAsState()
    if (state != ConnState.Ready && bs.sedentary == null) return
    HealthCard("On the band itself") {
        Text(
            "These run on the band, even with your phone away. Same settings as in Da Halo.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        val sed = bs.sedentary
        if (sed != null) {
            Toggle("Sedentary reminder", sed.on) { vm.health.setSedentary(sed.copy(on = it)) }
            Text(
                "Buzzes when you sat for ${sed.intervalMin} min (under ${sed.steps} steps, as Da Halo sets it), between %02d:00 and %02d:00."
                    .format(sed.startHour, sed.endHour),
                style = MaterialTheme.typography.bodySmall,
            )
            if (sed.on) {
                Choice("From", listOf(7, 8, 9, 10), sed.startHour, { "%02d:00".format(it) }) { vm.health.setSedentary(sed.copy(startHour = it)) }
                Choice("Until", listOf(18, 20, 21, 22), sed.endHour, { "%02d:00".format(it) }) { vm.health.setSedentary(sed.copy(endHour = it)) }
            }
        }

        val hr = bs.hrAlert
        if (hr != null) {
            HorizontalDivider()
            Toggle("High heart-rate alert", hr.on) { vm.health.setHrAlert(hr.copy(on = it)) }
            if (hr.on) {
                Choice("Buzz above", listOf(120, 140, 160, 180).let { if (hr.bpm in it) it else (it + hr.bpm).sorted() }, hr.bpm, { "$it bpm" }) {
                    vm.health.setHrAlert(hr.copy(bpm = it))
                }
            } else {
                Text("Level: ${hr.bpm} bpm", style = MaterialTheme.typography.bodySmall)
            }
        }

        val hrv = bs.hrvInterval
        if (hrv != null) {
            HorizontalDivider()
            val opts = CrpProtocol.HRV_INTERVALS.keys.sorted().let { if (hrv in it) it else it + hrv }
            Choice("Measure HRV automatically", opts, hrv, { CrpProtocol.HRV_INTERVALS[it] ?: "code $it" }) { vm.health.setHrvInterval(it) }
            Text("More often gives a fuller HRV log but uses more band battery.", style = MaterialTheme.typography.bodySmall)
        }

        if (sed == null && hr == null && hrv == null) Text("Sync to read the band's settings.", style = MaterialTheme.typography.bodySmall)
        bs.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}
