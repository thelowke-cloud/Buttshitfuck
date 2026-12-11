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
    }

    init {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            Channel.entries.forEach { nm.createNotificationChannel(NotificationChannel(it.id, it.title, it.importance)) }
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

    companion object {
        const val ID_GOAL = 1
        const val ID_BATTERY = 2
        const val ID_WEAR = 3
        const val ID_LINK = 4
        const val ID_MEASURE = 5
        const val ID_HR_HIGH = 6
        const val ID_MOVE = 7
    }
}
