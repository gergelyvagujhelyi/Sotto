package com.sotto.app.ui.components

import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * Whether Android lets an incoming call fill the screen of a locked phone. Android 14 and later
 * can ask the user first ("full-screen notifications"); without it a call is only a notification.
 */
object FullScreenCalls {
    fun allowed(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            context.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() != false

    /** Android's page for it, or the app's notification settings where there's none. */
    fun openSettings(context: Context) {
        val notifications = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        val page = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:${context.packageName}"))
        } else {
            notifications
        }
        try {
            context.startActivity(page)
        } catch (_: ActivityNotFoundException) {
            runCatching { context.startActivity(notifications) }
        }
    }
}
