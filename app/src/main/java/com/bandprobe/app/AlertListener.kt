package com.bandprobe.app

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.bandprobe.health.AppAlerts

/**
 * Sees the phone's notifications once the user grants "Notification access" to Band Probe.
 * It only looks at the app, channel, category and flags, never the text, and passes that to
 * the health side, which decides whether to buzz the band.
 */
class AlertListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        hub.health.onAppNotification(sbn.key, posted(sbn))
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        hub.health.onAppNotificationRemoved(sbn.key)
    }

    private fun posted(sbn: StatusBarNotification): AppAlerts.Posted {
        val n = sbn.notification
        val ranking = Ranking()
        val passesDnd = runCatching { currentRanking?.getRanking(sbn.key, ranking) != true || ranking.matchesInterruptionFilter() }.getOrDefault(true)
        return AppAlerts.Posted(
            pkg = sbn.packageName,
            channelId = n.channelId,
            category = n.category,
            hasMessagingStyle = n.extras?.getString(Notification.EXTRA_TEMPLATE)?.endsWith("MessagingStyle") == true,
            groupSummary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0,
            ongoing = n.flags and Notification.FLAG_ONGOING_EVENT != 0,
            passesDnd = passesDnd,
            callType = n.extras?.getInt("android.callType", 0) ?: 0,
            fullScreen = n.fullScreenIntent != null,
        )
    }
}
