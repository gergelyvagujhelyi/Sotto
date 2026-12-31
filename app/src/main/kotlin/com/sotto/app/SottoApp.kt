package com.sotto.app

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.sotto.app.data.remote.WebSocketClient
import com.sotto.app.data.repository.IdentityRepositoryImpl
import com.sotto.app.worker.SyncWorker
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import javax.inject.Inject

@HiltAndroidApp
class SottoApp : Application(), Configuration.Provider {

    companion object {
        init {
            // Must load before Hilt injects the database (DI triggers before onCreate)
            System.loadLibrary("sqlcipher")

            // Android ships a stripped-down BC provider that lacks Ed25519/X25519/Kyber.
            // Replace it with the full Bouncy Castle provider.
            com.sotto.app.crypto.installBouncyCastle()
        }
    }

    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var webSocketClient: WebSocketClient
    @Inject lateinit var identityRepository: IdentityRepositoryImpl
    @Inject lateinit var pushTokenRepository: com.sotto.app.domain.repository.PushTokenRepository
    @Inject lateinit var messageRepository: com.sotto.app.domain.repository.MessageRepository
    @Inject lateinit var resendScheduler: com.sotto.app.worker.ResendScheduler
    @Inject lateinit var groupOutbox: com.sotto.app.worker.GroupOutboxScheduler
    /**
     * Created eagerly: it is the only reader of call signals from the WebSocket.
     * When an FCM push starts the process for an incoming call, the server flushes
     * the buffered offer as soon as the socket connects, and the call should ring
     * without waiting for something else to need this object. (An offer that comes
     * before it reads waits for it: WebSocketClient.incomingCallSignals.)
     */
    @Inject lateinit var callManager: com.sotto.app.call.CallManager
    @Inject lateinit var backgroundConnection: com.sotto.app.connection.BackgroundConnection
    @Inject lateinit var relayConnectionPolicy: com.sotto.app.connection.RelayConnectionPolicy
    @Inject lateinit var expirySweeper: com.sotto.app.data.cleanup.ExpirySweeper
    @Inject lateinit var relayConfig: com.sotto.app.connection.RelayConfig
    @Inject lateinit var keyManager: com.sotto.app.crypto.KeyManager
    @Inject lateinit var prekeyManager: dagger.Lazy<com.sotto.app.crypto.PrekeyManager>
    /** Lazy: only the start-up ML-DSA backfill needs it, after the start itself. */
    @Inject lateinit var keyVerifier: dagger.Lazy<com.sotto.app.crypto.ContactKeyVerifier>

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        // Android 12+: the Theme setting, if Android doesn't have it yet (the first start, or the
        // first since an update), once no screen is in front, so none is rebuilt for it.
        com.sotto.app.ui.theme.ThemeSetting.giveToAndroidWhileHidden(this)
        // Before anything talks to a relay: an account made before the relay was a
        // setting keeps the relay this build always used.
        relayConfig.migrate(keyManager.hasIdentity())

