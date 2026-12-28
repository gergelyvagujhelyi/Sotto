package com.sotto.app.ui.components

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat

/** Whether Android shows Sotto's notifications: without them messages come without a sign, and a call rings with nothing on the screen. */
object Notifications {
    fun allowed(context: Context): Boolean = NotificationManagerCompat.from(context).areNotificationsEnabled()

    /** Android's page with the switch. Its own question isn't asked: after two refusals it no longer shows. */
    fun openSettings(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
            )
        }
    }
}
