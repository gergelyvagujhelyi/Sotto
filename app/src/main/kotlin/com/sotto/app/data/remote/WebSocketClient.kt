package com.sotto.app.data.remote

import com.sotto.app.BuildConfig
import com.sotto.app.crypto.KeyManager
import com.sotto.app.crypto.PqcProvider
import com.sotto.app.data.remote.dto.CallSignalDto
import com.sotto.app.domain.repository.MessageRepository
import android.os.SystemClock
import android.util.Base64
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import android.util.Log
import javax.inject.Inject
import javax.inject.Singleton

/**
 * WebSocket client for real-time message delivery signals.
 *
 * Connects to the relay server's /v1/ws endpoint and listens for
 * new-message signals. When a signal arrives, it triggers a fetch
 * of pending encrypted envelopes via the REST API.
 *
 * The WebSocket never carries message content — only delivery signals.
 */
@Singleton
class WebSocketClient @Inject constructor(
    private val relayConfig: com.sotto.app.connection.RelayConfig,
    private val keyManager: KeyManager,
    private val pqcProvider: PqcProvider,
    private val messageRepository: dagger.Lazy<MessageRepository>,
    private val receiptManager: dagger.Lazy<com.sotto.app.data.repository.ReceiptManager>,
    private val appUpdates: com.sotto.app.update.AppUpdates,
) {
    private companion object {
        private const val TAG = "WebSocketClient"
        /**
         * Call signals that can wait for the call manager before reading the socket has to wait
         * too: more than three times what the relay keeps for one phone (20, websocket_manager's
         * _MAX_PENDING_SIGNALS_PER_USER). With room for 16, a whole hand-over didn't fit while
         * the main thread was busy.
         */
        private const val CALL_SIGNAL_ROOM = 64
        private const val INITIAL_RECONNECT_DELAY = 1_000L
        /** During a call: the first retry after a failed reconnect (then doubling). */
        private const val URGENT_RECONNECT_DELAY = 250L
        private const val MAX_RECONNECT_DELAY = 60_000L
        /** On screen, the longest wait between reconnect attempts. */
        private const val ON_SCREEN_MAX_RECONNECT_DELAY = 20_000L
        private const val CALL_MAX_RECONNECT_DELAY = 10_000L
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    // No WebSocket-level pings: the app's own ping (connectWebSocket) is the one keepalive. Both
    // ran, every 30 s and every 25 s, each waking the radio on its own.
    private val client = HttpClient(OkHttp) {
        install(WebSockets)
        engine {
            config {
                // Give up on a dead route (a network that just went away) after 5 s, not 10.
                connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
    }

    /** Bumped each time the socket is authenticated: a fresh session after a reconnect. */
    private val _sessionEpoch = MutableStateFlow(0L)
    val sessionEpoch: StateFlow<Long> = _sessionEpoch.asStateFlow()

    /** Call signals from the relay, waiting for the call manager to take them ([incomingCallSignals]). */
    private val callSignals = Channel<CallSignalDto>(CALL_SIGNAL_ROOM)

    /**
     * Call signals, for the call manager and nobody else: each signal goes to one collector
     * only, so a second one would take signals away from it.
     *
     * A signal waits until it is taken. The relay hands over a call it kept as soon as the
     * socket has signed in, once, and at the app's start that can be before the main thread has
     * got the call manager reading; this used to be a SharedFlow, which drops what comes while
     * nobody listens, and such a call never rang. It needs its reader, though: with
     * [CALL_SIGNAL_ROOM] signals waiting, reading the socket waits too (the app makes the call
     * manager at its start, SottoApp).
     */
    val incomingCallSignals: Flow<CallSignalDto> = callSignals.receiveAsFlow()

    private var connectionJob: Job? = null
    @Volatile
    private var reconnectDelay = INITIAL_RECONNECT_DELAY

    /** Where the connection is, for [connectUnlessWorking]. */
    @Volatile
    private var socketState = SocketState.IDLE
    /** When [socketState] last changed (elapsedRealtime). */
    @Volatile
    private var socketStateSince = 0L
    /** When the current try began connecting (elapsedRealtime). */
    @Volatile
    private var tryStartedAt = 0L
    /** When the relay last sent anything on the open socket (elapsedRealtime). */
    @Volatile
    private var lastFrameAt = 0L
    /** Bumped for each connection loop, so a cancelled loop can't overwrite the current one's state. */
    @Volatile
    private var loopGeneration = 0

    /**
     * Sotto is on screen (RelayConnectionPolicy): reconnect attempts wait at most
     * ON_SCREEN_MAX_RECONNECT_DELAY, and the socket is pinged often ([pingIntervalMs]), starting now.
     */
    @Volatile
    var onScreen = false
        set(value) {
            val was = field
            field = value
            if (value && !was) pingNow.trySend(Unit)
        }

    /**
     * A call is going on (RelayConnectionPolicy): every session that signed in starts the
     * backoff over, as always, so the call's signals get quick retries (CallManager).
     */
    @Volatile
    var callActive = false
        set(value) {
            val was = field
            field = value
            if (value && !was) pingNow.trySend(Unit)
        }

    /** A file transfer runs (RelayConnectionPolicy): reconnects wait no longer than on screen. */
    @Volatile
    var transferActive = false
        set(value) {
            val was = field
            field = value
            if (value && !was) pingNow.trySend(Unit)
        }

    /**
     * The ping interval the open socket is on: an answered ping (or the sign-in) is never older
     * than this plus [PONG_TIMEOUT_MS], so [isLive] and [connectUnlessWorking] measure quiet
     * against it. It changes only once a ping has been answered: coming on screen after minutes
     * on the background interval pings at once rather than taking the quiet socket for dead.
     */
    @Volatile
    private var pingEveryMs = ACTIVE_PING_MS

    /** Ping now (and go to the short interval if the ping is answered): see [onScreen]. */
    private val pingNow = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

    /** When connection attempts started (elapsedRealtime), the last hour's: Settings > Diagnostics. */
    private val attempts = ArrayDeque<Long>()

    private fun recordAttempt(now: Long = SystemClock.elapsedRealtime()) = synchronized(attempts) {
        attempts.addLast(now)
        while (attempts.isNotEmpty() && attempts.first() < now - 3_600_000L) attempts.removeFirst()
    }

    /**
     * Connection attempts in the last hour, since Sotto last started: a few is normal, dozens
     * means the line keeps dropping.
     */
    fun attemptsInLastHour(): Int = synchronized(attempts) {
        val since = SystemClock.elapsedRealtime() - 3_600_000L
        attempts.count { it >= since }
    }

    /** When the current loop's session signed in (elapsedRealtime); 0 if it didn't. */
    @Volatile
    private var sessionOpenedAt = 0L

    /** When the current connection loop was started (elapsedRealtime): how long it has been trying. */
    @Volatile
    private var loopStartedAt = 0L

    /**
     * When the last push came whose work isn't over (elapsedRealtime); 0 when there's none: no
     * push since the app's start, or a session has been open for [WAKE_LINGER_MS] since it, or
     * its connection was given up ([pushWorkLeftMs]).
     */
    @Volatile
    private var pushAt = 0L

    private val _connected = MutableStateFlow(false)
    /** The socket is open and signed in: for the screens' "Connecting…" bar. */
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    /**
     * The loop [generation] says where it is; a loop that was replaced says nothing. Under the
     * client's lock, as [connect] and [disconnect] are: a replaced loop that had just passed the
     * check could otherwise write "idle" or "open" over the new loop's state.
     */
    @Synchronized
    private fun markState(generation: Int, state: SocketState): Boolean {
        if (generation != loopGeneration) return false
        val now = SystemClock.elapsedRealtime()
        // A session that ends having been open long enough has done the last push's work.
        if (socketState == SocketState.OPEN && state != SocketState.OPEN) settlePushWork(now, replaced = true)
        when (state) {
            SocketState.CONNECTING -> {
                sessionOpenedAt = 0L
                tryStartedAt = now
            }
            SocketState.OPEN -> sessionOpenedAt = now
            else -> Unit
        }
        socketState = state
        socketStateSince = now
        _connected.value = state == SocketState.OPEN
        return true
    }

    @Synchronized
    fun connect() {
        if (connectionJob?.isActive == true) return

        val generation = ++loopGeneration
        // A session this loop replaces (a change of network, a call's push) may have done the
        // last push's work: settled before its state goes. Left as it was, an old push would
        // pass for the reason of the new connection, and hold it after Sotto left the screen.
        loopStartedAt = SystemClock.elapsedRealtime()
        settlePushWork(loopStartedAt, replaced = true)
        // The new loop's state, set here and not only once its coroutine runs: until then a
        // replaced session's "open since long ago" would still show, and a close that asks
        // meanwhile ([closeIfClosable]) would take the new connection for one to close.
        sessionOpenedAt = 0L
        socketState = SocketState.CONNECTING
        socketStateSince = loopStartedAt
        tryStartedAt = loopStartedAt
        _connected.value = false
        connectionJob = scope.launch {
            while (isActive) {
                try {
                    markState(generation, SocketState.CONNECTING)
                    connectWebSocket(generation)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // Ours (disconnect, ensureConnected): the loop ends. A cancelled channel inside
                    // Ktor/OkHttp (the line dropped mid-sign-in) is a failed try: the loop goes on.
                    if (!isActive) throw e
                    if (BuildConfig.DEBUG) Log.w(TAG, "WebSocket connection cancelled: ${e.message}")
                } catch (e: Exception) {
                    if (BuildConfig.DEBUG) Log.w(TAG, "WebSocket connection failed: ${e.message}")
                } finally {
                    markState(generation, SocketState.IDLE)
                }
                // A loop that was replaced (ensureConnected, disconnect) leaves the backoff alone.
                if (generation != loopGeneration) return@launch
                if (backoffStartsOver(sessionOpenedAt, SystemClock.elapsedRealtime(), callActive)) {
                    reconnectDelay = INITIAL_RECONNECT_DELAY
                }

                // Exponential backoff reconnect
                // On screen the wait is capped, so "Connecting…" goes soon after the relay is back;
                // off screen the backoff grows to a minute, as before.
                // During a call at most 10 s, as before 0.7.30: its signals can't wait long.
                val cap = when {
                    callActive -> CALL_MAX_RECONNECT_DELAY
                    onScreen || transferActive -> ON_SCREEN_MAX_RECONNECT_DELAY
                    else -> MAX_RECONNECT_DELAY
                }
                delay(reconnectDelay.coerceAtMost(cap))
                reconnectDelay = (reconnectDelay * 2).coerceAtMost(MAX_RECONNECT_DELAY)
            }
        }
    }

    /**
     * Whether the socket is open and the relay spoke on it lately (it answers every ping). The
     * relay then announces every new message on it, so a screen needn't poll for them.
     */
    fun isLive(): Boolean =
        socketIsLive(socketState, SystemClock.elapsedRealtime() - lastFrameAt, quietLimitMs(pingEveryMs))

    /**
     * Connect, unless a connection is being made right now or is open and the relay has spoken on
     * it recently; then leave it be. For a push: a push that wakes a closed app comes just as the
     * app's start has begun connecting, and restarting that threw away a TLS handshake and a
     * post-quantum signature in the few seconds a push allows. A socket that went quiet (a frozen
     * app's, or one on a route that died) is replaced, as [ensureConnected] does.
     */
    @Synchronized
    fun connectUnlessWorking() = connectUnlessWorking(patient = false)

    /**
     * [patient]: a sign-in waiting for the relay's answer is left to wait for as long as it may
     * take ([SIGN_IN_GRACE_MS]). For a push: one that comes while the answer is on its way over a
     * stalled line must not start the connection over. Otherwise (Sotto comes on screen, a call
     * starts) a try that has taken [CONNECT_GRACE_MS], sign-in included, is made afresh, as always.
     */
    private fun connectUnlessWorking(patient: Boolean) {
        val now = SystemClock.elapsedRealtime()
        // A sign-in waiting for its answer: for a push, how long it has waited; otherwise how
        // long the whole try has taken, connecting included, as before it was a state of its own.
        val sinceState = if (socketState == SocketState.SIGNING_IN && !patient) now - tryStartedAt else now - socketStateSince
        if (connectionJob?.isActive == true &&
            !shouldReconnect(
                socketState, sinceState, now - lastFrameAt, quietLimitMs(pingEveryMs),
                signInGraceMs = if (patient) SIGN_IN_GRACE_MS else CONNECT_GRACE_MS,
            )
        ) return
        ensureConnected()
    }

    /**
     * Force an immediate reconnect attempt. Useful when an FCM push arrives
     * while the WebSocket is in an exponential backoff cycle — the server may
     * have buffered call signals that need delivery now.
     */
    @Synchronized
    fun ensureConnected(urgent: Boolean = false) {
        if (connectionJob?.isActive == true) {
            // Already reconnecting with backoff — restart to connect immediately
            connectionJob?.cancel()
            connectionJob = null
        }
        // [urgent]: a call is waiting for this socket, so retry quickly if the first attempt fails.
        reconnectDelay = if (urgent) URGENT_RECONNECT_DELAY else INITIAL_RECONNECT_DELAY
        connect()
    }

    @Synchronized
    fun disconnect() {
        connectionJob?.cancel()
        connectionJob = null
        reconnectDelay = INITIAL_RECONNECT_DELAY
        loopGeneration++
        socketState = SocketState.IDLE
        socketStateSince = SystemClock.elapsedRealtime()
        _connected.value = false
        // Closed: whatever push it was open for is over. Remembered past this, the push would
        // pass for the reason of the next connection (Sotto opened and left again).
        pushAt = 0L
    }

    /**
     * Close a socket that nothing keeps, unless its work isn't over ([closeWaitMs]): returns 0
     * once it is closed (or wasn't connecting at all), otherwise how long it must still be left
     * alone, in ms. Asking and closing are one step, so a connection that a push starts in
     * between isn't the one that gets closed.
     */
    @Synchronized
    fun closeIfClosable(): Long {
        val now = SystemClock.elapsedRealtime()
        val sincePush = sincePushMs(now)
        val wait = closeWaitMs(
            trying = connectionJob?.isActive == true,
            // Counted from the last push, if one came since: a session it found open gets its
            // time again, and so does a connection it found being made (the loop may have been
            // at it for long, on a second try after one that timed out).
            signedInForMs = signedInForMs(now)?.let { minOf(it, sincePush ?: it) },
            tryingForMs = minOf(now - loopStartedAt, sincePush ?: Long.MAX_VALUE),
        )
        if (wait <= 0) disconnect()
        return wait
    }

    /**
     * A push came (RelayConnectionPolicy.wake): connect, unless a connection is being made or a
     * session works, and remember the push until its work is over ([pushWorkLeftMs]).
     *
     * [forCall]: the push is for a call (a relay that marks its pushes says so). The relay hands
     * a call over only at a sign-in, so a socket that looks open but has been quiet for
     * [CALL_PUSH_QUIET_MS] is replaced: it may be dead without our knowing (a network that
     * forgot it, or Android paused the app past the relay's patience), and until the next ping
     * found that out the call would be over. One the relay has just spoken on is left alone:
     * it works, and what the relay kept may be on its way over it right now. So is one that
     * carries a call or a transfer.
     */
    @Synchronized
    fun connectForWake(forCall: Boolean) {
        val now = SystemClock.elapsedRealtime()
        // Not while a call or a transfer runs: the call is here then (the push came late, after
        // the socket that brought it), and what the relay sends on the socket for it meanwhile
        // (the caller's candidates, a transfer's handshake) would go with the old socket.
        val quiet = forCall && !callActive && !transferActive &&
            socketState == SocketState.OPEN && now - lastFrameAt > CALL_PUSH_QUIET_MS
        if (connectionJob?.isActive == true && quiet) ensureConnected() else connectUnlessWorking(patient = true)
        pushAt = now
    }

    /**
     * How long the last push's work may still take, in ms; 0 when none is under way
     * ([pushWorkLeft]). While it is, the socket isn't closed for Sotto leaving the screen or a
     * call or transfer ending, and it moves with the phone's network (RelayConnectionPolicy).
     */
    @Synchronized
    fun pushWorkLeftMs(): Long {
        val now = SystemClock.elapsedRealtime()
        settlePushWork(now)
        return pushWorkLeft(
            trying = connectionJob?.isActive == true,
            sincePushMs = sincePushMs(now),
            signedInForMs = signedInForMs(now),
            tryingForMs = now - loopStartedAt,
        )
    }

    /**
     * Close the socket unless a push's work is under way: returns 0 once it is closed, otherwise
     * how long that work may still take. One step, like [closeIfClosable].
     */
    @Synchronized
    fun closeUnlessPushWork(): Long {
        val left = pushWorkLeftMs()
        if (left <= 0) disconnect()
        return left
    }

    /**
     * Forget the last push once its work is over, or its connection is given up. [replaced]:
     * asked as a session ends or is replaced, with its state still there: then only that
     * session counts (was it open long enough after the push?), not whether a loop runs.
     * Caller holds the lock.
     */
    private fun settlePushWork(now: Long, replaced: Boolean = false) {
        val sincePush = sincePushMs(now) ?: return
        val signedInFor = signedInForMs(now)
        val over = if (replaced) {
            signedInFor != null && minOf(signedInFor, sincePush) >= WAKE_LINGER_MS
        } else {
            pushWorkLeft(
                trying = connectionJob?.isActive == true,
                sincePushMs = sincePush,
                signedInForMs = signedInFor,
                tryingForMs = now - loopStartedAt,
            ) <= 0
        }
        if (over) pushAt = 0L
    }

    private fun sincePushMs(now: Long): Long? = pushAt.takeIf { it != 0L }?.let { now - it }

    /** How long the open session has been signed in; null when the socket isn't open. */
    private fun signedInForMs(now: Long): Long? =
        if (socketState == SocketState.OPEN && sessionOpenedAt > 0) now - sessionOpenedAt else null

    private fun generateAuthToken(): String? {
        if (keyManager.getUserId() == null) return null
        return keyManager.generateAuthToken(pqcProvider)
    }

    private suspend fun connectWebSocket(generation: Int) {
        val token = generateAuthToken() ?: return
        // No relay yet (setup hasn't chosen one): nothing to connect to.
        val relay = relayConfig.baseUrl ?: return
        val baseUrl = if (relay.startsWith("https://")) {
            "wss://" + relay.removePrefix("https://")
        } else {
            "ws://" + relay.removePrefix("http://")
        }

        // A real try (an account and a relay): counted for Settings > Diagnostics.
        recordAttempt()
        client.webSocket("$baseUrl/v1/ws") {
            // Connected: from here it is the sign-in. The relay's answer may take up to
            // SIGN_IN_TIMEOUT_MS, and a push that comes meanwhile must not take the wait for a
            // stuck connect. Marked before the token goes out, so the relay never has a sign-in
            // of a socket that still shows as connecting.
            markState(generation, SocketState.SIGNING_IN)
            // Authenticate with signed token
            send(buildJsonObject {
                put("type", "auth")
                put("token", token)
            }.toString())

            // Without an answer the session would wait for good (nothing pings it before the
            // sign-in): after SIGN_IN_TIMEOUT_MS it's a failed try instead, retried.
            val answer = kotlinx.coroutines.withTimeoutOrNull(SIGN_IN_TIMEOUT_MS) { incoming.receive() }
                ?: throw java.io.IOException("No answer to the sign-in")
            val authResponse = (answer as? Frame.Text)?.readText()
            val authMsg = json.parseToJsonElement(authResponse ?: "{}").jsonObject
            if (authMsg["type"]?.jsonPrimitive?.content != "auth_ok") {
                if (BuildConfig.DEBUG) Log.w(TAG, "WebSocket auth failed")
                return@webSocket
            }

            relayReport(authMsg)?.let { (version, ready) -> appUpdates.report(version, ready) }
            if (BuildConfig.DEBUG) Log.d(TAG, "WebSocket connected and authenticated")
            // The backoff starts over once the session has lasted (backoffStartsOver), not at
            // sign-in: a line that drops the socket after a few seconds got a reconnect every
            // few seconds, and the messages being sent were stuck behind the handshakes.
            lastFrameAt = SystemClock.elapsedRealtime()
            if (generation == loopGeneration) pingEveryMs = pingIntervalMs(onScreen, callActive, transferActive)
            pingNow.tryReceive() // asked for before this sign-in, which answers it
            // Only the current loop's session is announced: one replaced just as its answer
            // came (a push, a network change) must not pass for the new connection's sign-in.
            if (!markState(generation, SocketState.OPEN)) return@webSocket
            _sessionEpoch.update { it + 1 }

            // new_message signals sent while we were disconnected (or to a half-open
            // socket) are gone and the server sends no push for them: catch up now.
            scope.launch {
                try {
                    messageRepository.get().fetchPendingFromServer()
                } catch (e: Exception) {
                    if (BuildConfig.DEBUG) Log.w(TAG, "Catch-up fetch after connect failed: ${e.message}")
                }
                try {
                    receiptManager.get().fetchReceipts()
                } catch (e: Exception) {
                    if (BuildConfig.DEBUG) Log.w(TAG, "Receipt fetch after connect failed: ${e.message}")
                }
            }

            // The one keepalive: it keeps the relay (and nginx, and the network's NAT) from
            // closing a quiet socket, and finds a dead one. Every 30 s while someone may be
            // waiting on the socket, every 2 minutes when it only keeps the background connection;
            // a ping goes out every [pingIntervalMs], counted from the one before.
            val session = this
            val pingJob = launch {
                // The first ping comes one interval after the sign-in (which the relay answered).
                var wait = pingIntervalMs(onScreen, callActive, transferActive)
                while (isActive) {
                    kotlinx.coroutines.withTimeoutOrNull(wait) { pingNow.receive() }
                    val sentAt = SystemClock.elapsedRealtime()
                    try {
                        send("""{"type":"ping"}""")
                    } catch (_: Exception) {
                        break
                    }
                    delay(PONG_TIMEOUT_MS)
                    if (lastFrameAt < sentAt) {
                        // The relay answers at once: no answer means the socket is dead (a network
                        // that went away, a NAT that forgot it). The loop connects again.
                        if (BuildConfig.DEBUG) Log.w(TAG, "No answer to a ping: reconnecting")
                        // Ending the read loop ends the session at once; cancelling the session
                        // alone left the reader waiting for OkHttp's 60 s close timeout.
                        session.incoming.cancel(kotlinx.coroutines.CancellationException("No answer to a ping"))
                        session.cancel(kotlinx.coroutines.CancellationException("No answer to a ping"))
                        break
                    }
                    // Answered: asks made while it was on its way are answered too, and the
                    // interval may change now (not before: see [pingEveryMs]).
                    pingNow.tryReceive()
                    val every = pingIntervalMs(onScreen, callActive, transferActive)
                    if (generation == loopGeneration) pingEveryMs = every
                    wait = every - PONG_TIMEOUT_MS
                }
            }

            // Listen for messages
            try {
                for (frame in incoming) {
                    lastFrameAt = SystemClock.elapsedRealtime()
                    if (frame is Frame.Text) {
                        handleMessage(frame.readText())
                    }
                }
            } finally {
                pingJob.cancel()
            }
        }
    }

    private suspend fun handleMessage(text: String) {
        try {
            val msg = json.parseToJsonElement(text).jsonObject
            when (msg["type"]?.jsonPrimitive?.content) {
                "new_message" -> {
                    // Fetch pending messages from server
                    scope.launch {
                        try {
                            messageRepository.get().fetchPendingFromServer()
                        } catch (e: Exception) {
                            if (BuildConfig.DEBUG) Log.w(TAG, "Failed to fetch after WS signal: ${e.message}")
                        }
                    }
                }
                "receipts" -> scope.launch {
                    try {
                        receiptManager.get().fetchReceipts()
                    } catch (e: Exception) {
                        if (BuildConfig.DEBUG) Log.w(TAG, "Receipt fetch failed: ${e.message}")
                    }
                }
                "pong" -> { /* Expected keepalive response */ }
                // The app of the relay's version is out (it was on its way).
                "app_release" -> relayReport(msg)?.let { (version, ready) -> appUpdates.report(version, ready) }

                in CALL_SIGNAL_TYPES -> {
                    val signal = callSignalOf(msg) ?: return
                    // Waits when there is no room left, rather than lose a signal: the
                    // server flushes up to 20 buffered signals in one burst, which once
                    // overflowed a smaller buffer and lost the tail (often the hangup or
                    // the offer's last ICE candidates).
                    callSignals.send(signal)
                }
            }
        } catch (e: Exception) {
            if (BuildConfig.DEBUG) Log.w(TAG, "Failed to parse WebSocket message: ${e.message}")
        }
    }

}

/**
 * What a relay socket message says about the relay: its version, and whether that version's
 * app is out. The sign-in reply says both (`relay_version`, `app_ready`); an `app_release`
 * message names the version that came out. Null for a relay that says nothing (before 0.7.3).
 */
internal fun relayReport(msg: JsonObject): Pair<String, Boolean>? =
    when (msg["type"]?.jsonPrimitive?.contentOrNull) {
        "auth_ok" -> msg["relay_version"]?.jsonPrimitive?.contentOrNull
            ?.let { it to (msg["app_ready"]?.jsonPrimitive?.booleanOrNull == true) }
        "app_release" -> msg["version"]?.jsonPrimitive?.contentOrNull?.let { it to true }
        else -> null
    }

/**
 * The call signal in a relay socket message; null without a sender or a type. `ended` is the
 * relay's mark on an offer whose caller has hung up since (see [CallSignalDto.ended]).
 */
internal fun callSignalOf(msg: JsonObject): CallSignalDto? {
    val senderId = msg["sender_id"]?.jsonPrimitive?.content ?: return null
    val signalType = msg["type"]?.jsonPrimitive?.content ?: return null
    return CallSignalDto(
        senderId = senderId,
        signalType = signalType,
        callId = msg["call_id"]?.jsonPrimitive?.content ?: "",
        encryptedPayload = msg["encrypted_payload"]?.jsonPrimitive?.content ?: "",
        signature = msg["signature"]?.jsonPrimitive?.content ?: "",
        pqcSignature = msg["pqc_signature"]?.jsonPrimitive?.content ?: "",
        kemCiphertext = msg["kem_ciphertext"]?.jsonPrimitive?.content ?: "",
        // Only JSON's true: booleanOrNull would also take the string "true".
        ended = (msg["ended"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == true,
    )
}

/**
 * Where the relay socket is: waiting to retry (or never started), connecting (up to the
 * WebSocket being open), waiting for the relay's answer to the sign-in, or open and signed in.
 */
internal enum class SocketState { IDLE, CONNECTING, SIGNING_IN, OPEN }

/** A connect that takes longer than this is presumed stuck (TCP gives up after 5 s; TLS and the upgrade normally take a second or two more). */
internal const val CONNECT_GRACE_MS = 10_000L

/** The ping interval while someone may be waiting on the socket: on screen, in a call, during a file transfer. */
internal const val ACTIVE_PING_MS = 30_000L

/**
 * The ping interval when the socket only keeps the background connection. Each ping wakes the
 * radio, which then stays up for seconds; but a socket the network dropped without a word is
 * only found at the next ping, and until then messages announced on it wait (a phone without
 * push has nothing else). Well under the relay's 5 minutes for a quiet socket
 * (WS_IDLE_TIMEOUT_SECONDS) and nginx's 10.
 */
internal const val BACKGROUND_PING_MS = 120_000L

/**
 * The relay answers a ping at once; a socket that hasn't answered within this long is dead. As
 * long as OkHttp's own pings allowed (they were every 30 s): a slow uplink can take seconds.
 */
internal const val PONG_TIMEOUT_MS = 20_000L

/**
 * How long a new socket waits for the relay to accept its sign-in. The relay answers at once,
 * but the token goes up first, and some mobile uplinks stall for a while: longer than a pong's
 * wait, so a slow but working network still gets in.
 */
internal const val SIGN_IN_TIMEOUT_MS = 30_000L

/**
 * A sign-in still waiting for its answer this long is presumed stuck: the wait ends by itself
 * after [SIGN_IN_TIMEOUT_MS], so one that shows longer belongs to an app Android had paused.
 */
internal const val SIGN_IN_GRACE_MS = SIGN_IN_TIMEOUT_MS + 5_000L

/** How often to ping: see [ACTIVE_PING_MS] and [BACKGROUND_PING_MS]. */
internal fun pingIntervalMs(onScreen: Boolean, callActive: Boolean, transferActive: Boolean): Long =
    if (onScreen || callActive || transferActive) ACTIVE_PING_MS else BACKGROUND_PING_MS

/**
 * An open socket the relay has sent nothing on for this long, pinging every [pingEveryMs], is
 * presumed dead: a live one answers every ping within [PONG_TIMEOUT_MS] (and one that doesn't
 * is closed by then); the second [PONG_TIMEOUT_MS] is room for a timer that fires late. A frozen
 * app's socket is quiet that long, and so is one on a network route that went away.
 */
internal fun quietLimitMs(pingEveryMs: Long): Long = pingEveryMs + 2 * PONG_TIMEOUT_MS

/** The quiet limit on screen: [quietLimitMs] of [ACTIVE_PING_MS]. */
internal const val QUIET_MS = ACTIVE_PING_MS + 2 * PONG_TIMEOUT_MS

/** Whether a screen may skip its poll: see [WebSocketClient.isLive]. */
internal fun socketIsLive(state: SocketState, sinceFrameMs: Long, quietMs: Long = QUIET_MS): Boolean =
    state == SocketState.OPEN && sinceFrameMs <= quietMs

/**
 * Whether [WebSocketClient.connectUnlessWorking] should replace the current connection: always
 * while waiting out a retry delay, a connect that has taken over [CONNECT_GRACE_MS], a sign-in
 * unanswered for over [signInGraceMs], and an open socket that has been quiet for over [quietMs].
 */
internal fun shouldReconnect(
    state: SocketState,
    sinceStateMs: Long,
    sinceFrameMs: Long,
    quietMs: Long = QUIET_MS,
    signInGraceMs: Long = CONNECT_GRACE_MS,
): Boolean = when (state) {
    SocketState.IDLE -> true
    SocketState.CONNECTING -> sinceStateMs > CONNECT_GRACE_MS
    // The answer may take half a minute on a stalled uplink. For a push that is waited for
    // ([SIGN_IN_GRACE_MS]): restarting at 10 s threw away a sign-in that was about to be
    // answered, each time a push came. Coming on screen still tries afresh after 10 s.
    SocketState.SIGNING_IN -> sinceStateMs > signInGraceMs
    SocketState.OPEN -> sinceFrameMs > quietMs
}

/**
 * How long a socket that a push (or a start in the background) opened stays after it signed in:
 * time for what the relay kept for this phone (a call's signals) to arrive and be taken.
 */
internal const val WAKE_LINGER_MS = 6_000L

/**
 * How long such a socket may take, from when it started connecting, before it's given up: one
 * full try (5 s to connect, [SIGN_IN_TIMEOUT_MS] for the relay's answer, and a margin for TLS
 * and signing the token). A relay that is restarting gets a few quick tries within it. A push
 * that finds the socket between tries, or stuck, starts a new connection, with its own time.
 */
internal const val WAKE_SIGN_IN_MS = 5_000L + SIGN_IN_TIMEOUT_MS + 5_000L

/**
 * How long a socket that nothing keeps (Sotto off screen, no background connection, no call, no
 * transfer) must still be left alone; 0: close it now.
 *
 * - Not connecting at all ([trying] false): nothing to wait for.
 * - Signed in ([signedInForMs], null when not): until the session is [lingerMs] old.
 * - Still connecting, or between tries: until it has been at it for [signInMs] ([tryingForMs]).
 *
 * The socket used to be closed 2 s after the app's start, whatever it was doing. A push that
 * started the app for a call then lost the call whenever connecting and signing in took longer
 * (a slow network, a busy relay): the relay hands a call over only once the socket has signed
 * in, and nothing connected again. On the relay about 1 app start in 20 ended that way.
 */
internal fun closeWaitMs(
    trying: Boolean,
    signedInForMs: Long?,
    tryingForMs: Long,
    lingerMs: Long = WAKE_LINGER_MS,
    signInMs: Long = WAKE_SIGN_IN_MS,
): Long = when {
    !trying -> 0
    signedInForMs != null -> (lingerMs - signedInForMs).coerceAtLeast(0)
    else -> (signInMs - tryingForMs).coerceAtLeast(0)
}

/**
 * How long a push's work may still take; 0 when none is under way. [sincePushMs]: since the last
 * push whose work isn't over (null: none).
 *
 * - No connection is being made or open ([trying] false): nothing left to wait for.
 * - Signed in ([signedInForMs]): until the session has been open for [lingerMs] after the push
 *   (a session the push found open gets that time from the push): what the relay kept for the
 *   phone comes right after the sign-in.
 * - Still connecting: [signInMs] from the push, or from a later start of the connection (it moved
 *   to another network), but never more than twice [signInMs] after the push.
 * - Twice [signInMs] and [lingerMs] after the push it is over in any case.
 */
internal fun pushWorkLeft(
    trying: Boolean,
    sincePushMs: Long?,
    signedInForMs: Long?,
    tryingForMs: Long,
    lingerMs: Long = WAKE_LINGER_MS,
    signInMs: Long = WAKE_SIGN_IN_MS,
): Long = when {
    sincePushMs == null || !trying -> 0
    // A push this old is over whatever became of it (it came while the phone had no network,
    // say): a connection made much later isn't its work.
    sincePushMs >= 2 * signInMs + lingerMs -> 0
    signedInForMs != null -> (lingerMs - minOf(signedInForMs, sincePushMs)).coerceAtLeast(0)
    else -> minOf(signInMs - minOf(tryingForMs, sincePushMs), 2 * signInMs - sincePushMs).coerceAtLeast(0)
}

/**
 * A call's push that finds the socket open replaces it if the relay hasn't spoken on it for this
 * long (WebSocketClient.connectForWake). Short: a working socket hears from the relay at its
 * sign-in and at every ping, and one that just signed in must be left to take what the relay
 * kept; long enough that a socket in that state isn't cut off mid-delivery.
 */
internal const val CALL_PUSH_QUIET_MS = 5_000L

/**
 * Every call signal type the relay forwards (server/app/services/call_signals.py). Anything
 * missing here is dropped unread: 0.7.10's call_verify was, so the code to compare never
 * appeared. WebSocketCallSignalsTest keeps the two lists the same.
 */
internal val CALL_SIGNAL_TYPES = setOf(
    "call_offer", "call_answer", "call_ice_candidate",
    "call_hangup", "call_busy", "call_reject", "call_ringing", "call_ice_restart",
    "call_verify", "group_ring", "group_call",
)

/**
 * Whether the reconnect backoff starts over after a session ends: only one that signed in and
 * lasted [stableMs] (30 s), or any during a call (its signals need quick retries). Before, every
 * sign-in started it over, so a socket that dropped after a few seconds reconnected every few
 * seconds (0.7.29, a shaky Wi-Fi).
 */
internal fun backoffStartsOver(signedInAt: Long, now: Long, callActive: Boolean, stableMs: Long = 30_000L): Boolean =
    signedInAt > 0 && (callActive || now - signedInAt >= stableMs)