        // Recovery must complete before any identity access — block startup.
        // This is fast (only promotes staged keys if a rotation was interrupted).
        val promotedRotation = kotlinx.coroutines.runBlocking {
            identityRepository.recoverFromInterruptedKeyRotation()
        }
        // Copies of picked photos a send left behind when the process ended (unencrypted).
        appScope.launch(Dispatchers.IO) { runCatching { com.sotto.app.media.PhotoShrinker.clearPicked(this@SottoApp) } }
        // The same for compressed videos.
        appScope.launch(Dispatchers.IO) { runCatching { com.sotto.app.media.VideoShrinker.clear(this@SottoApp) } }
        appScope.launch {
            try {
                // Contacts still use sessions bound to our old keys: tell them.
                if (promotedRotation) identityRepository.notifyContactsOfRotation()
            } catch (_: Exception) {
            }
            // A rotation whose server answer we never saw: ask the server, and keep
            // asking until it answers (until then requests may fail authentication).
            var backoff = 5_000L
            while (true) {
                val settled = try {
                    identityRepository.resolvePendingRotation()
                } catch (_: Exception) {
                    false
                }
                if (settled) break
                kotlinx.coroutines.delay(backoff)
                backoff = (backoff * 2).coerceAtMost(5 * 60_000L)
            }
            // Our own prekeys, once it's settled which keys sign them. The periodic sync tries again.
            try { prekeyManager.get().refresh() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {}
        }

        // Connect WebSocket for real-time delivery (no-op if using mock backend)
        webSocketClient.connect()
        // Keep it connected while the app is closed, if the user turned that on.
        backgroundConnection.start()
        // Otherwise close it soon after the app leaves the screen, so the relay pushes.
        relayConnectionPolicy.start(this)

        appScope.launch {
            // A contact's new keys that the app was stopped before noting in their chat.
            try { keyVerifier.get().finishKeyChanges() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {}
            // Contacts saved without their ML-DSA key get it while their key bundle still matches
            // (ML-DSA signatures are required; see ContactKeyVerifier.backfillMissingMlDsaKeys).
            if (keyManager.hasIdentity()) {
                try { keyVerifier.get().backfillMissingMlDsaKeys() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {}
            }
        }

        appScope.launch {
            // Sends interrupted by a process death can't complete; make them retryable.
            try { messageRepository.failInterruptedSends() } catch (_: Exception) {}
            try {
                pushTokenRepository.syncPushRegistration()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            // After that: its interval depends on whether the relay can push to this phone.
            scheduleSyncWorker()
        }

        // Failed messages go again by themselves (AutoResend): now, and whenever the relay is
        // reachable again (each new socket session), rather than after the workers' backoff.
        appScope.launch {
            webSocketClient.sessionEpoch.collect {
                resendScheduler.retryNow()
                groupOutbox.retryNow()
            }
        }

        // Our prekeys too, if the relay couldn't be reached before: contacts who know this app has the
        // ratchet start no new chat without them. Costs nothing once they're there.
        appScope.launch {
            webSocketClient.sessionEpoch.collect {
                try { prekeyManager.get().refresh() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {}
            }
        }

        // Disappearing messages and the history limit, while the app is alive: when the next
        // message is due, hourly, and on coming on screen (ExpirySweeper; SyncWorker sweeps too).
        appScope.launch { expirySweeper.run(relayConnectionPolicy.onScreen, screenOnCount()) }
    }

    /**
     * Counts each time the phone's screen comes on or the phone is unlocked, while this process
     * runs: a timer stands still while the phone sleeps, and a disappearing message that fell due
     * meanwhile goes then rather than minutes later (ExpirySweeper). Registered here: Android
     * doesn't deliver these to a receiver declared in the manifest.
     */
    private fun screenOnCount(): kotlinx.coroutines.flow.StateFlow<Int> {
        val count = kotlinx.coroutines.flow.MutableStateFlow(0)
        try {
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                object : android.content.BroadcastReceiver() {
                    override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
                        count.update { it + 1 }
                    }
                },
                android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_ON).apply {
                    addAction(android.content.Intent.ACTION_USER_PRESENT)
                },
                // Exported: only Android can send these (protected broadcasts). Not exported, below
                // Android 13 androidx guards the receiver with Sotto's own permission, which the
                // system UI that sends USER_PRESENT doesn't hold.
                androidx.core.content.ContextCompat.RECEIVER_EXPORTED,
            )
        } catch (_: RuntimeException) {
            // Not to be had: the sweeps go on without it, as before.
        }
        return count
    }

    private fun scheduleSyncWorker() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        // A safety net (pushes and the socket bring messages): each run wakes the radio for a
        // signed fetch. Hourly once this start registered the phone for push with the relay (it
        // did just before); every 15 minutes (the least Android allows) otherwise, for which this
        // may be the only way in. Each start sets it again.
        val withPush = relayConfig.canPush && pushTokenRepository.registeredThisRun()
        val syncRequest = PeriodicWorkRequestBuilder<SyncWorker>(
            if (withPush) 60L else 15L, TimeUnit.MINUTES,
        )
            .setConstraints(constraints)
            .build()

        // UPDATE, not KEEP: a phone's existing schedule takes the new interval.
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "message_sync",
            ExistingPeriodicWorkPolicy.UPDATE,
            syncRequest,
        )
    }
}
