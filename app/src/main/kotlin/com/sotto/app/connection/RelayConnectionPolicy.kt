package com.sotto.app.connection

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.util.Log
import com.sotto.app.call.CallManager
import com.sotto.app.call.NetworkChangeTracker
import com.sotto.app.call.NetworkEvent
import com.sotto.app.data.remote.WAKE_LINGER_MS
import com.sotto.app.data.remote.WebSocketClient
import com.sotto.app.domain.repository.SettingsRepository
import dagger.Lazy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keep the relay socket only while the app can read it. If nothing may hold the
 * socket, keep it only while the app is on screen (see [keepRelaySocket]).
 *
 * Android pauses ("freezes") background apps that have no foreground service, about 10 s
 * after they leave the screen, but their sockets stay open. The relay then counts calls and
 * messages as delivered over a socket nobody reads and holds back the push that would wake
 * the phone. So without the background connection the socket closes shortly after the app
 * leaves the screen, before the freeze, and the relay pushes right away. A push opens it
 * again ([wake]) for as long as the work takes; a call keeps it open, and so does a file
 * transfer that may go phone to phone (ActiveTransfers): its handshake comes over the socket.
 *
 * A socket opened in the background (a push, or a start of the app with nothing on screen) is
 * closed once its work is over ([closeAfterWork]), never while it is still connecting or too
 * young to have taken what the relay kept for this phone: a call reaches a phone that a push
 * woke only over the socket, once it has signed in.
 *
 * When the phone's network changes (Wi-Fi to mobile, or back after none), a socket that is
 * kept moves to the new network at once. The old one is tied to the old network, which may
 * be gone, and would only notice when a ping times out, up to a minute later, missing
 * messages and calls meanwhile.
 */
