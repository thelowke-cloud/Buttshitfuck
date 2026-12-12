package com.bandprobe.app

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.bandprobe.R
import com.bandprobe.band.MoyoungClient.ConnState
import com.bandprobe.health.Notifier
import com.bandprobe.health.Today
import com.bandprobe.ui.MainActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Foreground service (type connectedDevice) that keeps the app process, and so [BandHub]'s
 * Bluetooth link, alive when no screen is open. It does no work of its own: the hub's health
 * side keeps tracking steps, syncing, reminding and notifying. Its notification shows the
 * band's state and has Find and Disconnect buttons.
 */
class BandService : Service() {

    private var watch: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        Notifier(this) // makes sure the channels exist
        startInForeground(render(hub.client.state.value, hub.health.today.value))
        watch = hub.scope.launch {
            combine(hub.client.state, hub.health.today) { st, t -> st to t }
                .conflate()
                .collect { (st, t) ->
                    val n = render(st, t)
                    try {
                        NotificationManagerCompat.from(this@BandService).notify(NOTIFICATION_ID, n)
                    } catch (_: SecurityException) {
                        // No notification permission: the service still runs, the notification is hidden.
                    }
                    delay(3_000) // steps arrive every second while walking; don't redraw that often
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                hub.disconnect() // also stops this service
                return START_NOT_STICKY
            }
            ACTION_FIND -> hub.health.findBand()
            else -> hub.autoConnect() // first start, or restarted by Android after being killed
        }
        return START_STICKY
    }

    override fun onDestroy() {
        watch?.cancel()
        running = false
        super.onDestroy()
    }

    private fun startInForeground(n: Notification) {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, n, type)
        } catch (e: Exception) {
            // Android 14+ refuses connectedDevice without Bluetooth permission.
            hub.log.warn("foreground start refused: ${e.message}")
            stopSelf()
        }
    }

    private fun render(st: ConnState, t: Today): Notification {
        val title = when (st) {
            ConnState.Ready -> "Band connected"
            is ConnState.Connecting, is ConnState.Setup -> "Connecting to band…"
            else -> if (hub.health.settings.value.autoReconnect) "Band out of reach · retrying" else "Band disconnected"
        }
        val text = buildList {
            t.battery?.let { add("🔋 $it %" + if (t.charging) " ⚡" else "") }
            t.steps?.let { add("👣 ${it.steps}") }
            t.liveBpm?.takeIf { System.currentTimeMillis() - t.liveAt < 60_000 }?.let { add("❤️ $it") }
            if (t.worn == false) add("off wrist")
        }.joinToString("  ·  ").ifEmpty { "Keeping the band connected for steps, reminders and alerts" }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = NotificationCompat.Builder(this, Notifier.Channel.SERVICE.id)
            .setSmallIcon(R.drawable.ic_stat_band)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (st == ConnState.Ready) b.addAction(0, "Find band", action(ACTION_FIND, 1))
        b.addAction(0, "Disconnect", action(ACTION_DISCONNECT, 2))
        return b.build()
    }

    private fun action(name: String, code: Int): PendingIntent =
        PendingIntent.getService(
            this, code, Intent(this, BandService::class.java).setAction(name),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    companion object {
        @Volatile var running = false
            private set
        const val NOTIFICATION_ID = 100
        private const val ACTION_DISCONNECT = "com.bandprobe.DISCONNECT"
        private const val ACTION_FIND = "com.bandprobe.FIND"
    }
}

/** Starts the service after a reboot (or app update) if the user wants it. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val hub = context.hub
        val s = hub.health.settings.value
        if (s.background && s.startOnBoot) hub.startService()
        SmartAlarmScheduler.schedule(context, hub.health.smartAlarm.value)
    }
}
