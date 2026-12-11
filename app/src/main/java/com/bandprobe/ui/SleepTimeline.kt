package com.bandprobe.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.bandprobe.band.MoyoungSleep
import com.bandprobe.band.SleepSession
import com.bandprobe.band.SleepStage
import java.time.Duration

private fun stageColor(s: SleepStage) = when (s) {
    SleepStage.DEEP -> Color(0xFF1A237E)
    SleepStage.LIGHT -> Color(0xFF64B5F6)
    SleepStage.REM -> Color(0xFF8E24AA)
    SleepStage.AWAKE -> Color(0xFFFFA726)
    SleepStage.UNKNOWN -> Color.Gray
}

/** Stage blocks of one session, laid out on a bar from start to end, deep stages lowest. */
@Composable
fun SleepTimeline(session: SleepSession) {
    val total = Duration.between(session.start, session.end).seconds.coerceAtLeast(1).toFloat()
    Column {
        Canvas(Modifier.fillMaxWidth().height(56.dp)) {
            session.blocks.forEach { b ->
                val x0 = Duration.between(session.start, b.start).seconds / total * size.width
                val w = b.duration.seconds / total * size.width
                val level = when (b.stage) {
                    SleepStage.AWAKE -> 0
                    SleepStage.REM -> 1
                    SleepStage.LIGHT -> 2
                    SleepStage.DEEP -> 3
                    SleepStage.UNKNOWN -> 2
                }
                val rowH = size.height / 4
                drawRect(stageColor(b.stage), topLeft = Offset(x0, level * rowH), size = Size(w.coerceAtLeast(1f), rowH))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(session.start.toLocalTime().toString(), style = MaterialTheme.typography.bodySmall)
            Text(
                "asleep ${MoyoungSleep.formatDuration(session.totalSleep)}" + if (session.openEnded) " (end unknown)" else "",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(session.end.toLocalTime().toString(), style = MaterialTheme.typography.bodySmall)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            listOf(SleepStage.AWAKE, SleepStage.REM, SleepStage.LIGHT, SleepStage.DEEP).forEach { s ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).background(stageColor(s)))
                    Text(" ${s.label} ${session.stageTotals()[s]?.let(MoyoungSleep::formatDuration) ?: "0h 00m"}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
