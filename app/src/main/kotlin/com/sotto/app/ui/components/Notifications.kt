package com.sotto.app.ui.components

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import com.sotto.app.call.CallNotifier
import com.sotto.app.connection.NotificationsOff
import com.sotto.app.notification.SoundChannelIds

/** Which of Sotto's notifications Android doesn't show: without them messages come without a sign, and a call rings with nothing on the screen. */
object Notifications {
    fun off(context: Context): Set<NotificationsOff> = notificationsOff(
        allowed = NotificationManagerCompat.from(context).areNotificationsEnabled(),
        importance = context.getSystemService(NotificationManager::class.java)?.notificationChannels.orEmpty()
            .associate { it.id to it.importance },
    )

    /**
     * Android's page with the switch: of the app, or of the one kind that is [off]. Its own
     * question isn't asked: after two refusals it no longer shows.
     */
    fun openSettings(context: Context, off: NotificationsOff) {
        val app = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        val kind = when (off) {
            NotificationsOff.ALL -> null
            NotificationsOff.CALLS -> CallNotifier.CHANNEL_INCOMING
            NotificationsOff.MESSAGES -> SoundChannelIds.MESSAGES.current(
                context.getSystemService(NotificationManager::class.java)?.notificationChannels.orEmpty().map { it.id },
            )
        }
        val page = if (kind == null) app else {
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, kind)
        }
        runCatching { context.startActivity(page) }.onFailure { runCatching { context.startActivity(app) } }
    }
}

/**
 * What is off, from whether Android [allowed] the app's notifications and the [importance] of each
 * of its channels. Only the kinds that matter most: turning off another (groups, updates) is
 * likely on purpose. With all of them off, that alone.
 */
internal fun notificationsOff(allowed: Boolean, importance: Map<String, Int>): Set<NotificationsOff> {
    if (!allowed) return setOf(NotificationsOff.ALL)
    fun isOff(channel: String) = importance[channel] == NotificationManager.IMPORTANCE_NONE
    return buildSet {
        if (isOff(CallNotifier.CHANNEL_INCOMING)) add(NotificationsOff.CALLS)
        if (isOff(SoundChannelIds.MESSAGES.current(importance.keys))) add(NotificationsOff.MESSAGES)
    }
}
