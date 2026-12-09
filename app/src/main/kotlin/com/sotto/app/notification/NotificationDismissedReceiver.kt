package com.sotto.app.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** A chat or missed-call notification was swiped away: see [ChatNotificationManager.dismissed]. */
@AndroidEntryPoint
class NotificationDismissedReceiver : BroadcastReceiver() {

    @Inject lateinit var notifications: ChatNotificationManager

    override fun onReceive(context: Context, intent: Intent) {
        if (!intent.hasExtra(EXTRA_ID) || !intent.hasExtra(EXTRA_POSTED_AT)) return
        notifications.dismissed(intent.getIntExtra(EXTRA_ID, 0), intent.getLongExtra(EXTRA_POSTED_AT, 0))
    }

    companion object {
        const val EXTRA_ID = "com.sotto.app.NOTIFICATION_ID"
        const val EXTRA_POSTED_AT = "com.sotto.app.POSTED_AT"
    }
}
