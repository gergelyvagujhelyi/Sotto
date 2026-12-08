package com.sotto.app.notification

import com.sotto.app.domain.repository.PushTokenRepository
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import android.annotation.SuppressLint
import android.util.Log
import dagger.hilt.android.AndroidEntryPoint
import com.sotto.app.worker.PushSyncWorker
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import javax.inject.Inject

// Pushes address this installation's Firebase installation ID (onRegistered), not an FCM
// token, so there's no onNewToken to implement (MissingFirebaseInstanceTokenRefresh).
@SuppressLint("MissingFirebaseInstanceTokenRefresh")
@AndroidEntryPoint
class FcmService : FirebaseMessagingService() {

    @Inject lateinit var pushTokenRepository: PushTokenRepository
    @Inject lateinit var relayConnectionPolicy: com.sotto.app.connection.RelayConnectionPolicy
    @Inject lateinit var deliveryLog: com.sotto.app.connection.DeliveryLog

    /**
     * When Android created this service, before Sotto's own setup of it (Hilt): for Diagnostics,
     * how long Sotto took once Android passed a push on (PushConditions). On the uptime clock,
     * which a phone setting its time doesn't move.
     */
    private var createdElapsed = 0L
    /** Whether this service already handled something (a push, a registration): then [createdElapsed] isn't a push's start. */
    private var handledOne = false

    override fun onCreate() {
        createdElapsed = android.os.SystemClock.elapsedRealtime()
        super.onCreate()
    }

    // Firebase calls these on a background thread and stops the service as soon as
    // they return; work launched into a scope would be cancelled in onDestroy before
    // its first network call. A short call (registration) runs inside the callback;
    // fetching messages goes to an expedited job, which Android lets finish.

    override fun onRegistered(installationId: String) {
        super.onRegistered(installationId)
        handledOne = true // a push after this in the same service didn't start it
        // FCM registered this installation (app start, a register() call, or a new installation
        // ID after a restore or data clear): tell the relay where to push. No-op before
        // onboarding; onboarding and every app start register again.
        try {
            runBlocking { withTimeout(WORK_BUDGET_MS) { pushTokenRepository.registerInstallationId(installationId) } }
        } catch (e: Exception) {
            Log.w("FcmService", "Push registration failed, will retry on next start: ${e.message}")
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        // For Diagnostics: the moment Android handed Sotto the push, before Sotto's own work on it.
        val handedAt = System.currentTimeMillis()
        val handedElapsed = android.os.SystemClock.elapsedRealtime()
        val serviceCreated = if (handledOne) 0L else createdElapsed
        handledOne = true
        super.onMessageReceived(message)

        // The push notification is a "wake-up" signal only.
        // We never send message content through FCM — the encrypted envelope
        // is fetched directly from the relay server.
        // Connect the WebSocket so buffered call signals are delivered, unless it's being
        // connected right now (a push that started the app) or is open and alive; and keep it
        // until it has signed in and they had time to arrive. A relay that marks its pushes
        // says when one is for a call: then a socket that only looks open is replaced.
        relayConnectionPolicy.wake(forCall = message.data["type"] == CALL_PUSH)

        // Fetch pending messages in an expedited job; notifications are shown by
        // MessageRepositoryImpl after decryption with actual content. Not here: Android
        // gives a push only a few seconds, and a slow start (a fresh install on a phone's
        // background cores) ran past them, so the app was frozen halfway and the message
        // waited until it was opened (PushSyncWorker).
        PushSyncWorker.enqueue(applicationContext)

        // For Settings > Diagnostics: how long Google took, and whether it (or Android) lowered
        // the relay's high priority, which can hold a push back (a phone dozing, an app whose
        // pushes showed nothing). After the fetch is on its way: it must not wait on the disk.
        // Also where its time went (did Android start Sotto for it, and when?) and what the phone
        // was like: a late push then shows whether Google and Android held it or Sotto was slow.
        deliveryLog.push(
            sentAt = message.sentTime,
            lowered = message.originalPriority == RemoteMessage.PRIORITY_HIGH && message.priority != RemoteMessage.PRIORITY_HIGH,
            now = handedAt,
            conditions = { com.sotto.app.connection.PushConditions.capture(applicationContext, handedAt, handedElapsed, serviceCreated) },
        )
    }

    /**
     * Firebase dropped pushes it held for this phone: more than 100 waited while it was offline
     * (message pushes don't collapse, see the relay's push.py). Fetch everything now rather than
     * at the next 15-minute check, as one push would have.
     */
    override fun onDeletedMessages() {
        super.onDeletedMessages()
        handledOne = true // a push after this in the same service didn't start it
        // Calls among them are over by now: Firebase drops pushes after holding 100 of them.
        relayConnectionPolicy.wake(forCall = false)
        PushSyncWorker.enqueue(applicationContext)
    }

    private companion object {
        const val WORK_BUDGET_MS = 9_000L
        /** The `type` of a call's push (the relay's push.CALL_PUSH); every other push is a plain wake-up. */
        const val CALL_PUSH = "call"
    }
}
