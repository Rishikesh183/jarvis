package com.jarvis.mobile

import android.app.Notification
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/** One notification, flattened to the parts worth saying out loud. */
data class NotificationItem(
    val appLabel: String,
    val packageName: String,
    val title: String,
    val body: String,
    val postedAt: Long,
)

// Reading notifications needs its own Android permission ("Notification
// access"), separate from accessibility and granted on a different Settings
// screen — there is no way to read the shade without it.
//
// Scraping the pulled-down shade through the accessibility tree was the
// alternative and it's strictly worse: it only sees what's currently
// rendered, needs the panel visibly open, and loses the app/title/body
// split. This service gets the real objects.
class JarvisNotificationListener : NotificationListenerService() {

    companion object {
        private const val TAG = "JarvisNotifications"
        var instance: JarvisNotificationListener? = null
            private set

        /** Whether the user has granted notification access. Checked before
         * ever promising to read anything, so we can say what's missing
         * instead of silently returning nothing. */
        fun isEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(
                context.contentResolver, "enabled_notification_listeners"
            ).orEmpty()
            return context.packageName in flat
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        Log.d(TAG, "notification listener connected")
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        super.onListenerDisconnected()
    }

    /** Everything currently sitting in the shade, newest first. "Unread"
     * in the user's sense — a notification they've opened or swiped away
     * is no longer active, so it's correctly absent. */
    fun unread(context: Context, packageFilter: String? = null): List<NotificationItem> {
        // Nullable and throwing: activeNotifications raises if the listener
        // isn't bound yet, and returns null on some builds even when it is.
        val active: Array<StatusBarNotification> = runCatching { activeNotifications }
            .onFailure { Log.e(TAG, "couldn't read active notifications", it) }
            .getOrNull()
            ?: return emptyList()

        return active
            .filter { packageFilter == null || it.packageName == packageFilter }
            // Our own "listening for wake word" notification is not news.
            .filter { it.packageName != context.packageName }
            // Group summaries duplicate the individual ones underneath.
            .filter { (it.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0 }
            .mapNotNull { sbn -> toItem(context, sbn) }
            .filter { it.title.isNotBlank() || it.body.isNotBlank() }
            .sortedByDescending { it.postedAt }
    }

    private fun toItem(context: Context, sbn: StatusBarNotification): NotificationItem? {
        val extras = sbn.notification.extras ?: return null
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val body = (extras.getCharSequence(Notification.EXTRA_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT))?.toString().orEmpty()
        return NotificationItem(
            appLabel = appLabel(context, sbn.packageName),
            packageName = sbn.packageName,
            title = title.trim(),
            body = body.trim(),
            postedAt = sbn.postTime,
        )
    }

    private fun appLabel(context: Context, packageName: String): String = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, PackageManager.GET_META_DATA)).toString()
    }.getOrDefault(packageName.substringAfterLast('.'))
}
