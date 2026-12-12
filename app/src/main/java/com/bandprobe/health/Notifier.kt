package com.bandprobe.health

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.bandprobe.R
import com.bandprobe.ui.MainActivity

/**
 * Local notifications only (nothing leaves the phone). They fire while the app process is alive,
 * which the background service ([com.bandprobe.app.BandService]) keeps it.
 */
class Notifier(context: Context) {
    private val ctx = context.applicationContext

    enum class Channel(val id: String, val title: String, val importance: Int) {
        GOALS("goals", "Goals", NotificationManager.IMPORTANCE_DEFAULT),
        BAND("band", "Band status", NotificationManager.IMPORTANCE_DEFAULT),
        MEASURE("measure", "Measurements", NotificationManager.IMPORTANCE_LOW),
        SERVICE("service", "Band connection (always on)", NotificationManager.IMPORTANCE_LOW),
        WAKE("wake", "Wake-up running", NotificationManager.IMPORTANCE_LOW),
        /** Rings on the phone when the band isn't connected at alarm time. */
        ALARM("alarm", "Smart alarm (phone fallback)", NotificationManager.IMPORTANCE_HIGH),
    }

    init {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            Channel.entries.forEach { c ->
                val ch = NotificationChannel(c.id, c.title, c.importance)
                if (c == Channel.ALARM) {
                    ch.setSound(
                        android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_ALARM),
                        android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ALARM).build(),
                    )
                    ch.enableVibration(true)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    fun allowed(): Boolean = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun post(id: Int, channel: Channel, title: String, text: String) {
        if (!allowed()) return
        val open = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(ctx, channel.id)
            .setSmallIcon(R.drawable.ic_stat_band)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(ctx).notify(id, n)
        } catch (_: SecurityException) {
            // Permission revoked between the check and the call.
        }
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        ctx, 0,
        Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun stopWake(): PendingIntent = PendingIntent.getBroadcast(
        ctx, 3,
        Intent(ctx, com.bandprobe.app.SmartAlarmReceiver::class.java).setAction(com.bandprobe.app.SmartAlarmScheduler.ACTION_STOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun notify(id: Int, n: android.app.Notification) {
        if (!allowed()) return
        try {
            NotificationManagerCompat.from(ctx).notify(id, n)
        } catch (_: SecurityException) {
        }
    }

    /** Silent, while the band buzzes: has a Stop button. */
    fun postWake(reason: String) = notify(
        ID_WAKE,
        NotificationCompat.Builder(ctx, Channel.WAKE.id)
            .setSmallIcon(R.drawable.ic_stat_band)
            .setContentTitle("Good morning ☀️")
            .setContentText("$reason. Walk 20 steps or tap Stop.")
            .setContentIntent(openApp())
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, "Stop", stopWake())
            .build(),
    )

    /** The band isn't connected at alarm time: ring on the phone instead. */
    fun postAlarmFallback(time: String) = notify(
        ID_ALARM,
        NotificationCompat.Builder(ctx, Channel.ALARM.id)
            .setSmallIcon(R.drawable.ic_stat_band)
            .setContentTitle("Alarm $time")
            .setContentText("The band wasn't connected, so the phone is ringing instead.")
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setContentIntent(openApp())
            .setAutoCancel(true)
            .build()
            .also { it.flags = it.flags or android.app.Notification.FLAG_INSISTENT },
    )

    fun cancel(id: Int) = NotificationManagerCompat.from(ctx).cancel(id)

    companion object {
        const val ID_GOAL = 1
        const val ID_BATTERY = 2
        const val ID_WEAR = 3
        const val ID_LINK = 4
        const val ID_MEASURE = 5
        const val ID_HR_HIGH = 6
        const val ID_MOVE = 7
        const val ID_WAKE = 8
        const val ID_ALARM = 9
    }
}