@Singleton
class RelayConnectionPolicy @Inject constructor(
    private val webSocketClient: WebSocketClient,
    private val settingsRepository: SettingsRepository,
    private val callManager: Lazy<CallManager>,
    private val networkMonitor: DefaultNetworkMonitor,
    private val activeTransfers: ActiveTransfers,
) : Application.ActivityLifecycleCallbacks {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var startedActivities = 0

    private val _onScreen = kotlinx.coroutines.flow.MutableStateFlow(false)
    /** Sotto is on screen (an activity of it is started). */
    val onScreen: kotlinx.coroutines.flow.StateFlow<Boolean> = _onScreen
    private var started = false
    private var closeJob: Job? = null

    /** Whether the pending close is one that doesn't wait for the socket's work ([closeSoon]). */
    private var pendingCloseIsHard = false

    @Volatile
    private var backgroundConnectionOn = false

    fun start(application: Application) {
        if (started) return
        started = true
        application.registerActivityLifecycleCallbacks(this)
        // The app's start connects the socket (SottoApp). If nothing comes to keep it (a screen,
        // the background connection, a call), it is closed once its work is over: a start in
        // the background is a push's, or one whose messages no push announces (after a reboot).
        closeAfterWork(AWAY_GRACE_MS)
        scope.launch {
            var wasOn = false
            settingsRepository.getPrivacySettings()
                .map { it.backgroundConnection }
                .distinctUntilChanged()
                .collect { on ->
                    backgroundConnectionOn = on
                    if (on) {
                        cancelClose()
                        // The start's close may have run before the setting was read (a slow
                        // start): connected or connecting, this does nothing.
                        webSocketClient.connectUnlessWorking()
                    } else if (wasOn) {
                        // Turned off, not "off as the app starts": the start's own close stands.
                        closeSoon()
                    }
                    wasOn = on
                }
        }
        // A session opened while the app is away (a push woke it): close again once the
        // work had time to finish, unless a call came in meanwhile.
        scope.launch {
            webSocketClient.sessionEpoch.drop(1).collect {
                // Not in place of a close for leaving the screen: that one stands, 2 s after.
                if (!(pendingCloseIsHard && closeJob?.isActive == true)) closeAfterWork(WAKE_LINGER_MS)
            }
        }
        scope.launch {
            var inCall = false
            callManager.get().callState.collect { call ->
                webSocketClient.callActive = call != null
                if (call != null) {
                    cancelClose()
                    // A call's signals come over the socket (the caller hanging up, its
                    // candidates). An offer can take a while to check, and the socket that
                    // brought it may have been closed meanwhile: once, as the call starts,
                    // connect again (connected or connecting, this does nothing). Later drops
                    // are the socket's own to retry, and the call's (CallManager).
                    if (!inCall) webSocketClient.connectUnlessWorking()
                } else if (inCall) {
                    closeSoon()
                }
                inCall = call != null
            }
        }
        scope.launch {
            var wasBusy = false
            activeTransfers.count.map { it > 0 }.distinctUntilChanged().collect { busy ->
                webSocketClient.transferActive = busy
                if (busy) {
                    cancelClose()
                    // Off screen the socket is usually closed: open it for the transfer's handshake.
                    webSocketClient.connectUnlessWorking()
                } else if (wasBusy) {
                    closeSoon()
                }
                wasBusy = busy
            }
        }
        scope.launch {
            val tracker = NetworkChangeTracker()
            networkMonitor.defaultNetwork.collect { network ->
                val event = tracker.update(network)
                // A call moves the socket itself, with quicker retries (CallManager). A socket
                // that a push is waiting on moves too: its sign-in went out on the old network.
                if (reconnectAfter(event) && (keepNow() || webSocketClient.pushWorkLeftMs() > 0) && callManager.get().callState.value == null) {
                    Log.i(TAG, "Network ${event.name.lowercase()}: reconnecting to the relay")
                    webSocketClient.ensureConnected()
                }
            }
        }
    }

    private fun keepNow(): Boolean = keepRelaySocket(
        onScreen = _onScreen.value,
        backgroundConnectionOn = backgroundConnectionOn,
        callActive = callManager.get().callState.value != null,
        transferActive = activeTransfers.count.value > 0,
    )

    /**
     * A push came (FcmService), so the relay holds something for this phone: connect, and stay
     * connected until the socket has signed in and what the relay kept (a call's signals come
     * only this way) had time to arrive. [forCall]: the relay said the push is for a call.
     * Called on the push's thread.
     */
    fun wake(forCall: Boolean) {
        // At once, on this thread: the main thread may be busy for seconds as the app starts.
        // The socket remembers the push, so no close cuts its work short from here on.
        webSocketClient.connectForWake(forCall)
        scope.launch { closeAfterWork(WAKE_LINGER_MS) }
    }

    /**
     * Sotto left the screen, a call or a transfer ended, the background connection was turned
     * off: close the socket after [AWAY_GRACE_MS] unless something keeps it by then, whatever it
     * is doing. Android pauses the app soon, and a socket that signed in only then would be one
     * nobody reads. Except while a push's work is under way (WebSocketClient.pushWorkLeftMs): a
     * call it announced comes only over this socket.
     */
    private fun closeSoon() = scheduleClose(AWAY_GRACE_MS, afterWork = false)

    /**
     * For a socket opened in the background (the app's start, a push, a new session): close it
     * [delayMs] from now unless something keeps it by then, but not before its work is over. A
     * connection still being made is left to sign in, and a new session to take what the relay
     * kept for this phone (WebSocketClient.closeIfClosable).
     *
     * Every start of the app used to ask for a close 2 s later, whatever the socket was doing
     * (nothing is on screen yet, no call). A push that started the app for a call then lost the
     * call whenever connecting and signing in took longer than that.
     */
    private fun closeAfterWork(delayMs: Long) = scheduleClose(delayMs, afterWork = true)

    private fun scheduleClose(delayMs: Long, afterWork: Boolean) {
        if (keepNow()) return
        closeJob?.cancel()
        pendingCloseIsHard = !afterWork
        closeJob = scope.launch {
            delay(delayMs)
            while (!keepNow()) {
                // Asked and closed in one step: a push may be connecting on its own thread.
                val wait = if (afterWork) webSocketClient.closeIfClosable() else webSocketClient.closeUnlessPushWork()
                if (wait <= 0) break
                // From here it waits for the socket's work: a new session times it anew.
                pendingCloseIsHard = false
                delay(wait)
            }
        }
    }

    private fun cancelClose() {
        closeJob?.cancel()
        closeJob = null
    }

    override fun onActivityStarted(activity: Activity) {
        startedActivities++
        if (startedActivities == 1) {
            _onScreen.value = true
            webSocketClient.onScreen = true
            cancelClose()
            // Connect, or cut short a long wait from the background (connected or connecting: no-op).
            webSocketClient.connectUnlessWorking()
        }
    }

    override fun onActivityStopped(activity: Activity) {
        startedActivities = (startedActivities - 1).coerceAtLeast(0)
        if (startedActivities == 0) {
            _onScreen.value = false
            webSocketClient.onScreen = false
            closeSoon()
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}

    private companion object {
        const val TAG = "RelayConnectionPolicy"
        /** After the app leaves the screen: well before Android's freeze (about 10 s). */
        const val AWAY_GRACE_MS = 2_000L
    }
}

/** A new default network (another one, or one back after none): the socket must move to it. */
internal fun reconnectAfter(event: NetworkEvent): Boolean =
    event == NetworkEvent.SWITCHED || event == NetworkEvent.RESTORED

/**
 * The relay socket stays open while the app is on screen, the background connection is on, a call
 * runs, or a file transfer that may go phone to phone runs.
 */
internal fun keepRelaySocket(onScreen: Boolean, backgroundConnectionOn: Boolean, callActive: Boolean, transferActive: Boolean = false): Boolean =
    onScreen || backgroundConnectionOn || callActive || transferActive
