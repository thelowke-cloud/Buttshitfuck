package com.bandprobe.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.bandprobe.R
import com.bandprobe.band.MoyoungClient.ConnState
import com.bandprobe.health.SleepEstimator
import com.bandprobe.health.SleepScorer
import com.bandprobe.band.SleepStage
import com.bandprobe.health.latestNightDate
import com.bandprobe.ui.MainActivity
import java.time.LocalDateTime
import java.time.LocalTime

/** Home-screen widget: today's steps against the goal, heart rate and the band's battery. */
class TodayWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = Widgets.updateToday(context)
}

/** Home-screen widget: last night's time asleep, score, times and stages. */
class SleepWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = Widgets.updateSleep(context)
}

/** Draws both widgets from what the app already knows; nothing is read from the band for them. */
object Widgets {
    private fun ids(ctx: Context, cls: Class<*>): IntArray =
        AppWidgetManager.getInstance(ctx).getAppWidgetIds(ComponentName(ctx, cls))

    private fun open(ctx: Context, tab: String): PendingIntent = PendingIntent.getActivity(
        ctx, tab.hashCode(),
        Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_TAB, tab).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun updateToday(ctx: Context, hub: BandHub = ctx.hub) {
        val ids = ids(ctx, TodayWidget::class.java)
        if (ids.isEmpty()) return
        val t = hub.health.today.value
        val goal = hub.health.settings.value.stepGoal
        val connected = hub.client.state.value == ConnState.Ready
        val v = RemoteViews(ctx.packageName, R.layout.widget_today)
        val steps = t.steps?.steps
        v.setTextViewText(R.id.w_steps, steps?.let { "%,d".format(it).replace(',', ' ') } ?: "–")
        v.setTextViewText(R.id.w_goal, "/ ${"%,d".format(goal).replace(',', ' ')} steps")
        v.setProgressBar(R.id.w_progress, 100, ((steps ?: 0) * 100 / goal.coerceAtLeast(1)).coerceIn(0, 100), false)
        v.setTextViewText(R.id.w_status, buildString {
            t.battery?.let { append("🔋 $it %"); if (t.charging) append(" ⚡") }
            if (!connected) append(if (isEmpty()) "not connected" else " · offline")
        })
        val live = t.liveBpm?.takeIf { System.currentTimeMillis() - t.liveAt < 10 * 60_000L }
        val now = LocalTime.now()
        val lastHr = t.hr?.let { hr -> (now.hour * 12 + now.minute / 5 downTo 0).firstOrNull { it < hr.size && hr[it] > 0 }?.let { hr[it] } }
        v.setTextViewText(R.id.w_detail, buildList {
            (live ?: lastHr)?.let { add("❤️ $it bpm") }
            t.steps?.let { s ->
                add("%.1f km".format(s.distanceMeters / 1000.0))
                add("${s.calories} kcal")
            }
        }.joinToString("  ·  ").ifEmpty { "Open Band Probe to connect" })
        v.setOnClickPendingIntent(R.id.widget_root, open(ctx, "TODAY"))
        AppWidgetManager.getInstance(ctx).updateAppWidget(ids, v)
    }

    fun updateSleep(ctx: Context, hub: BandHub = ctx.hub) {
        val ids = ids(ctx, SleepWidget::class.java)
        if (ids.isEmpty()) return
        val health = hub.health
        val now = LocalDateTime.now()
        // Before 20:00 the latest night is the one that ended this morning; later on, keep
        // showing it until tonight's sleep has started.
        var date = latestNightDate(now)
        var night = health.night(date)
        var est = SleepEstimator.estimate(night, now)
        if (est == null || est.ongoing) {
            date = date.minusDays(1)
            night = health.night(date)
            est = SleepEstimator.estimate(night, now)?.takeIf { !it.ongoing }
        }
        val v = RemoteViews(ctx.packageName, R.layout.widget_sleep)
        v.setTextViewText(R.id.w_night, date.format(java.time.format.DateTimeFormatter.ofPattern("EEE d")))
        if (est == null) {
            v.setTextViewText(R.id.w_asleep, "–")
            v.setTextViewText(R.id.w_score, "")
            v.setTextViewText(R.id.w_times, "No sleep recorded yet")
            v.setTextViewText(R.id.w_stages, "")
        } else {
            v.setTextViewText(R.id.w_asleep, "%d h %02d".format(est.asleepMin / 60, est.asleepMin % 60))
            v.setTextViewText(R.id.w_score, SleepScorer.score(night, est)?.let { "${it.score} ${it.label}" } ?: "")
            val hm = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
            val fell = night.timeAt(est.onset + (est.latencyMin ?: 0)).format(hm)
            v.setTextViewText(R.id.w_times, "$fell → ${night.timeAt(est.wake).format(hm)} · ${est.efficiency} % efficient")
            v.setTextViewText(R.id.w_stages, if (est.hasStages) {
                val m = est.stageMinutes()
                fun f(x: Int?) = "%d h %02d".format((x ?: 0) / 60, (x ?: 0) % 60)
                "Deep ${f(m[SleepStage.DEEP])} · REM ${f(m[SleepStage.REM])} · Light ${f(m[SleepStage.LIGHT])}"
            } else {
                "Lowest heart rate ${est.lowestHr ?: "–"}"
            })
        }
        v.setOnClickPendingIntent(R.id.widget_root, open(ctx, "SLEEP"))
        AppWidgetManager.getInstance(ctx).updateAppWidget(ids, v)
    }
}
