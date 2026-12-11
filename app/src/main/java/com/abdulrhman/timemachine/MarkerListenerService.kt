package com.abdulrhman.timemachine

import android.app.Notification
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.abdulrhman.timemachine.storage.Marker
import com.abdulrhman.timemachine.storage.MarkerStore
import com.abdulrhman.timemachine.storage.MarkerType

/**
 * Notification markers (0.1.3).
 *
 * When a notification arrives while recording is on, a marker is
 * placed on the timeline with the app name and the notification title
 * — so Abdulrhman can jump straight to "the moment WhatsApp pinged".
 *
 * This needs the user to grant *notification access* in Settings
 * (SetupActivity step 4 explains why and opens the screen). Without
 * that grant the system never starts this service and no notification
 * markers are made — everything else keeps working.
 *
 * Only notifications that arrive while RecordingService.isRecording
 * get markers: a marker for a moment with no video behind it would
 * be useless. Own-package notifications are ignored, as are ongoing
 * (persistent) notifications such as the recording notification itself.
 * Titles are stored locally only and never leave the device.
 */
class MarkerListenerService : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn ?: return
        if (n.packageName == packageName) return
        if (!RecordingService.isRecording) return
        if (n.isOngoing) return

        val extras = n.notification.extras
        val title = extras.getString(Notification.EXTRA_TITLE) ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        if (title.isBlank() && text.isBlank()) return

        val appName = runCatching {
            packageManager.getApplicationInfo(n.packageName, 0)
                .let { packageManager.getApplicationLabel(it).toString() }
        }.getOrDefault(n.packageName)

        MarkerStore.add(
            this,
            Marker(
                id = "m_${System.currentTimeMillis()}_${n.id}",
                timeMillis = System.currentTimeMillis(),
                type = MarkerType.NOTIFICATION,
                appPackage = n.packageName,
                appName = appName,
                title = title.take(120),
                detail = text.take(120),
            ),
        )
    }

    /** Whether the user has granted this app notification access. */
    companion object {
        fun isEnabled(context: android.content.Context): Boolean {
            val flat = android.provider.Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners",
            ) ?: return false
            val me = android.content.ComponentName(
                context, MarkerListenerService::class.java,
            ).flattenToString()
            return flat.split(":").any { it == me }
        }
    }
}
