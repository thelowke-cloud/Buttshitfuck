package com.bandprobe.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.time.LocalDate

/**
 * Logs the band keeps that Da Halo reads but whose meaning isn't confirmed yet (2/16, 2/19,
 * 2/18, 2/13, sleep 7/x). Shown raw with the current best guess, plus a share button so the
 * numbers can be compared with what really happened (counted steps, sitting still, a night).
 */
@Composable
fun RawLogsCard(vm: ProbeViewModel) {
    val raw by vm.health.raw.collectAsState()
    val today by vm.health.today.collectAsState()
    val ctx = LocalContext.current
    val now = LocalDate.now()
    HealthCard("Band logs · decoding in progress") {
        Text(
            "Data the band records by itself. The meanings are guesses until we compare them with what you did.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((label, d) in listOf("Today" to now, "Yesterday" to now.minusDays(1), "2 days ago" to now.minusDays(2))) {
                FilterChip(selected = raw.date == d, onClick = { vm.health.showRawDay(d) }, label = { Text(label) })
            }
        }

        // 2/16: 576 slots of 2.5 min; values every 30 min. Fold to half hours so the line connects.
        Text("HRV? (2/16)", style = MaterialTheme.typography.labelLarge)
        val hrv = raw.hrv?.let { a -> IntArray(48) { b -> (0 until 12).map { a[b * 12 + it] }.firstOrNull { it > 0 } ?: 0 } }
        if (hrv != null && hrv.any { it > 0 }) {
            val v = hrv.filter { it > 0 }
            Text("${v.size} values, ${v.min()}–${v.max()}, average ${v.average().toInt()}, latest ${v.last()}  (ms if it is HRV)", style = MaterialTheme.typography.bodySmall)
            DayLineChart(hrv, "", height = 100.dp)
        } else {
            Text("No values for this day.", style = MaterialTheme.typography.bodySmall)
        }

        HorizontalDivider()
        // 2/19: one byte per minute. Bit 7 seems to mark recorded minutes; low bits vary.
        Text("Per-minute log (2/19)", style = MaterialTheme.typography.labelLarge)
        val minutes = raw.minutes
        if (minutes != null && minutes.any { it != 0 }) {
            val recorded = minutes.count { it != 0 }
            val flagged = minutes.count { it and 0x80 != 0 }
            val first = minutes.indexOfFirst { it != 0 }
            val last = minutes.indexOfLast { it != 0 }
            Text(
                "$recorded minutes recorded (%02d:%02d–%02d:%02d), $flagged with bit 7 set. Bars show the low 7 bits."
                    .format(first / 60, first % 60, last / 60, last % 60),
                style = MaterialTheme.typography.bodySmall,
            )
            DayBarStrip(IntArray(1440) { minutes[it] and 0x7F }, format = { "%d (raw 0x%02X)".format(it, it) })
        } else {
            Text("No values for this day.", style = MaterialTheme.typography.bodySmall)
        }

        HorizontalDivider()
        Text("Half-hour log (2/18)", style = MaterialTheme.typography.labelLarge)
        val half = raw.halfHours
        if (half != null && half.any { it != 0 }) {
            Text("Total ${half.sum()} (not steps: too large). Largest ${half.max()}.", style = MaterialTheme.typography.bodySmall)
            DayBarStrip(half)
        } else {
            Text("No values for this day.", style = MaterialTheme.typography.bodySmall)
        }

        HorizontalDivider()
        Text("Day summary (2/13)", style = MaterialTheme.typography.labelLarge)
        val sum = raw.summary
        if (sum != null && sum.any { it != 0 }) {
            fun u32(o: Int) = sum[o] or (sum[o + 1] shl 8) or (sum[o + 2] shl 16) or (sum[o + 3] shl 24)
            val stepsNow = if (raw.date == now) today.steps?.steps else null
            Text(
                "steps? ${u32(0)}" + (stepsNow?.let { " (counter now: $it)" } ?: "") +
                    " · active time? %.1f min".format(u32(4) / 60_000.0) +
                    " · kcal? %.1f".format(u32(12) / 1000.0),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(sum.joinToString(" ") { "%02X".format(it) }, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        } else {
            Text("No values for this day.", style = MaterialTheme.typography.bodySmall)
        }

        HorizontalDivider()
        Text("Sleep (7/4, 7/7, 7/8)", style = MaterialTheme.typography.labelLarge)
        Text(
            if (raw.sleep.isEmpty()) "Nothing recorded yet: the band answers all zeros. Wear it tonight."
            else "${raw.sleep.size} non-empty sleep replies saved, latest ${raw.sleep.last().substringBefore(' ')}. Share them so we can decode the format.",
            style = MaterialTheme.typography.bodySmall,
        )
        raw.features?.let {
            Text("Feature list? (2/29): $it", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        }

        OutlinedButton(onClick = {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, "Band Probe raw logs ${raw.date}")
                .putExtra(Intent.EXTRA_TEXT, vm.health.rawDayText(raw.date))
            ctx.startActivity(Intent.createChooser(send, "Share raw logs"))
        }) { Text("Share raw logs") }
    }
}
