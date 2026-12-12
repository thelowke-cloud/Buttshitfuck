package com.bandprobe.app

import android.app.AlertDialog
import android.app.Dialog
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Quick Settings tile for the session timer (e.g. before a game on the PC): tap for a length,
 * or "+15 min" / "Stop" while it runs. The tile is lit while a timer runs and shows when it ends.
 */
class TimerTile : TileService() {
    private var watch: Job? = null

    override fun onStartListening() {
        watch?.cancel()
        watch = hub.scope.launch { hub.health.timer.collect { render(it) } }
    }

    override fun onStopListening() {
        watch?.cancel()
        watch = null
    }

    override fun onClick() {
        val show = { showDialog(dialog()) }
        if (isLocked) unlockAndRun(show) else show()
    }

    private fun dialog(): Dialog {
        val h = hub.health
        val b = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        val status = h.timer.value
        if (status != null) {
            b.setTitle("Timer · $status")
                .setItems(arrayOf("+15 min", "Stop")) { _, i -> if (i == 0) h.extendTimer(15) else h.stopTimer() }
        } else {
            val lengths = h.timerLengths
            b.setTitle("Buzz me after")
                .setItems(lengths.map { if (it < 60 || it % 60 != 0) "$it min" else "${it / 60} h" }.toTypedArray()) { _, i ->
                    hub.autoConnect()
                    h.startTimer(lengths[i])
                }
        }
        return b.setNegativeButton("Cancel", null).create()
    }

    private fun render(status: String?) {
        val t = qsTile ?: return
        t.state = if (status != null) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = "Timer"
        if (Build.VERSION.SDK_INT >= 29) t.subtitle = status?.substringAfter("· ") ?: "Off"
        t.updateTile()
    }
}
