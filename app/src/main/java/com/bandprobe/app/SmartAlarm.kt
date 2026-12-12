package com.bandprobe.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import com.bandprobe.health.SmartAlarm
import com.bandprobe.health.SmartAlarmConfig
import com.bandprobe.ui.MainActivity
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Wakes the phone at the start of the smart alarm's window with an alarm-clock alarm (exact,
 * allowed in Doze; Android shows it as the next alarm). The receiver then keeps the CPU awake
 * for the window and lets the health side watch the band's minute log.
 */
object SmartAlarmScheduler {
    const val ACTION_WINDOW = "com.bandprobe.SMART_WINDOW"
    const val ACTION_STOP = "com.bandprobe.STOP_WAKE"
    private const val EXTRA_TARGET = "target"

    /** Schedules the next window after [after] (default now), or cancels it when the alarm is off. */
    fun schedule(ctx: Context, c: SmartAlarmConfig, after: LocalDateTime = LocalDateTime.now()) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val now = LocalDateTime.now()
        val target = SmartAlarm.nextTarget(maxOf(after, now), c)
        val pi = PendingIntent.getBroadcast(
            ctx, 10,
            Intent(ctx, SmartAlarmReceiver::class.java).setAction(ACTION_WINDOW).putExtra(EXTRA_TARGET, target?.toString()),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        am.cancel(pi)
        if (target == null) return
        // Turned on inside the window (e.g. at 06:45 for 07:00): start watching right away.
        val start = maxOf(SmartAlarm.windowStart(target, c), now.plusSeconds(5))
        val at = start.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val show = PendingIntent.getActivity(ctx, 11, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
            am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
        ctx.hub.log.info("smart alarm: window $start until $target")
    }

    fun targetOf(i: Intent): LocalDateTime? = i.getStringExtra(EXTRA_TARGET)?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() }
}

class SmartAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val hub = context.hub
        when (intent.action) {
            SmartAlarmScheduler.ACTION_STOP -> hub.health.stopWake()
            SmartAlarmScheduler.ACTION_WINDOW -> {
                val target = SmartAlarmScheduler.targetOf(intent) ?: return
                val c = hub.health.smartAlarm.value
                if (!c.enabled) return
                val pm = context.getSystemService(PowerManager::class.java)
                val holdMs = java.time.Duration.between(LocalDateTime.now(), target).toMillis().coerceAtLeast(0) + SmartAlarm.MAX_WAKE_MS + 5 * 60_000L
                val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BandProbe:smartAlarm").apply { acquire(holdMs) }
                hub.startService()
                hub.autoConnect()
                hub.health.runSmartWindow(target) {
                    if (wl.isHeld) wl.release()
                    SmartAlarmScheduler.schedule(context, hub.health.smartAlarm.value, after = target)
                }
            }
        }
    }
}
