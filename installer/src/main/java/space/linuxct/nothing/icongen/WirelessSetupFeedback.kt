package space.linuxct.nothing.icongen

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

internal object WirelessSetupFeedback {
    const val authorized = "Paired with this phone. Return to IconGen Installer to review installation and access. Keep Wireless debugging on."
    const val RESULT_ID = 1026

    @Suppress("UNUSED_PARAMETER")
    fun post(context: Context, title: String, message: String, success: Boolean, pairOnly: Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        val open = PendingIntent.getActivity(context, 0, Intent(context, InstallerActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(context, WirelessSetupService.CHANNEL)
            .setSmallIcon(if (success) R.drawable.ic_notification_success else R.drawable.ic_notification_error)
            .setContentTitle(title).setContentText(message).setStyle(Notification.BigTextStyle().bigText(message))
            .setVisibility(Notification.VISIBILITY_SECRET).setContentIntent(open).setAutoCancel(true)
            .setTimeoutAfter(180_000).build()
        manager.notify(RESULT_ID, notification)
    }
}
