package com.bandprobe.app

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.bandprobe.health.AppAlerts

/**
 * Sees the phone's notifications once the user grants "Notification access" to Band Probe.
 * Only Instagram's are looked at, and only their channel, category and flags, never the text.
 */
class AlertListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName != AppAlerts.INSTAGRAM) return
        val n = sbn.notification
        val posted = AppAlerts.Posted(
            pkg = sbn.packageName,
            channelId = n.channelId,
            category = n.category,
            hasMessagingStyle = n.extras?.getString(Notification.EXTRA_TEMPLATE)?.endsWith("MessagingStyle") == true,
            groupSummary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0,
            ongoing = n.flags and Notification.FLAG_ONGOING_EVENT != 0,
        )
        applicationContext.hub.health.onAppNotification(posted)
    }
}
