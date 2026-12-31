package com.sotto.app.call

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import com.sotto.app.BuildConfig
import com.sotto.app.R
import com.sotto.app.connection.DefaultNetworkMonitor
import com.sotto.app.connection.PushConditions
import com.sotto.app.connection.PushNetwork
import com.sotto.app.crypto.KeyManager
import com.sotto.app.crypto.PqcProvider
import com.sotto.app.crypto.lengthPrefixed
import com.sotto.app.data.local.dao.ConversationDao
import com.sotto.app.data.local.dao.MessageDao
import com.sotto.app.data.local.entity.ConversationEntity
import com.sotto.app.data.local.entity.MessageEntity
import com.sotto.app.data.remote.ApiHttpException
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.WebSocketClient
import com.sotto.app.data.remote.dto.CallSignalDto
import com.sotto.app.data.remote.dto.CallSignalRequest
import com.sotto.app.data.remote.dto.IceServerDto
import com.sotto.app.domain.model.CallDirection
import com.sotto.app.domain.model.CallPath
import com.sotto.app.domain.model.CallState
import com.sotto.app.domain.model.CallStatus
import com.sotto.app.domain.model.CallVerifyState
import com.sotto.app.domain.model.MessageState
import com.sotto.app.domain.repository.CryptoEngine
import com.sotto.app.domain.repository.SessionKeys
import com.sotto.app.domain.repository.SettingsRepository
import com.sotto.app.notification.ChatNotificationManager
import com.sotto.app.ui.text.UiText
import com.sotto.app.ui.text.resolve
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import com.sotto.app.call.group.groupCallState
import com.sotto.app.call.group.groupEndStatus
import com.sotto.app.call.group.recordsGroupCall
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

@Singleton
class CallManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val apiService: ApiService,
    private val keyManager: KeyManager,
    private val cryptoEngine: CryptoEngine,
    private val classicalKeyAgreement: com.sotto.app.crypto.ClassicalKeyAgreement,
    private val pqcProvider: PqcProvider,
    private val webSocketClient: WebSocketClient,
    private val contactDao: com.sotto.app.data.local.dao.ContactDao,
    private val messageDao: MessageDao,
    private val conversationDao: ConversationDao,
    private val notificationManager: ChatNotificationManager,
    private val keyVerifier: com.sotto.app.crypto.ContactKeyVerifier,
    private val callNotifier: CallNotifier,
    private val blockedUserDao: com.sotto.app.data.local.dao.BlockedUserDao,
    private val networkMonitor: DefaultNetworkMonitor,
    private val settingsRepository: SettingsRepository,
    private val ringer: IncomingRinger,
    private val inPersonVerifier: com.sotto.app.crypto.InPersonVerifier,
    private val deliveryLog: com.sotto.app.connection.DeliveryLog,
    /** Sends the notice of a call that never rang on the other phone (#126). */
    private val messages: javax.inject.Provider<com.sotto.app.domain.repository.MessageRepository>,
    /** The signals that end a call, kept on disk until the relay has them. */
    private val owedEndSignals: OwedEndSignals,
    private val groupCalls: com.sotto.app.call.group.GroupCalls,
    private val groupDao: com.sotto.app.data.local.dao.GroupDao,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Comparing a code in the current call (ADR-31); guarded by [verifyMutex]. */
    private var verification: CallVerification? = null
    private val verifyMutex = Mutex()

    init {
        groupCalls.attach(GroupHost())
        scope.launch {
            webSocketClient.incomingCallSignals.collect { signal ->
                handleIncomingSignal(signal)
            }
        }
        // Mirror the call into system UI: ring for incoming calls even while the
        // app is in the background, and keep a microphone foreground service for
        // the whole call so audio keeps working with the screen off.
        scope.launch {
            _callState.collect { reflectInSystemUi(it) }
        }
        // The screen goes off at the ear, so a cheek can't press the call's buttons.
        scope.launch {
            val screenLock = EarScreenLock(context)
            _callState.map { screenOffAtEar(it) }.distinctUntilChanged().collect { screenLock.set(it) }
        }
        // What the app owed when it ended last time (a hangup it had no time to send), and what
        // failed to go out since: tried as the app starts, and again whenever the relay socket
        // connects or a network comes back, as long as it's still worth sending.
        scope.launch { sendOwedEndSignals() }
        scope.launch { groupCalls.sendOwedEnds() }
        scope.launch {
            merge(
                webSocketClient.connected.filter { it },
                networkMonitor.defaultNetwork.filter { it != null },
            ).collect { sendOwedEndSignals() }
        }
    }

    /**
     * Stops everything this object has running. The app never does (a call manager lives as long
     * as its process): for a test that made one, so nothing of it runs on into the next test.
     */
    @androidx.annotation.VisibleForTesting
    internal fun stop() = scope.cancel()

    private var callServiceRunning = false

    private fun reflectInSystemUi(state: CallState?) {
        val ringingIn = state != null && state.direction == CallDirection.INCOMING &&
            state.status == CallStatus.RINGING
        if (ringingIn) ringer.start() else ringer.stop()

        // Start the service once per call, from the first ring of an incoming one: it keeps
        // the app awake in the background while the call rings. It follows the call state
        // itself (updates its notification, stops when the call ends).
        val live = state != null && state.status !in TERMINAL_STATUSES
        _live.value = live
        if (live && !callServiceRunning) {
            callServiceRunning = startCallService()
        } else if (!live) {
            callServiceRunning = false
        }
        // The service shows the ringing notification itself; posting it here too keeps the
        // call visible if Android refused the service (the service adopts the same one).
        if (ringingIn) callNotifier.showIncoming(state!!) else callNotifier.cancelIncoming()
    }

    /**
     * The call's service again, e.g. from the call screen: in the foreground, Android lets
     * it take the microphone, which it may have refused while the call rang in the background.
     */
    fun refreshCallService() {
        val state = _callState.value ?: return
        if (state.status in TERMINAL_STATUSES) return
        callServiceRunning = startCallService()
    }

    /**
     * An outgoing or accepted call starts from the app on screen; an incoming one may ring
     * in the background, where Android allows starting it after a high-priority push or
     * while another foreground service runs. If Android refuses, the call goes on without.
     */
    private fun startCallService(): Boolean = try {
        androidx.core.content.ContextCompat.startForegroundService(
            context, android.content.Intent(context, CallService::class.java),
        )
        true
    } catch (e: Exception) {
        logWarn("Could not start call service: ${e.message}")
        false
    }

    /**
     * Call id the user accepted from the notification. Observable: the call screen
     * may already be showing (it opens as soon as a call rings), so it must react
     * when the request arrives, not only when it is first composed.
     */
    private val _autoAcceptRequest = MutableStateFlow<String?>(null)
    val autoAcceptRequest: StateFlow<String?> = _autoAcceptRequest.asStateFlow()

    fun requestAutoAccept(callId: String) {
        _autoAcceptRequest.value = callId
    }

    /** True once if the ringing call was accepted from its notification. */
    fun consumeAutoAccept(): Boolean {
        val id = _autoAcceptRequest.value ?: return false
        _autoAcceptRequest.value = null
        val st = _callState.value
        return st != null && st.callId == id && st.direction == CallDirection.INCOMING &&
            st.status == CallStatus.RINGING
    }
    private val json = CallPayloadJson

    private var webRtcEngine: WebRtcEngine? = null

    /**
     * The connection side of one call. Created with the call's state and dropped by
     * endCall(); used on the main thread only. WebRTC callbacks of an engine that belongs
     * to an earlier call find another (or no) link and are ignored.
     */
    private class CallLink(val callId: String, val isCaller: Boolean) {
        /** Don't restart over the initial offer/answer. Remember a network switch while it finishes. */
        var initialExchangeDone = false
        var setupRestartNeeded = false
        /** Caller: true once the offer reached the relay, false if it didn't; null until it is sent. */
        var offerOut: CompletableDeferred<Boolean>? = null
        /**
         * Caller: a signal of this call came from the phone called (ringing, answer, busy …): it had
         * the offer. A call over without one never rang there, and that phone is told (#126).
         */
        var peerReached = false
        /** The peer was a contact before this call, one the user added or accepted; null until looked at. */
        var peerTrusted: Boolean? = null
        /** Caller: [initiateCall]'s, until it has run: the user called them, which accepts them. */
        var onOffering: (() -> Unit)? = null
        /** Caller: the offer proposed a direct call. */
        var directOffered = false
        /** Caller: the sound level its offer asked for ([CallQuality]). */
        var qualityOffered = CallQuality.STANDARD
        /** The call's agreed sound level: the lower of the two phones' ([agreedQuality]). */
        var quality = CallQuality.STANDARD
        /** This side shows the peer its addresses: both agreed to a direct call (or debug, no relay). */
        var direct = false
        /** The relay offered TURN for this call. */
        var hasTurn = false
        /** This side may show its addresses during the call: it agreed, or proposed and may switch. */
        var mayGoDirect = false
        /** Hosts of the relay's TURN servers, to tell a relayed path from a direct one. */
        var turnHosts: Set<String> = emptySet()
        /**
         * The other phone's local-network addresses, from the host candidates it sent: what a direct
         * Wi-Fi link (TDLS) would be set up with. The selected pair can't tell: WebRTC hides the
         * address of a peer-reflexive remote candidate. Never logged.
         */
        val peerLanAddresses: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        /** The ICE servers in use; TURN credentials are renewed through ICE restarts. */
        var iceServers: List<IceServerDto> = emptyList()
        /** How long the TURN credentials last from when they were fetched; times their renewal. */
        var turnLifetimeSec: Long = DEFAULT_TURN_LIFETIME_S
        /** The peer's capabilities, from its offer or answer ([CAPS_ICE_RESTART]). */
        var peerCaps = 0
        /** The peer's ICE candidates, applied in the right restart generation. */
        val gate = IceCandidateGate(MAX_PENDING_ICE_CANDIDATES)
        val restarts = RestartNegotiator(isCaller)
        /** The restart generation our new local candidates belong to. */
        var localGen = 0
        /** Caller: our non-relay candidates sent since the call went direct. */
        var directCandidatesSent = 0
        /** Caller: its one-time keys for the call's audio, from the offer to the answer ([FreshCallKeys]). */
        var freshKeys: FreshCallKeys.Pending? = null
        /** Orders the SDP steps of restarts: they suspend, and signals arrive meanwhile. */
        val sdpMutex = Mutex()
        /** The connection's loss: whether it is suspected (the work to get it back runs) and said ([ConnectionLoss]). */
        val loss = ConnectionLoss()
        /** What put the connection under suspicion, this time, for the log. */
        val lossReasons = LinkedHashSet<String>()
        /** Ends the call if a lost connection isn't back in time. */
        var lossJob: Job? = null
        /** Says the loss once ICE has reported it for long enough ([LOSS_SHOWN_AFTER_ICE_MS]). */
        var showLossJob: Job? = null
        /** While a loss is suspected: reads whether the other phone is still heard (listenForLoss). */
        var listenJob: Job? = null
        /** When audio last arrived from the other phone: watchPeer's readings, and those asked for while a loss is suspected. */
        var audioWatch: PeerAudioWatch? = null
        /** Follows the phone's default network during the call. */
        var networkJob: Job? = null
        /** Caller: waits to restart ICE (grace period, fresh relay socket). */
        var restartTimer: Job? = null
        /** Caller: sends an unanswered restart offer again. */
        var retransmitJob: Job? = null
        /** Callee: asks the caller to restart while the connection is lost. */
        var requestJob: Job? = null
        /** Renews the TURN credentials before they expire. */
        var credentialJob: Job? = null
        /** Caller: checks that going direct released direct candidates. */
        var directCheckJob: Job? = null
        /** Logs how the direct attempts fared when a direct call runs over the relay. */
        var pairLogJob: Job? = null
        /** Logs the audio bitrate once, a little after the call connects, then the voice's level. */
        var audioLogJob: Job? = null
        /** Watches that audio keeps arriving from the other phone (watchPeer). */
        var peerWatchJob: Job? = null
        /** The path the call last took ([CallPath]), to notice a direct one lost. */
        var lastPath: CallPath? = null
        /** Logs what the direct pairs' checks did when a direct path was lost. */
        var directLossLogJob: Job? = null
        /** Follows the relay socket: a fresh one gets what may have gone into the dead one. */
        var sessionJob: Job? = null
        /** Beeps while the connection is lost. */
        var toneJob: Job? = null
        /** After our own network changed: ends the suspicion once ICE says connected and the other phone is heard (watchForRecovery). */
        var recoveryJob: Job? = null
        /** Says the network is gone, unless another one takes over at once (watchNetwork). */
        var networkGoneJob: Job? = null
        /**
         * After a move to mobile data: looks whether the call carries on, and restarts ICE if not
         * (onOwnNetworkChange). While it runs, nothing else asks for a restart unless ICE reports a loss.
         */
        var carryOnJob: Job? = null
        /** The network the phone was on when last looked: at the start, and at each change. */
        var network = PushNetwork.UNKNOWN

        fun cancel() {
            freshKeys?.wipe()
            freshKeys = null
            for (job in listOf(lossJob, showLossJob, listenJob, networkJob, restartTimer, retransmitJob, requestJob, credentialJob, directCheckJob, pairLogJob, audioLogJob, directLossLogJob, sessionJob, toneJob, recoveryJob, peerWatchJob, networkGoneJob, carryOnJob)) {
                job?.cancel()
            }
            showLossJob = null
            listenJob = null
            recoveryJob = null
            networkGoneJob = null
            carryOnJob = null
            peerWatchJob = null
            audioLogJob = null
            directLossLogJob = null
            pairLogJob = null
            sessionJob = null
            toneJob = null
            lossJob = null
            networkJob = null
            restartTimer = null
            retransmitJob = null
            requestJob = null
            credentialJob = null
            directCheckJob = null
        }
    }

    @Volatile
    private var link: CallLink? = null
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null

    private val _callState = MutableStateFlow<CallState?>(null)
    val callState: StateFlow<CallState?> = _callState.asStateFlow()

    private val signalMutex = kotlinx.coroutines.sync.Mutex()
    private val sessionKeyMutex = kotlinx.coroutines.sync.Mutex()
    private var ringingTimeoutJob: Job? = null
    private val timeoutLock = Any()
    /** Per-call cache of derived session keys — cleared in endCall(). */
    private val _callSessionKeys = ConcurrentHashMap<String, SessionKeys>()
    /** Fingerprints of our and the peer's keys that [_callSessionKeys] were made from. */
    private val _callFingerprints = ConcurrentHashMap<String, Pair<ByteArray, ByteArray>>()
    /** Track seen signal signatures with timestamps to reject replays.
     *  Entries survive endCall() and are evicted after [SIGNATURE_TTL_MS].
     *  Insertion order (accessOrder=false) so time-based eviction is correct. */
    private val seenSignalSignatures = LinkedHashMap<String, Long>(64, 0.75f, false)
    /**
     * Verified ICE candidates that arrived before their call_offer, keyed by
     * "sender|callId". The caller sends candidates while the offer is still in
     * flight and signals are verified concurrently, so the offer often loses the
     * race; dropping them cost the callee the caller's candidates. Guarded by
     * [signalMutex].
     */
    private val earlyIceCandidates = LinkedHashMap<String, Pair<Long, MutableList<CallSignalDto>>>()
    /** Reconnects of calls this phone no longer has, answered with a hangup (per sender); guarded by [signalMutex]. */
    private val endedCallAnswered = EndedCallAnswers()
    /** Calls ("sender|callId") hung up before their offer was seen, so a late
     *  offer doesn't ring for a call that is already over. Guarded by [signalMutex]. */
    private val callsEndedBeforeOffer = LinkedHashMap<String, Long>()
    /** One missed call at a time is checked against the chat and recorded (handleIncomingSignal). */
    private val missedCallLock = kotlinx.coroutines.sync.Mutex()
    /**
     * Calls ("sender|callId") their caller told us never rang here (recordMissedCallNotice), so an
     * offer of theirs that comes after doesn't ring. Apart from [callsEndedBeforeOffer]: many
     * notices at once mustn't push real early hangups out. Guarded by [signalMutex].
     */
    private val callsToldMissed = LinkedHashMap<String, Long>()

    /**
     * Calls that didn't ring here, as the user hasn't accepted the caller: per caller the newest
     * one's id, and when it came. The caller still hears it ring. Guarded by [signalMutex].
     */
    private val unacceptedCalls = LinkedHashMap<String, Pair<String, Long>>()
    /** Calls that ended here and whose history entry is being written ([endCall]): a notice leaves them to it. */
    private val callsBeingRecorded: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** When a contact's missing ML-DSA key was last looked up (sender id → ms), for call signals. */
    private val mlDsaLookups = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** One such lookup at a time per sender (see handleIncomingSignal). */
    private val mlDsaLookupLocks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()
    /**
     * The turn of the last call signal to come: done once that signal is applied, dropped, or
     * gives its place up, and the ones before it are done. The next signal waits for it, so
     * signals are applied in the order they came although their signatures are checked side by
     * side, away from the main thread (handleIncomingSignal). Across calls and senders too: a
     * hangup and the call after it (a redial, or someone else's call) must keep their order, or
     * the call finds the one before still going and gets "busy". A signal that has to wait for
     * the relay (a key lookup) gives its place up: the others don't wait for the network, and
     * may pass it, as they could before the checks left the main thread.
     */
    private val lastSignalTurn = java.util.concurrent.atomic.AtomicReference<CompletableDeferred<Unit>?>(null)
    /** Guards [endCall] against concurrent invocation — only the first caller proceeds. */
    private val endCallGuard = AtomicBoolean(false)
    private val _callError = MutableStateFlow<UiText?>(null)
    val callError: StateFlow<UiText?> = _callError.asStateFlow()

    fun clearCallError() { _callError.value = null }

    /**
     * [onOffering]: the call's offer has gone out, or gives way to theirs. Accepting [peerId] because the user calls them
     * waits for that: a call that never went out accepts nobody, and a direct call, decided
     * before, is only for someone accepted before it.
     */
    fun initiateCall(peerId: String, peerDisplayName: String, onOffering: () -> Unit = {}) {
        // A call that just ended may still be on its end screen: calling back works anyway.
        if (_callState.value?.status?.isOver == false) {
            _callError.value = UiText.res(R.string.call_already_in_call)
            return
        }

        // "<uuid>.<send time>": the call id is covered by our signature, so the
        // relay can't change the time, and the callee rejects stale offers.
        val callId = "${UUID.randomUUID()}.${System.currentTimeMillis()}"
        val callLink = startOutgoing(callId, peerId, peerDisplayName)
        callLink.onOffering = onOffering

        scope.launch {
            // Without internet the call can't start: say so, instead of a bare "Call failed".
            if (!hasInternet()) {
                logWarn("No internet connection: not calling")
                endCall(CallStatus.NO_NETWORK, callId)
                return@launch
            }
            // The call's audio from the start, like a phone call: the calling tone and the
            // ringback play in the earpiece (or wherever the user moves the call).
            requestAudioFocusIfActive(callId)
            loopToneIfActive(callId, CallTone.CALLING)
            try {
                // Not to someone known only from a group, even with a chat that a missed call made (#246).
                val trusted = isTrustedContact(peerId) && contactDao.getByUserId(peerId)?.groupOnly == false
                callLink.peerTrusted = trusted
                callLink.directOffered = offerDirect(directCallsOn(), trusted)
                callLink.qualityOffered = qualityLevel(highQualityCallsOn())
                logDebug("Setting up WebRTC for outgoing call")
                val engine = setupWebRtc(callLink, peerId, direct = callLink.directOffered)
                val freshKeys = withContext(Dispatchers.Default) { freshCallKeys.start() }
                if (link !== callLink) {
                    freshKeys.wipe()
                    return@launch
                }
                callLink.freshKeys = freshKeys
                logDebug("Creating SDP offer")
                val sdp = engine.createOffer()
                // Not for a call hung up already: they'd see theirs declined, and no call come.
                if (link === callLink) endUnacceptedCallOf(peerId)
                if (_callState.value?.callId != callId || link !== callLink) {
                    // Ended while the offer was made: hung up, or it gave way to the peer's
                    // call when both called at once. Sent now, the peer would note a missed call.
                    // (A call hung up keeps its id on the end screen for a moment: its link is gone.)
                    logDebug("Call ended before its offer went out: not sending it")
                    return@launch
                }
                logDebug("Sending call_offer signal")
                val offer = SdpPayload(
                    sdp,
                    caps = CAPS_ICE_RESTART,
                    direct = if (callLink.directOffered) 1 else 0,
                    quality = callLink.qualityOffered,
                    fresh = freshKeys.offer,
                )
                // Set before the send: a hangup while it is on its way waits for how it went.
                val offerOut = CompletableDeferred<Boolean>().also { callLink.offerOut = it }
                var result: Boolean? = null
                try {
                    result = sendSignal(peerId, "call_offer", callId, json.encodeToString(offer))
                } finally {
                    // Out, as the relay says or their phone does (the response can get lost).
                    offerOut.complete(result != null || callLink.peerReached)
                }
                if (offerOut.await()) callLink.offering()
                // The answer can beat the HTTP response (even a lost response). Its connect
                // deadline must never be replaced by the no-answer timer.
                if (link !== callLink || _callState.value?.answered == true) return@launch
                if (result == null) {
                    logWarn("call_offer failed to send — network error")
                    endCall(if (hasInternet()) CallStatus.FAILED else CallStatus.NO_NETWORK, callId)
                    return@launch
                }
                if (result) {
                    logDebug("call_offer delivered via WebSocket — waiting for call_ringing confirmation")
                } else {
                    logDebug("call_offer buffered by server — waiting for FCM to wake recipient")
                }
                startRingingTimeout(callId)
            } catch (e: Exception) {
                if (link !== callLink) return@launch
                logError("Failed to initiate call", e)
                endCall(
                    when {
                        e is NoRelayException -> CallStatus.NO_RELAY
                        !hasInternet() -> CallStatus.NO_NETWORK
                        else -> CallStatus.FAILED
                    },
                    callId,
                )
            }
        }
    }

    private fun CallLink.offering() {
        val accept = onOffering
        onOffering = null
        accept?.invoke()
    }

    /**
     * The user calls [peerId] back, whose own call may still be going on without ringing here:
     * it is declined first. Their phone would take our offer for both calling at once, and half
     * the time wait for this phone to ring for theirs, whose offer is gone.
     */
    @androidx.annotation.VisibleForTesting
    internal suspend fun endUnacceptedCallOf(peerId: String) {
        val (theirs, came) = signalMutex.withLock { unacceptedCalls.remove(peerId) } ?: return
        if (System.currentTimeMillis() - came > RINGING_TIMEOUT_MS) return
        val declined = sendEndSignal(peerId, "call_reject", theirs)
        // On a bad connection the call goes out all the same; the decline is tried on.
        kotlinx.coroutines.withTimeoutOrNull(DECLINE_WAIT_MS) { declined.join() }
    }

    /** The call [initiateCall] starts, before anything has gone out for it. */
    private fun startOutgoing(callId: String, peerId: String, peerDisplayName: String): CallLink {
        // Reset the guard so endCall() works for this new call. A previous
        // call's delayed cleanup coroutine may not have reset it yet.
        endCallGuard.set(false)
        val callLink = CallLink(callId, isCaller = true)
        link = callLink
        _callState.value = CallState(
            callId = callId,
            peerId = peerId,
            peerDisplayName = peerDisplayName,
            direction = CallDirection.OUTGOING,
            status = CallStatus.CONNECTING,
        )
        return callLink
    }

    /** Start a test call with its offer out and return its ICE callback (no native WebRTC on the JVM). */
    @androidx.annotation.VisibleForTesting
    internal fun offerSentForTest(callId: String, peerId: String, peerDisplayName: String, trusted: Boolean? = false, onOffering: () -> Unit = {}): (PeerConnection.IceConnectionState) -> Unit {
        val callLink = startOutgoing(callId, peerId, peerDisplayName)
        callLink.peerTrusted = trusted
        callLink.onOffering = onOffering
        callLink.offerOut = CompletableDeferred(true)
        return { onIceConnectionState(callLink, it) }
    }

    /** Whether the current call's peer may get a direct call. */
    internal fun peerTrustedForTest(): Boolean? = link?.peerTrusted

    /** Whether the phone has a network that reaches the internet; a call needs one to start. */
    private fun hasInternet(): Boolean {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return true
        val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun handleIncomingSignal(signal: CallSignalDto) {
        logDebug("Incoming signal: ${signal.signalType}")
        if (signal.signalType in com.sotto.app.call.group.GroupCalls.TYPES) return groupCalls.onSignal(signal)
        // Anything about our call from the phone we call: it had the offer. Marked as it comes, on
        // the main thread, before its checks: a call ended while its ringing is still being checked
        // did ring there. It only keeps the missed-call notice (#126) from going, so a signal that
        // later fails its checks costs no more than that notice.
        link?.takeIf { it.isCaller && it.callId == signal.callId && _callState.value?.peerId == signal.senderId }
            ?.peerReached = true
        // Signals are checked side by side, but applied in the order they came: each waits for
        // the one before it ([lastSignalTurn]).
        val turn = CompletableDeferred<Unit>()
        val previousTurn = lastSignalTurn.getAndSet(turn)
        val turnPassed = AtomicBoolean(false)
        /**
         * This signal's place goes to the next one, which then waits only for the ones before
         * this. Done once it is applied or dropped, or before a key lookup (the relay may take
         * long), after which this one is applied whenever it is done. A signal that waits for
         * nothing but its checks keeps its place: a check held up holds up the ones after it, as
         * it did when they all ran on the main thread.
         */
        fun passTurn() {
            if (!turnPassed.compareAndSet(false, true)) return
            if (previousTurn == null) turn.complete(Unit) else previousTurn.invokeOnCompletion { turn.complete(Unit) }
        }
        scope.launch {
            /** Why this offer doesn't ring, for Settings > Diagnostics (other signals ring nothing). */
            fun notRung(reason: com.sotto.app.connection.CallNotRung, skewMs: Long = 0) {
                // Written away from the main thread: the first write reads the log from storage.
                if (signal.signalType == "call_offer") scope.launch(diagnosticsDispatcher) { deliveryLog.callNotRung(reason, skewMs) }
            }
            // --- Contact resolution + signature verification outside the mutex
            // so network requests don't block ICE candidate / hangup processing.
            var verifiedContact: com.sotto.app.data.local.entity.ContactEntity
            var needsPersist = false
            var hadRequest = false
            // Accepted, but their keys are stored only now, from the relay: rings, never direct.
            var keysNew = false
            var trustedCaller = false
            try {
                val localUserId = keyManager.getUserId() ?: return@launch
                // Blocked caller: ignore silently (no ringing, no busy, no missed call).
                if (blockedUserDao.isBlocked(signal.senderId)) return@launch
                if (signal.signature.isEmpty()) {
                    logWarn("Rejecting unsigned call signal from ${signal.senderId.take(8)}")
                    notRung(com.sotto.app.connection.CallNotRung.SIGNATURE)
                    return@launch
                }
                if (signal.signalType == "call_offer") {
                    hadRequest = conversationDao.getByContactId(signal.senderId)?.isApproved == false
                }
                var contact = contactDao.getByUserId(signal.senderId)
                if (contact == null) {
                    // Unknown sender — fetch their key bundle from the server
                    // for signature verification. Do NOT persist yet — only
                    // save after the signature is verified to prevent an
                    // attacker from polluting the contacts table.
                    logDebug("Contact not found locally for ${signal.senderId.take(8)}, fetching from server")
                    passTurn()
                    contact = fetchContactBundle(signal.senderId)
                    if (contact == null) {
                        logWarn("Rejecting call signal from unknown contact ${signal.senderId.take(8)} — server lookup failed")
                        notRung(com.sotto.app.connection.CallNotRung.NO_KEYS)
                        return@launch
                    }
                    logDebug("Fetched key bundle for ${signal.senderId.take(8)}")
                    needsPersist = true
                }
                val sigPayload = lengthPrefixed(signal.senderId.toByteArray(Charsets.UTF_8)) +
                    lengthPrefixed(localUserId.toByteArray(Charsets.UTF_8)) +
                    lengthPrefixed(signal.signalType.toByteArray(Charsets.UTF_8)) +
                    lengthPrefixed(signal.callId.toByteArray(Charsets.UTF_8)) +
                    lengthPrefixed(signal.encryptedPayload.toByteArray(Charsets.UTF_8)) +
                    lengthPrefixed(signal.kemCiphertext.toByteArray(Charsets.UTF_8))
                val sig = Base64.decode(signal.signature, Base64.NO_WRAP)
                // The checks take tens of milliseconds: not on the main thread (#123).
                var valid = withContext(Dispatchers.Default) { cryptoEngine.verify(sigPayload, sig, contact.publicSigningKey) }
                var newKeysUnavailable = false
                if (!valid && !needsPersist) {
                    // Known contact: the peer may have rotated keys. Accept the new
                    // keys only if they are endorsed by the ones we trust.
                    passTurn()
                    val check = keyVerifier.check(signal.senderId)
                    newKeysUnavailable = check is com.sotto.app.crypto.KeyCheck.Unavailable
                    // Also if not [rotated]: another check at the same time may have taken up the new keys.
                    if (check is com.sotto.app.crypto.KeyCheck.Known) {
                        contact = check.contact
                        val rotated = contact
                        valid = withContext(Dispatchers.Default) { cryptoEngine.verify(sigPayload, sig, rotated.publicSigningKey) }
                    }
                }
                if (!valid) {
                    logWarn("Call signal signature verification failed for ${signal.senderId.take(8)}")
                    notRung(
                        if (newKeysUnavailable) com.sotto.app.connection.CallNotRung.NO_KEYS
                        else com.sotto.app.connection.CallNotRung.SIGNATURE,
                    )
                    return@launch
                }
                // ML-DSA-65 post-quantum signature verification: REQUIRED, as for messages
                // (MessageRepositoryImpl). Allowing it to be omitted would let an attacker who
                // breaks Ed25519 bypass the hybrid auth model. A legacy contact stored without its
                // ML-DSA key gets it from a matching bundle first (ContactKeyVerifier).
                // One lookup at a time per sender, and once a minute at most: a call is dozens of
                // signals, handled at once. Those that come while it runs wait for it, then read the
                // contact it filled in (they used to skip it and be dropped).
                if (contact.pqcSigningKey.isEmpty() && !needsPersist) {
                    val lookupLock = mlDsaLookupLocks.computeIfAbsent(signal.senderId) { kotlinx.coroutines.sync.Mutex() }
                    // Another signal's lookup is running: this one waits for the relay too.
                    if (lookupLock.isLocked) passTurn()
                    lookupLock.lock()
                    try {
                        val stored = contactDao.getByUserId(signal.senderId)
                        if (stored != null && stored.pqcSigningKey.isNotEmpty()) contact = stored
                        val lastLookup = mlDsaLookups[signal.senderId]
                        if (contact.pqcSigningKey.isEmpty() &&
                            (lastLookup == null || System.currentTimeMillis() - lastLookup > ML_DSA_LOOKUP_GAP_MS)
                        ) {
                            passTurn()
                            val result = keyVerifier.check(signal.senderId)
                            if (result is com.sotto.app.crypto.KeyCheck.Known) contact = result.contact
                            // An answer counts for a minute; no answer (the relay unreachable) is
                            // tried again with the next signal.
                            if (result !is com.sotto.app.crypto.KeyCheck.Unavailable) {
                                mlDsaLookups[signal.senderId] = System.currentTimeMillis()
                            }
                        }
                    } finally {
                        lookupLock.unlock()
                    }
                }
                if (contact.pqcSigningKey.isEmpty() || signal.pqcSignature.isEmpty()) {
                    logWarn("Rejecting call signal from ${signal.senderId.take(8)} without ML-DSA")
                    // No ML-DSA key for the caller: not on the phone, and not found (or not asked for again yet).
                    notRung(
                        if (contact.pqcSigningKey.isEmpty()) com.sotto.app.connection.CallNotRung.NO_KEYS
                        else com.sotto.app.connection.CallNotRung.SIGNATURE,
                    )
                    return@launch
                }
                run {
                    try {
                        val pqcSig = Base64.decode(signal.pqcSignature, Base64.NO_WRAP)
                        val pqcKey = contact.pqcSigningKey
                        val pqcValid = withContext(Dispatchers.Default) { pqcProvider.verify(sigPayload, pqcSig, pqcKey) }
                        if (!pqcValid) {
                            logWarn("ML-DSA signature verification failed for ${signal.senderId.take(8)}")
                            notRung(com.sotto.app.connection.CallNotRung.SIGNATURE)
                            return@launch
                        }
                        logDebug("ML-DSA signature verified for ${signal.signalType} from ${signal.senderId.take(8)}")
                    } catch (e: Exception) {
                        ensureActive() // This handling was cancelled: no note. (A timeout inside it is an ERROR.)
                        logWarn("ML-DSA verification error for ${signal.senderId.take(8)}: ${e.message}")
                        notRung(com.sotto.app.connection.CallNotRung.SIGNATURE)
                        return@launch
                    }
                }
                logDebug("Signature verified for ${signal.signalType} from ${signal.senderId.take(8)}")
                val offerSkew = if (signal.signalType == "call_offer") callOfferSkew(signal.callId, System.currentTimeMillis()) else null
                if (offerSkew != null && offerSkew !in -OFFER_MAX_SKEW_MS..OFFER_MAX_SKEW_MS) {
                    // A replayed old offer (the relay can store and resend signed
                    // signals; the in-memory duplicate cache is gone after a restart),
                    // or the caller's clock is further off than the relay allows: don't ring for it.
                    logWarn("Rejecting stale call offer from ${signal.senderId.take(8)}")
                    notRung(com.sotto.app.connection.CallNotRung.CLOCK, offerSkew)
                    return@launch
                }
                if (signal.signalType == "call_offer") {
                    // Only someone the user added or accepted rings (#255).
                    trustedCaller = isTrustedPeer(
                        existedBeforeCall = !needsPersist,
                        verified = contact.verified,
                        conversationApproved = conversationDao.getByContactId(signal.senderId)?.isApproved == true,
                    )
                }
                verifiedContact = contact
            } catch (e: Exception) {
                ensureActive() // This handling was cancelled: no note. (A timeout inside it is an ERROR.)
                logError("Failed to verify signal: ${signal.signalType}", e)
                notRung(com.sotto.app.connection.CallNotRung.ERROR)
                return@launch
            }

            // Applied in the order the signals came: an offer's ICE candidates and hangup, or the
            // next call, are checked alongside it and may be done first. (One that gave its place
            // up for a lookup still waits for those before it; the ones after it don't wait.)
            previousTurn?.join()
            try {
                if (needsPersist) {
                    // Stored since their keys were looked up (the user added them, say): only a call
                    // signed with those keys is theirs. The relay chose the ones looked up.
                    contactDao.getByUserId(signal.senderId)?.let { stored ->
                        if (!stored.publicSigningKey.contentEquals(verifiedContact.publicSigningKey) ||
                            !stored.pqcSigningKey.contentEquals(verifiedContact.pqcSigningKey)
                        ) {
                            logWarn("Rejecting call signal from ${signal.senderId.take(8)}: not signed with the keys stored meanwhile")
                            notRung(com.sotto.app.connection.CallNotRung.SIGNATURE)
                            return@launch
                        }
                        verifiedContact = stored
                        needsPersist = false
                    }
                    // A request can be there without a contact (a first message that couldn't be
                    // read), and so can the chat the user made of it.
                    if (needsPersist && signal.signalType == "call_offer" &&
                        conversationDao.getByContactId(signal.senderId)?.isApproved == true
                    ) {
                        contactDao.upsert(verifiedContact)
                        needsPersist = false
                        keysNew = true
                    }
                }
                // The checks can take a while (a key lookup): the user may have added or accepted them meanwhile.
                if (signal.signalType == "call_offer" && !trustedCaller) trustedCaller = isTrustedContact(signal.senderId)
            } catch (e: Exception) {
                ensureActive() // This handling was cancelled: no note. (A timeout inside it is an ERROR.)
                logError("Failed to look at the caller again: ${signal.signalType}", e)
                notRung(com.sotto.app.connection.CallNotRung.ERROR)
                return@launch
            }

            // --- Replay check + lightweight validation under the mutex (no I/O).
            var earlyCandidatesForOffer: List<CallSignalDto> = emptyList()
            var missedCallToRecord: CallState? = null
            /** A call going on from someone the user hasn't accepted: it doesn't ring here, and they aren't told. */
            var unaccepted = false
            var verdict = OfferVerdict.RING
            /** Our own outgoing call, dropped for the peer's when both called at once. */
            var droppedCallId: String? = null
            signalMutex.withLock {
                // Reject replayed signals (same signature = same signal)
                val now = System.currentTimeMillis()
                // Evict expired entries via iterator to avoid ConcurrentModificationException.
                // Oldest first (insertion order): the first one still fresh ends the sweep.
                val iter = seenSignalSignatures.entries.iterator()
                while (iter.hasNext()) {
                    if (now - iter.next().value > SIGNATURE_TTL_MS) iter.remove() else break
                }
                // Key by the decoded bytes: the Base64 decoder ignores junk characters,
                // so the raw string could be varied to bypass the cache.
                val sigKey = try {
                    Base64.encodeToString(Base64.decode(signal.signature, Base64.NO_WRAP), Base64.NO_WRAP)
                } catch (_: Exception) {
                    return@launch
                }
                if (seenSignalSignatures.containsKey(sigKey)) {
                    logDebug("Rejecting replayed call signal")
                    return@launch
                }
                seenSignalSignatures[sigKey] = now
                while (seenSignalSignatures.size > MAX_SEEN_SIGNATURES) {
                    seenSignalSignatures.remove(seenSignalSignatures.keys.first())
                }
                earlyIceCandidates.entries.removeAll { now - it.value.first > EARLY_SIGNAL_TTL_MS }
                callsEndedBeforeOffer.entries.removeAll { now - it.value > EARLY_HANGUP_TTL_MS }
                callsToldMissed.entries.removeAll { now - it.value > EARLY_HANGUP_TTL_MS }
                val earlyKey = "${signal.senderId}|${signal.callId}"
                when (signal.signalType) {
                    "call_offer" -> {
                        // Its hangup came first, or with it in a delivery from the relay (marked
                        // ended), or its caller told us it never rang (#126): a missed call,
                        // without ringing for it. Both marks go (either is enough).
                        val endedEarly = callsEndedBeforeOffer.remove(earlyKey) != null
                        val toldMissed = callsToldMissed.remove(earlyKey) != null
                        val over = endedEarly || toldMissed || signal.ended
                        // Unless the user is calling them just now (they can, from the request):
                        // then both phones must settle on one of the two calls, as below.
                        val calledByUs = offerVerdict(_callState.value, signal.senderId, signal.callId)
                            .let { it == OfferVerdict.TAKE_THEIRS || it == OfferVerdict.KEEP_OURS }
                        if (over || !trustedCaller && !calledByUs) {
                            unaccepted = !over
                            if (unaccepted) {
                                unacceptedCalls.remove(signal.senderId)
                                unacceptedCalls[signal.senderId] = signal.callId to now
                                while (unacceptedCalls.size > MAX_EARLY_CALLS) unacceptedCalls.remove(unacceptedCalls.keys.first())
                            }
                            logDebug(
                                if (unaccepted) "Not ringing for someone the user hasn't accepted"
                                else if (toldMissed && !endedEarly && !signal.ended) "Ignoring offer for a call its caller told us never rang here"
                                else "Ignoring offer for a call the caller already hung up",
                            )
                            earlyIceCandidates.remove(earlyKey)
                            missedCallToRecord = CallState(
                                callId = signal.callId,
                                peerId = signal.senderId,
                                peerDisplayName = verifiedContact.displayName,
                                direction = CallDirection.INCOMING,
                                status = CallStatus.ENDED,
                            )
                        } else if (
                            offerVerdict(_callState.value, signal.senderId, signal.callId)
                                .also { verdict = it }
                                .let { it == OfferVerdict.BUSY || it == OfferVerdict.KEEP_OURS }
                        ) {
                            // Busy (answered outside the mutex), or both called at once and
                            // the peer drops theirs for ours: nothing to do for this offer.
                        } else {
                            // Calling them accepted them: for a direct call it counts what they were before.
                            var trustedBefore = true
                            if (verdict == OfferVerdict.TAKE_THEIRS) {
                                // Not looked at yet: nobody was accepted by our call yet either.
                                trustedBefore = link?.peerTrusted != false
                                link?.offering()
                                // Both called at once and ours gives way: it ends without a
                                // trace (no "call failed"), and this one rings instead.
                                val ours = _callState.value!!
                                logInfo("Both called at once: ringing for their call instead of ours")
                                endCall(CallStatus.ENDED, ours.callId, record = false)
                                droppedCallId = ours.callId
                            }
                            // Reset the guard for this new inbound call
                            endCallGuard.set(false)
                            val displayName = verifiedContact.displayName
                            // Up to 0.10.3 a missed call gave a group's stranger a chat that counts
                            // as accepted (#246): still nobody the user chose.
                            val chosen = trustedCaller && !verifiedContact.groupOnly && !keysNew
                            link = CallLink(signal.callId, isCaller = false).also { it.peerTrusted = chosen && trustedBefore }
                            _callState.value = CallState(
                                callId = signal.callId,
                                peerId = signal.senderId,
                                peerDisplayName = displayName,
                                direction = CallDirection.INCOMING,
                                status = CallStatus.RINGING,
                                fromTrusted = chosen,
                            )
                            _pendingOfferPayload = signal.encryptedPayload
                            earlyCandidatesForOffer = earlyIceCandidates.remove(earlyKey)?.second.orEmpty()
                            // Store KEM ciphertext for hybrid PQC key agreement
                            if (signal.kemCiphertext.isNotEmpty()) {
                                _pendingInboundKemCiphertext = Base64.decode(signal.kemCiphertext, Base64.NO_WRAP)
                            }
                        }
                    }
                    "call_answer" -> {
                        val state = _callState.value
                        if (state == null || signal.senderId != state.peerId || signal.callId != state.callId) {
                            logWarn("Ignoring answer: no matching active call")
                            return@launch
                        }
                        if (state.status in TERMINAL_STATUSES) {
                            logDebug("Ignoring call_answer: call already ended")
                            return@launch
                        }
                        if (state.direction != CallDirection.OUTGOING || link?.callId != state.callId || state.answered) {
                            // A repeated answer would put a connected call back to connecting,
                            // and applying it again fails: that used to end the call.
                            logDebug("Ignoring call_answer: call already answered")
                            return@launch
                        }
                        callSounds.stopLoop()
                        _callState.value = state.copy(status = CallStatus.CONNECTING, answered = true)
                        // Answered: the no-answer timeout no longer applies (it would
                        // hang up a call answered just before it fired).
                        startConnectTimeout(state.callId)
                    }
                    "call_ice_candidate" -> {
                        val state = _callState.value
                        if (state == null || signal.senderId != state.peerId || signal.callId != state.callId) {
                            if (state?.callId != signal.callId) {
                                stashEarlyIceCandidate(earlyKey, signal, now)
                            } else {
                                logDebug("Ignoring ICE candidate: no matching active call")
                            }
                            return@launch
                        }
                    }
                    "call_ringing" -> {
                        val state = _callState.value
                        if (state == null || signal.senderId != state.peerId || signal.callId != state.callId) {
                            logDebug("Ignoring call_ringing: no matching active call")
                            return@launch
                        }
                        if (state.direction == CallDirection.OUTGOING && state.status == CallStatus.CONNECTING && !state.answered) {
                            _callState.value = state.copy(status = CallStatus.RINGING)
                            loopToneIfActive(state.callId, CallTone.RINGBACK)
                            logDebug("Peer confirmed ringing")
                        }
                        return@launch
                    }
                    "call_ice_restart", "call_verify" -> {
                        val state = _callState.value
                        if (state == null || signal.senderId != state.peerId || signal.callId != state.callId ||
                            state.status in TERMINAL_STATUSES
                        ) {
                            // The other phone is trying to get a call back that this one no
                            // longer has: say it's over, or it keeps trying for a minute.
                            // Only to a contact (a reconnect comes from someone this phone had a
                            // call with), and once in a while per sender: anyone could send made-up
                            // calls' reconnects, and each answer is a signed request to the relay.
                            val ours = state != null && state.callId == signal.callId
                            if (signal.signalType == "call_ice_restart" && !needsPersist &&
                                (!ours || (signal.senderId == state?.peerId && state.status in TERMINAL_STATUSES)) &&
                                endedCallAnswered.answerDue(signal.senderId, now)
                            ) {
                                logInfo("The other phone is reconnecting a call this one doesn't have: telling it the call is over")
                                scope.launch { sendSignal(signal.senderId, "call_hangup", signal.callId, "") }
                            }
                            logDebug("Ignoring ${signal.signalType}: no matching active call")
                            return@launch
                        }
                    }
                    "call_hangup", "call_reject", "call_busy" -> {
                        if (unacceptedCalls[signal.senderId]?.first == signal.callId) unacceptedCalls.remove(signal.senderId)
                        val state = _callState.value
                        if (state == null || signal.senderId != state.peerId || signal.callId != state.callId) {
                            if (signal.signalType == "call_hangup" && state?.group != null && state.callId == signal.callId) {
                                groupCalls.onHangup(signal.senderId, signal.callId)
                                return@launch
                            }
                            if (signal.signalType == "call_hangup" && state?.callId != signal.callId) {
                                // Or a group's ring that isn't shown yet.
                                groupCalls.onHangup(signal.senderId, signal.callId)
                                // Possibly overtook its own offer (offline buffer flush,
                                // concurrent verification): remember it for that offer.
                                callsEndedBeforeOffer[earlyKey] = now
                                earlyIceCandidates.remove(earlyKey)
                                while (callsEndedBeforeOffer.size > MAX_EARLY_CALLS) {
                                    callsEndedBeforeOffer.remove(callsEndedBeforeOffer.keys.first())
                                }
                            }
                            logDebug("Ignoring ${signal.signalType}: no matching active call")
                            return@launch
                        }
                        when (signal.signalType) {
                            "call_hangup" -> endCall(CallStatus.ENDED, signal.callId)
                            "call_reject" -> endCall(CallStatus.REJECTED, signal.callId)
                            "call_busy" -> endCall(CallStatus.BUSY, signal.callId)
                        }
                        return@launch
                    }
                }
            } // signalMutex
            passTurn() // (Unless it gave its place up before a lookup.)

            // --- Heavy processing outside the mutex (network I/O, decrypt, WebRTC)
            try {
                when (signal.signalType) {
                    "call_offer" -> {
                        // Ours gave way to theirs: tell them, so the offer of ours they got
                        // can't ring later (once their call is over, say).
                        droppedCallId?.let { sendEndSignal(signal.senderId, "call_hangup", it).join() }
                        if (missedCallToRecord != null) {
                            // Not twice: after a restart the replay check has forgotten the call,
                            // and the relay may hand its offer and hangup over again.
                            // Checked and recorded under one lock: two deliveries of it can't both pass.
                            missedCallLock.withLock {
                                if (messageDao.getById("call-${missedCallToRecord!!.callId}") == null) {
                                    recordCallEvent(
                                        missedCallToRecord!!, CallStatus.ENDED,
                                        stranger = verifiedContact.takeIf { needsPersist }, hadRequest = hadRequest,
                                    )
                                }
                            }
                            // For them it rings and nobody picks up. Blocked meanwhile: no sign of us.
                            if (unaccepted && !blockedUserDao.isBlocked(signal.senderId)) sendSignal(signal.senderId, "call_ringing", signal.callId, "")
                        } else if (_callState.value?.callId == signal.callId) {
                            // The user was calling them too: with their keys stored, the call can be
                            // verified and goes in the history.
                            if (needsPersist && contactDao.getByUserId(signal.senderId) == null) contactDao.upsert(verifiedContact)
                            // Sending can suspend past acceptance. Never replace the connect timer.
                            if (_callState.value?.status == CallStatus.RINGING) startCalleeRingingTimeout(signal.callId)
                            sendSignal(signal.senderId, "call_ringing", signal.callId, "")
                            if (earlyCandidatesForOffer.isNotEmpty()) {
                                logDebug("Applying ${earlyCandidatesForOffer.size} ICE candidates that arrived before the offer")
                            }
                            for (early in earlyCandidatesForOffer) {
                                try {
                                    processIceCandidatePayload(early)
                                } catch (e: Exception) {
                                    logWarn("Dropping early ICE candidate: ${e.message}")
                                }
                            }
                        } else if (verdict == OfferVerdict.KEEP_OURS) {
                            logInfo("Both called at once: the other phone rings for ours instead")
                        } else {
                            // Already in a call — send busy outside the mutex
                            sendEndSignal(signal.senderId, "call_busy", signal.callId).join()
                        }
                    }
                    "call_answer" -> processAnswerPayload(signal)
                    "call_ice_candidate" -> processIceCandidatePayload(signal)
                    "call_ice_restart" -> processRestartSignal(signal)
                    "call_verify" -> processVerifySignal(signal)
                }
            } catch (e: Exception) {
                logError("Failed to process ${signal.signalType} payload", e)
                if (signal.signalType == "call_answer") {
                    // They have accepted and wait for the connection: tell them it won't come.
                    if (link?.callId == signal.callId) sendEndSignal(signal.senderId, "call_hangup", signal.callId)
                    endCall(if (e is OutdatedCallException) CallStatus.PEER_OUTDATED else CallStatus.FAILED, signal.callId)
                }
            }
        }.invokeOnCompletion {
            // Dropped, or ended early: the next signal may go once the ones before it have.
            passTurn()
        }
    }

    fun acceptCall() {
        val state = _callState.value ?: return
        if (state.direction != CallDirection.INCOMING || state.status != CallStatus.RINGING) return
        if (state.group != null) return groupCalls.accept()
        val callLink = link?.takeIf { it.callId == state.callId } ?: return

        _callState.value = state.copy(status = CallStatus.CONNECTING, answered = true)
        startConnectTimeout(state.callId)

        scope.launch {
            try {
                val offerPayload = _pendingOfferPayload
                if (offerPayload == null) {
                    logError("No pending offer payload — cannot accept call", null)
                    endCall(CallStatus.FAILED, state.callId)
                    return@launch
                }

                if (link !== callLink) return@launch
                // At once, not after the answer's way to the relay: the phone goes to the ear now,
                // and the screen goes off there only once the call's route is known (EarScreenLock).
                requestAudioFocusIfActive(state.callId)
                // The offer comes first: whether it proposes a direct call decides how ours starts.
                val sdpJson = decryptPayload(state.peerId, state.callId, offerPayload)
                val sdpPayload = json.decodeFromString<SdpPayload>(sdpJson)
                logDebug("Decoded offer SDP (${sdpPayload.sdp.length} chars)")
                val offered = sdpPayload.requireFresh()
                callLink.peerCaps = sdpPayload.caps
                val agreeDirect = answerDirect(directCallsOn(), callLink.peerTrusted == true, sdpPayload.direct == 1)
                if (sdpPayload.direct == 1) logInfo("Direct call proposed: ${if (agreeDirect) "agreed" else "declined, using the relay"}")

                logDebug("Setting up WebRTC...")
                val engine = setupWebRtc(callLink, state.peerId, direct = agreeDirect)
                logDebug("WebRTC setup complete")
                // HD only when both want it: the lower of the two levels, set before the offer applies.
                val quality = agreedQuality(qualityLevel(highQualityCallsOn()), sdpPayload.quality)
                if (link !== callLink) return@launch
                applyQuality(callLink, quality)

                // Before the offer applies, so before any audio.
                val fresh = answerFreshKeys(callLink, engine, state.peerId, offered)

                val answerSdp = engine.handleRemoteOffer(sdpPayload.sdp)
                if (link !== callLink) return@launch
                logDebug("Created answer SDP")

                applyCandidates(callLink.gate.onRemoteApplied(0))

                val answer = SdpPayload(
                    answerSdp,
                    caps = CAPS_ICE_RESTART,
                    direct = if (agreeDirect) 1 else 0,
                    quality = callLink.quality,
                    fresh = fresh,
                )
                val delivered = sendSignal(state.peerId, "call_answer", state.callId, json.encodeToString(answer))
                if (link !== callLink) return@launch
                // false means buffered, not failed. A lost HTTP acknowledgement can also
                // arrive after media connected, in which case the peer got our answer.
                when (delivered) {
                    true -> logDebug("call_answer sent")
                    false -> logDebug("call_answer buffered")
                    null -> {
                        check(_callState.value?.connectedAt != null) { "call_answer failed to send" }
                        logDebug("call_answer not acknowledged but call connected")
                    }
                }
                finishInitialExchange(callLink)
            } catch (e: Exception) {
                if (link !== callLink) return@launch
                logError("Failed to accept call: ${e::class.simpleName}: ${e.message}", e)
                // Kept on disk before the call is taken down, as for a hangup.
                val hangupSent = sendEndSignal(state.peerId, "call_hangup", state.callId)
                endCall(
                    when {
                        e is OutdatedCallException -> CallStatus.PEER_OUTDATED
                        e is NoRelayException -> CallStatus.NO_RELAY
                        !hasInternet() -> CallStatus.NO_NETWORK
                        else -> CallStatus.FAILED
                    },
                    state.callId,
                )
                hangupSent.join()
            }
        }
    }

    fun rejectCall() {
        val state = _callState.value ?: return
        if (state.group != null) return leaveGroupCall(state)
        // Kept on disk before the call is taken down: the app may end right after.
        sendEndSignal(state.peerId, "call_reject", state.callId)
        endCall(CallStatus.REJECTED)
    }

    fun hangup() {
        val state = _callState.value ?: return
        if (state.status in TERMINAL_STATUSES) return
        if (state.group != null) return leaveGroupCall(state)
        // Kept on disk before the call is taken down: the app may end right after (2026-12-12).
        sendEndSignal(state.peerId, "call_hangup", state.callId)
        endCall(CallStatus.ENDED)
    }

    fun toggleMute() {
        val state = _callState.value ?: return
        val newMuted = !state.isMuted
        if (state.group != null) groupCalls.setMuted(newMuted) else webRtcEngine?.setMicEnabled(!newMuted)
        _callState.update { it?.copy(isMuted = newMuted) }
    }

    /** Speaker on, or back to the phone (or the headset, if one is connected). */
    fun toggleSpeaker() {
        val state = _callState.value ?: return
        val target = if (state.audioRoute?.kind == com.sotto.app.domain.model.AudioRouteKind.SPEAKER) {
            preferredRoute(state.audioRoutes.filter { it.kind != com.sotto.app.domain.model.AudioRouteKind.SPEAKER })
        } else {
            state.audioRoutes.firstOrNull { it.kind == com.sotto.app.domain.model.AudioRouteKind.SPEAKER }
        }
        if (target != null) audioRouter?.select(target)
    }

    fun selectAudioRoute(route: com.sotto.app.domain.model.AudioRoute) {
        audioRouter?.select(route)
    }

    /** The call's audio route; exists while the call holds audio focus. */
    private var audioRouter: CallAudioRouter? = null

    @Volatile
    private var _pendingOfferPayload: String? = null
    private val callKeys = CallKeyDerivation(keyManager, classicalKeyAgreement, pqcProvider)
    private val freshCallKeys = FreshCallKeys(classicalKeyAgreement, pqcProvider)
    /** KEM ciphertext received in an incoming call_offer — used by responder to decapsulate. */
    @Volatile
    private var _pendingInboundKemCiphertext: ByteArray? = null
    /** KEM ciphertext generated by the initiator — attached to the call_offer signal. */
    @Volatile
    private var _pendingOutboundKemCiphertext: String? = null

    /**
     * Replace the call's timeout, but only while [callId] is still the current
     * call: a late start from an earlier call must not cancel this call's timer.
     */
    private fun replaceTimeout(callId: String, block: suspend () -> Unit) = synchronized(timeoutLock) {
        if (_callState.value?.callId != callId) return@synchronized
        ringingTimeoutJob?.cancel()
        ringingTimeoutJob = scope.launch { block() }
    }

    private fun startRingingTimeout(callId: String) = replaceTimeout(callId) {
        kotlinx.coroutines.delay(RINGING_TIMEOUT_MS)
        val state = _callState.value
        // Only before an answer: a valid call_answer replaces this with the connect timeout.
        if (state != null && state.callId == callId && !state.answered && state.status in setOf(CallStatus.RINGING, CallStatus.CONNECTING)) {
            logWarn("Ringing timeout — no answer after ${RINGING_TIMEOUT_MS / 1000}s")
            // Kept and ended in one step, without waiting for the send: an answer that came
            // meanwhile would cancel this job and leave a hangup on its way to a call going on.
            sendEndSignal(state.peerId, "call_hangup", callId)
            endCall(CallStatus.UNAVAILABLE, callId)
        }
    }

    /** Both phones give up independently if media never connects after answering. */
    private fun startConnectTimeout(callId: String) = replaceTimeout(callId) {
        kotlinx.coroutines.delay(CONNECT_TIMEOUT_MS)
        val state = _callState.value
        if (state != null && state.callId == callId && state.status == CallStatus.CONNECTING) {
            logWarn("Connect timeout — not connected ${CONNECT_TIMEOUT_MS / 1000}s after the answer")
            sendEndSignal(state.peerId, "call_hangup", callId)
            endCall(CallStatus.FAILED, callId)
        }
    }

    private fun startCalleeRingingTimeout(callId: String) = replaceTimeout(callId) {
        kotlinx.coroutines.delay(CALLEE_RINGING_TIMEOUT_MS)
        val state = _callState.value
        if (state != null && state.callId == callId && state.status == CallStatus.RINGING
            && state.direction == CallDirection.INCOMING
        ) {
            logWarn("Callee ringing timeout — not answered after ${CALLEE_RINGING_TIMEOUT_MS / 1000}s")
            endCall(CallStatus.ENDED, callId)
        }
    }

    /** Process answer payload — called outside signalMutex after validation. */
    private suspend fun processAnswerPayload(signal: CallSignalDto) {
        // Guard against call ending between mutex release and here — without this
        // check, requestAudioFocus() could leave AudioManager in MODE_IN_COMMUNICATION
        // after endCall() has already called abandonAudioFocus().
        if (webRtcEngine == null || _callState.value?.status in TERMINAL_STATUSES) return

        val callLink = link?.takeIf { it.callId == signal.callId } ?: return
        val sdpJson = decryptPayload(signal.senderId, signal.callId, signal.encryptedPayload)
        val sdpPayload = json.decodeFromString<SdpPayload>(sdpJson)
        if (link !== callLink) return
        // Before the answer applies, so before any audio.
        takeFreshKeys(callLink, signal.senderId, sdpPayload.requireFresh())
        if (link !== callLink) return
        callLink.peerCaps = sdpPayload.caps
        // The answer holds the lower of the two levels; never more than this side asked for.
        applyQuality(callLink, agreedQuality(callLink.qualityOffered, sdpPayload.quality))
        webRtcEngine?.handleRemoteAnswer(sdpPayload.sdp) ?: return
        if (link !== callLink) return

        applyCandidates(callLink.gate.onRemoteApplied(0))

        if (callLink.directOffered) {
            if (sdpPayload.direct == 1) {
                switchToDirect(callLink)
            } else {
                logInfo("Direct call declined: using the relay")
                if (!callLink.hasTurn && !callLink.direct) {
                    // A fresh relay allocation is the only permitted route now.
                    renewTurnCredentialsIfDue(callLink, webRtcEngine ?: return)
                    if (link !== callLink) return
                    if (!callLink.hasTurn) {
                        logWarn("No relay and no direct call: ending the call")
                        sendEndSignal(signal.senderId, "call_hangup", signal.callId)
                        endCall(CallStatus.NO_RELAY, signal.callId)
                        return
                    }
                    callLink.setupRestartNeeded = true
                }
            }
        }

        finishInitialExchange(callLink)
        requestAudioFocusIfActive(signal.callId)
    }

    /** Callee: this side's one-time keys for the answer to an [offer]. The audio's key is made with both. */
    private suspend fun answerFreshKeys(callLink: CallLink, engine: WebRtcEngine, peerId: String, offer: FreshKeys): FreshKeys {
        val call = freshCall(callLink, peerId)
        try {
            val ours = withContext(Dispatchers.Default) { freshCallKeys.answer(offer, call) }
            try {
                check(link === callLink) { "Call ended during setup" }
                engine.replaceFrameKey(ours.mediaKey)
                return ours.answer
            } finally {
                ours.mediaKey.fill(0)
            }
        } finally {
            call.mediaKey.fill(0)
        }
    }

    /** Caller: the audio's key from our one-time keys and the callee's [answer]. */
    private suspend fun takeFreshKeys(callLink: CallLink, peerId: String, answer: FreshKeys) {
        val ours = callLink.freshKeys
        callLink.freshKeys = null
        try {
            val call = freshCall(callLink, peerId)
            try {
                val offered = ours ?: throw SecurityException("Fresh call keys refused: none were offered")
                val key = withContext(Dispatchers.Default) { freshCallKeys.finish(offered, answer, call) }
                try {
                    if (link !== callLink) return
                    checkNotNull(webRtcEngine) { "Call ended during setup" }.replaceFrameKey(key)
                } finally {
                    key.fill(0)
                }
            } finally {
                call.mediaKey.fill(0)
            }
        } finally {
            ours?.wipe()
        }
    }

    /** What the fresh keys are bound to: this call, both sides' keys, and the audio key made from those. */
    private suspend fun freshCall(callLink: CallLink, peerId: String): FreshCallKeys.Call {
        val sessionKeys = ensureSessionKeys(peerId)
        val (mine, theirs) = checkNotNull(_callFingerprints[peerId]) { "Call ended during setup" }
        return FreshCallKeys.Call(
            callId = callLink.callId,
            callerFingerprint = if (callLink.isCaller) mine else theirs,
            calleeFingerprint = if (callLink.isCaller) theirs else mine,
            mediaKey = deriveMediaKey(sessionKeys, callLink.callId),
        )
    }

    /**
     * Caller: the callee agreed to a direct call. Our candidates gathered so far were held back
     * (relay-only); allowing all transports releases them to the peer, and the connection moves
     * to a direct path once one works.
     */
    private fun switchToDirect(callLink: CallLink) {
        if (callLink.direct) return
        val engine = webRtcEngine ?: return
        callLink.directCandidatesSent = 0
        val switched = engine.setIceTransportsType(PeerConnection.IceTransportsType.ALL)
        logInfo("Direct call agreed: ${if (switched) "sharing direct candidates" else "could not switch, staying on the relay"}")
        if (!switched) return
        callLink.direct = true
        // If WebRTC doesn't hand out the candidates it held back, a restart gathers them anew.
        callLink.directCheckJob?.cancel()
        callLink.directCheckJob = scope.launch {
            kotlinx.coroutines.delay(DIRECT_CHECK_MS)
            if (link === callLink && callLink.directCandidatesSent == 0) {
                scheduleRestart(callLink, "no direct candidates after going direct")
            }
        }
    }

    /**
     * The call's agreed sound level: the Opus bitrate this phone sends at (set through the
     * peer's descriptions, see [withOpusBitrate]) and the call screen's "HD".
     */
    private fun applyQuality(callLink: CallLink, quality: Int) {
        callLink.quality = quality
        webRtcEngine?.opusBitrate = opusBitrate(quality)
        logInfo("Call quality: ${if (quality >= CallQuality.HIGH) "HD" else "standard"}")
        _callState.update { if (it?.callId == callLink.callId) it.copy(highQuality = quality >= CallQuality.HIGH) else it }
    }

    private suspend fun highQualityCallsOn(): Boolean = try {
        settingsRepository.getPrivacySettings().first().highQualityCalls
    } catch (e: Exception) {
        logWarn("Could not read the high-quality calls setting: ${e.message}")
        false
    }

    /**
     * This call's sound settings: whose processing the microphone gets (ADR-25), returned for the
     * engine, the leveler for the incoming voice (ADR-23), levelling as Settings has it and
     * Louder if it was on in the last call with this person, and whether the loudspeaker plays
     * the narrower sound (ADR-37).
     */
    private suspend fun startCallAudio(callId: String, peerId: String): VoiceProcessing {
        val settings = try {
            settingsRepository.getPrivacySettings().first()
        } catch (e: Exception) {
            logWarn("Could not read the call sound settings: ${e.message}")
            com.sotto.app.domain.model.PrivacySettings()
        }
        val louder = try {
            contactDao.getByUserId(peerId)?.louderVoice == true
        } catch (e: Exception) {
            logWarn("Could not read Louder for this contact: ${e.message}")
            false
        }
        check(link?.callId == callId || groupCallLive(callId)) { "Call ended during audio setup" }
        CallAudioProcessing.leveler.startCall(levelling = settings.levelVoices, louder = louder)
        CallAudioProcessing.speakerLowPass.enabled = settings.narrowLoudspeaker
        _callState.update { if (it?.callId == callId) it.copy(louder = louder) else it }
        logInfo(
            "Voice levelling ${if (settings.levelVoices) "on" else "off"}, Louder ${if (louder) "on" else "off"}, " +
                "narrower sound on speaker ${if (settings.narrowLoudspeaker) "on" else "off"}",
        )
        return if (settings.webRtcVoiceProcessing) VoiceProcessing.WEBRTC else VoiceProcessing.PHONE
    }

    /** Louder on or off for the voice in this call; remembered for this person's next calls. */
    fun toggleLouder() {
        val state = _callState.value ?: return
        val louder = !state.louder
        CallAudioProcessing.leveler.louder = louder
        _callState.update { if (it?.callId == state.callId) it.copy(louder = louder) else it }
        logInfo("Louder ${if (louder) "on" else "off"} (${voiceLevelText()})")
        scope.launch {
            try {
                contactDao.setLouderVoice(state.peerId, louder)
            } catch (e: Exception) {
                logWarn("Could not remember Louder for this contact: ${e.message}")
            }
        }
    }

    /** The user asked to compare a code with the other person (ADR-31). */
    fun startVerification() {
        val state = _callState.value ?: return
        if (state.status != CallStatus.CONNECTED) return
        scope.launch {
            val toSend = verifyMutex.withLock {
                val v = verificationFor(state) ?: run {
                    setVerify(state.callId, CallVerifyState(CallVerifyState.Step.UNAVAILABLE))
                    return@launch
                }
                v.start().also { showVerification(v) }
            }
            sendVerify(state, toSend)
        }
    }

    /** The user compared the codes: [matches] marks the contact verified by call. */
    fun answerVerification(matches: Boolean) {
        val state = _callState.value ?: return
        scope.launch {
            val v = verifyMutex.withLock { verification?.takeIf { it.callId == state.callId } }
            if (v == null || v.phase != CallVerification.Phase.CODE) return@launch
            if (!matches) {
                logWarn("Call verification: the user says the codes differ")
                setVerify(state.callId, CallVerifyState(CallVerifyState.Step.DIFFERENT, v.code))
                return@launch
            }
            val marked = try {
                contactDao.markVerifiedByCall(state.peerId, v.peerFingerprintHex) > 0
            } catch (e: Exception) {
                logWarn("Could not mark the contact verified by call: ${e.message}")
                false
            }
            setVerify(
                state.callId,
                CallVerifyState(if (marked) CallVerifyState.Step.MATCHED else CallVerifyState.Step.UNAVAILABLE, v.code),
            )
        }
    }

    /** Closes the verification panel; asking again starts over in a new call only. */
    fun dismissVerification() {
        _callState.update { it?.copy(verify = null) }
    }

    /** A step of the other phone's verification. */
    private suspend fun processVerifySignal(signal: CallSignalDto) {
        val state = _callState.value?.takeIf { it.callId == signal.callId } ?: return
        val payload = json.decodeFromString<CallVerifyPayload>(
            decryptPayload(signal.senderId, signal.callId, signal.encryptedPayload),
        )
        val toSend = verifyMutex.withLock {
            val v = verificationFor(state) ?: return
            v.onPeer(payload).also { showVerification(v) }
        }
        sendVerify(state, toSend)
    }

    /** This call's verification, made on first use; null when the contact's keys aren't known. */
    private suspend fun verificationFor(state: CallState): CallVerification? {
        verification?.takeIf { it.callId == state.callId }?.let { return it }
        val peerFp = contactDao.getByUserId(state.peerId)?.keyFingerprint ?: return null
        val myFp = withContext(Dispatchers.IO) { inPersonVerifier.myCode() }?.fingerprint ?: return null
        return CallVerification(
            callId = state.callId,
            isCaller = state.direction == CallDirection.OUTGOING,
            myFingerprint = myFp,
            peerFingerprint = com.sotto.app.crypto.KeyFingerprint.fromHex(peerFp),
        ).also { verification = it }
    }

    private fun showVerification(v: CallVerification) {
        val step = when (v.phase) {
            CallVerification.Phase.IDLE -> return
            CallVerification.Phase.WAITING -> CallVerifyState.Step.WAITING
            CallVerification.Phase.ASKED -> CallVerifyState.Step.ASKED
            CallVerification.Phase.EXCHANGING -> CallVerifyState.Step.EXCHANGING
            CallVerification.Phase.CODE -> CallVerifyState.Step.CODE
            CallVerification.Phase.BROKEN -> CallVerifyState.Step.DIFFERENT
        }
        // A result the user already gave stays on screen.
        val shown = _callState.value?.verify?.step
        if (shown == CallVerifyState.Step.MATCHED || shown == CallVerifyState.Step.DIFFERENT) return
        setVerify(v.callId, CallVerifyState(step, v.code))
    }

    private fun setVerify(callId: String, verify: CallVerifyState) {
        _callState.update { if (it?.callId == callId) it.copy(verify = verify) else it }
    }

    private suspend fun sendVerify(state: CallState, payloads: List<CallVerifyPayload>) {
        for (payload in payloads) {
            if (sendSignal(state.peerId, "call_verify", state.callId, json.encodeToString(payload)) == null) {
                logWarn("Call verification: a ${payload.kind} couldn't be sent")
            }
        }
    }

    /**
     * "speech -31 dBFS, gain +8.0 dB, playback 48 kHz": how loud the voice arrives, what the
     * leveler adds, and the rate the playback is processed at (at 16 kHz the loudspeaker's
     * filter has nothing to take out, ADR-37).
     */
    private fun voiceLevelText(): String {
        val leveler = CallAudioProcessing.leveler
        val speech = leveler.speechLevelDb
        val heard = if (speech.isNaN()) "no speech yet" else "speech ${speech.roundToInt()} dBFS"
        val rate = CallAudioProcessing.speakerLowPass.rateHz.let { if (it > 0) ", playback ${it / 1000} kHz" else "" }
        return "$heard, gain +${(leveler.gainDb * 10).roundToInt() / 10.0} dB$rate"
    }

    private suspend fun directCallsOn(): Boolean = try {
        settingsRepository.getPrivacySettings().first().directCalls
    } catch (e: Exception) {
        logWarn("Could not read the direct calls setting: ${e.message}")
        false
    }

    /** [isTrustedPeer], as it is now: a contact the user added or accepted. */
    private suspend fun isTrustedContact(peerId: String): Boolean {
        val contact = contactDao.getByUserId(peerId) ?: return false
        return isTrustedPeer(
            existedBeforeCall = true,
            verified = contact.verified,
            conversationApproved = conversationDao.getByContactId(peerId)?.isApproved == true,
        )
    }

    /** Candidates that waited for their remote description. */
    private fun applyCandidates(candidates: List<IceCandidateDto>) {
        if (candidates.isNotEmpty()) logDebug("Applying ${candidates.size} ICE candidates that waited for their description")
        for (candidate in candidates) {
            webRtcEngine?.addIceCandidate(candidate.sdpMid, candidate.sdpMLineIndex, candidate.sdp)
        }
    }

    /** Caller holds [signalMutex]. Bounded per call and in number of calls. */
    private fun stashEarlyIceCandidate(key: String, signal: CallSignalDto, now: Long) {
        val entry = earlyIceCandidates.getOrPut(key) { now to mutableListOf() }
        if (entry.second.size < MAX_PENDING_ICE_CANDIDATES) entry.second.add(signal)
        while (earlyIceCandidates.size > MAX_EARLY_CALLS) {
            earlyIceCandidates.remove(earlyIceCandidates.keys.first())
        }
        logDebug("Holding ICE candidate that arrived before its offer")
    }

    /** Process ICE candidate payload — called outside signalMutex after validation. */
    private suspend fun processIceCandidatePayload(signal: CallSignalDto) {
        val callLink = link?.takeIf { it.callId == signal.callId } ?: return
        val candidateJson = decryptPayload(signal.senderId, signal.callId, signal.encryptedPayload)
        val candidate = json.decodeFromString<IceCandidateDto>(candidateJson)
        logInfo("Remote ICE candidate: ${candidateType(candidate.sdp) ?: "?"}/${candidateFamily(candidate.sdp) ?: "?"} (generation ${candidate.gen})")
        if (candidateType(candidate.sdp) == "host") {
            candidateAddress(candidate.sdp)?.takeIf(::isLocalNetworkAddress)?.let { address ->
                callLink.peerLanAddresses += address
                // Already direct (a candidate after an ICE restart): keep TDLS off for it too.
                if (callLink.lastPath == CallPath.DIRECT) keepTdlsOff(address)
            }
        }
        // Applied now if its generation's description is; otherwise it waits (bounded) or,
        // from an older generation, is dropped.
        if (callLink.gate.offer(candidate)) {
            webRtcEngine?.addIceCandidate(candidate.sdpMid, candidate.sdpMLineIndex, candidate.sdp)
        }
    }

    /**
     * End the current call. Work on behalf of one call passes its [callId]: if
     * that call is already over and another has started (setup can block for
     * longer than the 2 s cleanup), the late failure must not end the new one.
     */
    private fun endCall(status: CallStatus, callId: String? = null, record: Boolean = true) {
        if (callId != null && _callState.value?.callId != callId) {
            logDebug("Not ending the current call for a stale call's $status")
            return
        }
        VerifyOnConnect.clear()
        // Only the first concurrent invocation proceeds — prevents double-dispose
        // of native WebRTC resources and double-zeroization of session keys.
        if (!endCallGuard.compareAndSet(false, true)) return
        val endingState = _callState.value
        _callState.value = endingState?.copy(status = status, reconnecting = false)
        ringingTimeoutJob?.cancel()
        ringingTimeoutJob = null
        val endingLink = link
        link?.cancel()
        link = null
        // Our offer went out and nothing came back from the phone we called: it never rang there.
        // Its offer is gone from the relay after 2 minutes; this waits there like any message, so
        // that phone still learns of the call when it is back (#126). Not for a call that gave way
        // to the peer's (record = false): that one rings at once.
        val offerOut = endingLink?.offerOut
        if (record && endingState != null && endingLink != null && offerOut != null && endingLink.isCaller &&
            endingLink.callId == endingState.callId && !endingLink.peerReached
        ) {
            scope.launch(Dispatchers.IO) {
                try {
                    // Hung up while the offer was on its way: only if it got there.
                    if (!offerOut.await()) return@launch
                    messages.get().sendMissedCallNotice(endingState.peerId, endingState.callId)
                    logInfo("Told the other phone of the call it didn't ring for")
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    logWarn("Couldn't tell the other phone of the call it didn't ring for: ${e.message}")
                }
            }
        }
        releaseTones()
        callSounds.stopLoop()
        val engine = webRtcEngine
        webRtcEngine = null
        _pendingOfferPayload = null
        _pendingInboundKemCiphertext = null
        _pendingOutboundKemCiphertext = null
        _callSessionKeys.values.forEach { keys ->
            keys.sendKey.fill(0)
            keys.receiveKey.fill(0)
        }
        _callSessionKeys.clear()
        _callFingerprints.clear()
        // The end tone plays in the call's audio, so the audio is let go once it's done. Not for
        // a call that gives way to the peer's (record = false): that one rings at once.
        synchronized(audioLock) {
            val tone = endTone(status, hadCallAudio = record && audioFocusRequest != null)
            if (tone == null) {
                abandonAudioFocus()
            } else {
                callSounds.play(tone)
                val heldBy = focusCallId
                val stay = groupStays
                scope.launch {
                    kotlinx.coroutines.delay(CallToneSynth.durationMs(tone) + END_TONE_GRACE_MS)
                    synchronized(audioLock) { if (focusCallId == heldBy && !cameBack(heldBy, stay)) abandonAudioFocus() }
                }
            }
        }
        scope.launch(tdlsDispatcher) { tdlsGuard.restoreAll() }

        // Dispose WebRTC resources off the main thread to avoid ANR
        if (engine != null) {
            scope.launch(Dispatchers.Default) {
                engine.dispose()
            }
        }

        // Record the call event in conversation history
        if (endingState != null && record) {
            callsBeingRecorded += endingState.callId
            scope.launch {
                try {
                    recordCallEvent(endingState, status, offerOut = offerOut)
                } finally {
                    callsBeingRecorded -= endingState.callId
                }
            }
        }

        // Clear state after a short delay so UI can show the end status; longer when the
        // reason takes reading (the call screen waits as long before it closes).
        // Compare callId (not status) so a rapid back-to-back call isn't cleared.
        val endedCallId = endingState?.callId
        val stay = groupStays
        scope.launch {
            kotlinx.coroutines.delay(if (status in READ_STATUSES) 4000 else 2000)
            if (_callState.value?.callId == endedCallId && !cameBack(endedCallId, stay)) {
                _callState.value = null
                // Reset guard so the next call can use endCall(). Not when a new call
                // already took over: it reset the guard itself, and may have ended since.
                endCallGuard.set(false)
            }
        }
    }

    /**
     * Insert a call event message into the conversation so calls appear
     * in the chat history alongside text messages. [stranger]: the caller, when they aren't stored yet.
     */
    private suspend fun recordCallEvent(
        callState: CallState,
        endStatus: CallStatus,
        at: Long? = null,
        stranger: com.sotto.app.data.local.entity.ContactEntity? = null,
        hadRequest: Boolean = false,
        offerOut: kotlinx.coroutines.Deferred<Boolean>? = null,
    ) {
        if (callState.group != null) return recordGroupCall(callState, callState.group, endStatus)
        try {
            val localUserId = keyManager.getUserId() ?: return
            val peerId = callState.peerId

            // A call the user didn't answer, from someone they haven't accepted: it goes in a message
            // request. An accepted chat would let their next call ring, and go direct (#246).
            if (callState.direction == CallDirection.INCOMING && !callState.answered && !isTrustedContact(peerId)) {
                messages.get().noteUnacceptedCall(
                    peerId, callState.callId, at ?: System.currentTimeMillis(), stranger,
                    notify = notifiesMissedCall(MessageState.CALL_MISSED, endStatus),
                    hadRequest = hadRequest,
                )
                return
            }

            // Don't create orphaned conversations for contacts not in the DB
            val peer = contactDao.getByUserId(peerId)
            if (peer == null) {
                logDebug("Skipping call event recording — contact ${peerId.take(8)} not persisted")
                return
            }
            // Nor a chat, which counts as accepted, for someone the user hasn't accepted: calling
            // them makes both once the call is out, which may be just now. Without one it never was,
            // or the user rejected them.
            if ((!peer.verified || peer.groupOnly) && conversationDao.getByContactId(peerId) == null) {
                if (callState.direction == CallDirection.OUTGOING && offerOut?.await() != true) return
                kotlinx.coroutines.withTimeoutOrNull(CHAT_WAIT_MS) {
                    while (conversationDao.getByContactId(peerId) == null) kotlinx.coroutines.delay(50)
                } ?: return
            }

            val isOutgoing = callState.direction == CallDirection.OUTGOING
            val wasConnected = callState.connectedAt != null

            // Determine the call duration (0 if never connected)
            val durationSeconds = if (wasConnected) {
                ((System.currentTimeMillis() - callState.connectedAt!!) / 1000).coerceAtLeast(0)
            } else {
                0L
            }

            // Map direction + end status to a message state.
            // Use wasConnected (not durationSeconds) to avoid sub-second
            // connected calls being classified as missed.
            val messageState = callEventState(isOutgoing, wasConnected, endStatus, answered = callState.answered)

            // Find or create conversation for this peer
            val conversationId = getOrCreateConversationId(peerId)

            // [at]: a call told of late goes in the history at its time.
            val now = at ?: System.currentTimeMillis()
            val messageId = "call-${callState.callId}"

            messageDao.insert(
                MessageEntity(
                    id = messageId,
                    conversationId = conversationId,
                    senderId = if (isOutgoing) localUserId else peerId,
                    recipientId = if (isOutgoing) peerId else localUserId,
                    encryptedBody = ByteArray(0),
                    nonce = ByteArray(0),
                    plaintext = durationSeconds.toString(),
                    state = messageState.name,
                    timestamp = now,
                    expiresAt = null,
                    isOutgoing = isOutgoing,
                )
            )

            // Update the conversation preview; for a call told of late, only if nothing came after it.
            val preview = callEventPreview(messageState, endStatus, wasConnected).resolve(context)
            if (at == null) {
                updateConversationPreview(conversationId, peerId, preview, now)
            } else {
                conversationDao.updatePreviewIfLatest(conversationId, preview, at)
            }

            // Show missed call notification for incoming calls the user didn't answer or reject
            if (notifiesMissedCall(messageState, endStatus)) {
                notificationManager.showMissedCallNotification(
                    callerId = peerId,
                    callerName = callState.peerDisplayName,
                    conversationId = conversationId,
                )
            }

            logDebug("Recorded call event: $messageState, duration=${durationSeconds}s")
        } catch (e: Exception) {
            logError("Failed to record call event", e)
        }
    }

    /**
     * [callerId]'s call [callId] never rang here, and their app told us once it was over (#126):
     * it goes in the call history as a missed call, with its notification, as a call whose offer
     * came too late to ring does. Not if it's there already (it rang here, or its offer came
     * marked ended) or is still this phone's call (it rang; it is recorded when it ends).
     * [sentAt] is when the relay took the notice; the entry has the call's own time. Only from a
     * contact who isn't one only through a group, and who has a chat here or is verified.
     */
    internal suspend fun recordMissedCallNotice(callerId: String, callId: String, sentAt: Long) {
        // Someone known only from a group gets no one-to-one chat from it (nor a chat that skips
        // the message request).
        val caller = contactDao.getByUserId(callerId)?.takeIf { !it.groupOnly } ?: return
        // Nor does one not verified whose chat is gone: a chat with them comes back as a request,
        // by their message, or a call that reaches this phone.
        if (!caller.verified && conversationDao.getByContactId(callerId) == null) return
        // In this order: a call that rang here is this phone's call, then being recorded as it
        // ended, then in the history.
        val ringsHere = signalMutex.withLock {
            if (_callState.value?.callId == callId) return@withLock true
            // Its offer may still come (the relay keeps it for 2 minutes, and the notice may come
            // first): the call is over, so that offer is a missed call, without ringing.
            callsToldMissed["$callerId|$callId"] = System.currentTimeMillis()
            while (callsToldMissed.size > MAX_EARLY_CALLS) {
                callsToldMissed.remove(callsToldMissed.keys.first())
            }
            false
        }
        if (ringsHere || callId in callsBeingRecorded) return
        // Under the lock the late offers' missed calls are checked and recorded under: one entry.
        missedCallLock.withLock {
            if (messageDao.getById("call-$callId") != null) return
            val missed = CallState(
                callId = callId,
                peerId = callerId,
                peerDisplayName = caller.displayName,
                direction = CallDirection.INCOMING,
                status = CallStatus.ENDED,
            )
            // (The relay gives 0 for a message it has no time for.)
            recordCallEvent(missed, CallStatus.ENDED, at = missedCallTime(callId, sentAt.takeIf { it > 0 } ?: System.currentTimeMillis()))
        }
    }

    // ── Group calls (docs/group-calls.md): their work is GroupCalls', their state and sound are here ──

    /** Who is speaking in the group call, while the call screen looks. */
    val speaking: kotlinx.coroutines.flow.Flow<Set<String>> get() = groupCalls.speaking()

    /** Calls everyone in the group, or comes into the call that goes on there. */
    fun startGroupCall(groupId: String, title: String) {
        if (_callState.value?.status?.isOver == false) {
            _callError.value = UiText.res(R.string.call_already_in_call)
            return
        }
        val ongoing = groupCalls.ongoingId(groupId)
        val callId = ongoing ?: groupCalls.newId()
        showGroupCall(callId, groupId, title, CallDirection.OUTGOING, com.sotto.app.domain.model.GroupCallInfo("", ""))
        scope.launch {
            if (!hasInternet()) return@launch endCall(CallStatus.NO_NETWORK, callId)
            requestAudioFocusIfActive(callId)
            loopToneIfActive(callId, CallTone.CALLING)
            val started = try {
                groupCalls.startOrJoin(groupId, callId, join = ongoing != null)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logError("Could not start the group call", e)
                com.sotto.app.call.group.GroupCalls.Start.REFUSED
            }
            when (started) {
                com.sotto.app.call.group.GroupCalls.Start.BEGUN -> Unit
                com.sotto.app.call.group.GroupCalls.Start.REFUSED -> endCall(CallStatus.FAILED, callId)
                com.sotto.app.call.group.GroupCalls.Start.OVER -> endCall(CallStatus.ENDED, callId, record = false)
            }
        }
    }

    /** Counts the times the user came into a group call: coming back into one keeps its id. */
    @Volatile
    private var groupStays = 0

    /** [callId] was ended at [stay], and the user is in it again: what is left of that ending mustn't touch it. */
    private fun cameBack(callId: String?, stay: Int): Boolean = groupStays != stay && _callState.value?.callId == callId

    private fun showGroupCall(
        callId: String,
        groupId: String,
        title: String,
        direction: CallDirection,
        info: com.sotto.app.domain.model.GroupCallInfo,
        fromTrusted: Boolean = false,
    ) {
        endCallGuard.set(false)
        link = null
        groupStays++
        // Back at once: the call's sound is still held, and its outputs aren't told again.
        val before = _callState.value?.takeIf { it.callId == callId }
        _callState.value = CallState(
            callId = callId,
            peerId = groupId,
            peerDisplayName = title,
            direction = direction,
            status = if (direction == CallDirection.INCOMING) CallStatus.RINGING else CallStatus.CONNECTING,
            fromTrusted = fromTrusted,
            group = info,
            audioRoutes = before?.audioRoutes.orEmpty(),
            audioRoute = before?.audioRoute,
        )
        scope.launch { watchNetworkForGroup(callId) }
    }

    private fun groupCallLive(callId: String): Boolean =
        _callState.value?.let { it.group != null && it.callId == callId && !it.status.isOver } == true

    private fun leaveGroupCall(state: CallState) {
        // Cancelled before it had started: nothing knows of it yet.
        if (!groupCalls.leave(state.callId)) endCall(CallStatus.ENDED, state.callId, record = false)
    }

    /** After a move to another network each connection looks for a new way, and the relay's socket is made again. */
    private suspend fun watchNetworkForGroup(callId: String) {
        val tracker = NetworkChangeTracker()
        // Left and joined again: the new stay watches for itself.
        val stay = groupStays
        networkMonitor.defaultNetwork.takeWhile { groupStays == stay && groupCallLive(callId) }.collect { network ->
            val event = tracker.update(network)
            if (event != NetworkEvent.SWITCHED && event != NetworkEvent.RESTORED) return@collect
            logInfo("Network changed during the group call")
            webSocketClient.ensureConnected(urgent = true)
            groupCalls.onNetworkChanged()
        }
    }

    private inner class GroupHost : com.sotto.app.call.group.GroupCallHost {
        override val connected get() = webSocketClient.connected

        override fun busy(except: String?): Boolean = _callState.value?.let { !it.status.isOver && it.callId != except } == true

        override fun waitsFor(callId: String): Boolean = groupCallLive(callId)

        override fun starts(groupId: String): Boolean =
            _callState.value?.let { it.group != null && it.peerId == groupId && !it.status.isOver } == true

        override fun muted(callId: String): Boolean = _callState.value?.let { it.callId == callId && it.isMuted } == true

        override fun began(call: com.sotto.app.call.group.RunningGroupCall) {
            val callId = call.session.callId
            val info = com.sotto.app.domain.model.GroupCallInfo(call.ringer, call.names()[call.ringer] ?: "")
            if (groupCallLive(callId)) {
                _callState.update { if (it?.callId == callId) it.copy(group = info) else it }
                return
            }
            showGroupCall(callId, call.groupId, call.title, call.direction, info, call.fromTrusted)
            if (call.muted) _callState.update { if (it?.callId == callId) it.copy(isMuted = true) else it }
            if (call.direction == CallDirection.OUTGOING) {
                requestAudioFocusIfActive(callId)
                loopToneIfActive(callId, CallTone.CALLING)
            }
        }

        override fun changed(call: com.sotto.app.call.group.RunningGroupCall, view: com.sotto.app.call.group.GroupCallView) {
            val callId = call.session.callId
            val before = _callState.value?.takeIf { it.callId == callId && !it.status.isOver } ?: return
            val ending = view.ending
            if (ending != null) {
                _callState.value = before.copy(group = before.group?.copy(people = emptyList(), full = ending == com.sotto.app.call.group.GroupCallEnding.FULL))
                endCall(groupEndStatus(ending, before.direction), callId, record = recordsGroupCall(ending, before.direction, call.session.wasIn, call.session.wasAnswered))
                return
            }
            val names = call.names()
            val now = groupCallState(before, view) { names[it] ?: it.take(8) }
            _callState.value = now
            if (view.phase != com.sotto.app.call.group.GroupCallPhase.RINGING) requestAudioFocusIfActive(callId)
            when {
                now.status == before.status -> Unit
                now.status == CallStatus.CONNECTED -> {
                    callSounds.stopLoop()
                    callSounds.play(CallTone.CONNECTED)
                }
                now.status == CallStatus.RINGING && now.direction == CallDirection.OUTGOING -> loopToneIfActive(callId, CallTone.RINGBACK)
                else -> callSounds.stopLoop()
            }
            if (now.reconnecting && !before.reconnecting) callSounds.prepare()
            // Someone is heard again: not when the lost one was given up, or somebody else comes in.
            if (before.reconnecting && !now.reconnecting && view.people.any { it.status == com.sotto.app.call.group.PersonStatus.CONNECTED }) {
                callSounds.playReconnected()
            }
        }

        override suspend fun openAudio(callId: String, groupId: String): CallAudio {
            val (network, vpn) = networkOnceKnown()
            val voiceProcessing = startCallAudio(callId, groupId)
            requestAudioFocusIfActive(callId)
            check(groupCallLive(callId)) { "Call ended during audio setup" }
            // As in a call between two: no path beside a VPN on Wi-Fi.
            return CallAudio(context, voiceProcessing, ignoreMobileData = vpn && network != PushNetwork.MOBILE)
        }

        override fun wentDirect(address: String?) {
            if (address != null && isLocalNetworkAddress(address)) keepTdlsOff(address)
        }

        override fun missed(groupId: String, title: String, callId: String, ringer: String) {
            val missed = CallState(
                callId = callId, peerId = groupId, peerDisplayName = title, direction = CallDirection.INCOMING, status = CallStatus.ENDED,
                group = com.sotto.app.domain.model.GroupCallInfo(ringer, ""),
            )
            scope.launch { recordCallEvent(missed, CallStatus.ENDED) }
        }
    }

    /** One line in the group's chat per call: coming back into it adds to its time. */
    private suspend fun recordGroupCall(call: CallState, group: com.sotto.app.domain.model.GroupCallInfo, endStatus: CallStatus) {
        try {
            missedCallLock.withLock {
                val me = keyManager.getUserId() ?: return
                // A chat the user deleted meanwhile stays deleted.
                val status = groupDao.get(call.peerId)?.status ?: return
                if (status == com.sotto.app.domain.model.GroupStatus.REJECTED.wire) return
                val now = System.currentTimeMillis()
                val id = "call-${call.callId}"
                val wasConnected = call.connectedAt != null
                val earlier = messageDao.getById(id)
                if (earlier != null && !wasConnected) return
                val seconds = (earlier?.plaintext?.toLongOrNull() ?: 0L) + (call.connectedAt?.let { ((now - it) / 1000).coerceAtLeast(0) } ?: 0L)
                val isOutgoing = earlier?.isOutgoing ?: (call.direction == CallDirection.OUTGOING)
                val state = callEventState(isOutgoing, wasConnected, endStatus, answered = call.answered)
                messageDao.insert(
                    MessageEntity(
                        id = id,
                        conversationId = call.peerId,
                        senderId = earlier?.senderId ?: if (isOutgoing) me else group.ringerId,
                        recipientId = "",
                        encryptedBody = ByteArray(0),
                        nonce = ByteArray(0),
                        plaintext = seconds.toString(),
                        state = state.name,
                        timestamp = now,
                        expiresAt = null,
                        isOutgoing = isOutgoing,
                        groupId = call.peerId,
                    ),
                )
                groupDao.updatePreview(call.peerId, callEventPreview(state, endStatus, wasConnected).resolve(context), now, unreadDelta = 0)
                if (notifiesMissedCall(state, endStatus)) {
                    notificationManager.showMissedCallNotification(callerId = call.peerId, callerName = call.peerDisplayName, isGroup = true)
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logError("Failed to record the group call", e)
        }
    }

    private suspend fun getOrCreateConversationId(contactId: String): String {
        val existing = conversationDao.getByContactId(contactId)
        if (existing != null) {
            messages.get().showOwedKeyChange(contactId)
            return existing.id
        }

        val contact = contactDao.getByUserId(contactId)
        val displayName = contact?.displayName ?: contactId.take(8)

        val id = UUID.randomUUID().toString()
        return conversationDao.getOrInsert(
            ConversationEntity(
                id = id,
                contactId = contactId,
                contactDisplayName = displayName,
                lastMessagePreview = null,
                lastMessageTimestamp = null,
                unreadCount = 0,
                isEncrypted = true,
                isApproved = true,
            )
        ).also { messages.get().showOwedKeyChange(contactId) }
    }

    private suspend fun updateConversationPreview(
        conversationId: String,
        contactId: String,
        preview: String,
        timestamp: Long,
    ) {
        conversationDao.updatePreview(conversationId, preview, timestamp, unreadDelta = 0)
    }

    /** No TURN relay available in a release build: refusing to connect directly (IP leak). */
    private class NoRelayException : IllegalStateException("No TURN relay available")

    /** [direct]: caller, it proposes a direct call; callee, it agreed to one (see [initialTransport]). */
    private suspend fun setupWebRtc(callLink: CallLink, peerId: String, direct: Boolean): WebRtcEngine {
        val callIdAtStart = callLink.callId
        check(link === callLink) { "No active call" }
        val servers = try {
            apiService.getIceServers().iceServers
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logWarn("Failed to fetch ICE servers", e)
            // HTTP already retries transient errors. Only hold up setup if we would
            // otherwise have to end the call before it can recover on an ICE restart.
            if (link === callLink && initialTransport(false, callLink.isCaller, direct, BuildConfig.DEBUG) == Transport.NO_RELAY) {
                kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                    kotlinx.coroutines.delay(500L)
                    if (link === callLink) fetchTurnServers() else null
                }.orEmpty()
            } else emptyList()
        }
        check(link === callLink) { "Call ended during ICE setup" }

        val hasTurn = servers.any { isTurnUrl(it.urls) }
        val transport = initialTransport(hasTurn, callLink.isCaller, direct, BuildConfig.DEBUG)
        if (!hasTurn) {
            logWarn("No TURN relay available")
            _callState.update { if (it?.callId == callIdAtStart) it.copy(relayUnavailable = true) else it }
            // Without a relay WebRTC would send our IP addresses to the peer: only with a
            // direct call both agreed to (or in a debug build, without coturn).
            if (transport == Transport.NO_RELAY) throw NoRelayException()
        }
        // Relay-only unless both agreed to a direct call: the peer learns only the relay's address.
        val relayOnly = transport == Transport.RELAY
        callLink.hasTurn = hasTurn
        callLink.direct = !relayOnly
        // A call that may go direct also gets STUN on the relay itself, so this phone knows its
        // public address before it shares its candidates (the relay sees that address anyway).
        // A caller that proposed a direct call starts relay-only, then switches.
        callLink.mayGoDirect = !relayOnly || (callLink.isCaller && direct)
        callLink.turnHosts = turnHosts(servers)
        val iceServers = selectIceServers(servers, relayOnly = !callLink.mayGoDirect)
        callLink.iceServers = iceServers
        callLink.turnLifetimeSec = turnLifetime(iceServers)

        logInfo("ICE servers: ${iceServers.size}, relay only: $relayOnly")
        // Under a VPN on Wi-Fi, no mobile path beside it: it would go around the VPN (one that lets
        // apps do so), and show the other phone the mobile address in a direct call. Set for the
        // whole call: WebRTC can't change it later (SECURITY.md says what that leaves).
        val (network, vpn) = networkOnceKnown()
        callLink.network = network
        val aroundVpn = vpn && network != PushNetwork.MOBILE
        if (aroundVpn) logInfo("VPN on: no mobile path kept ready")
        check(link === callLink) { "Call ended while reading the network" }
        val voiceProcessing = startCallAudio(callIdAtStart, peerId)
        check(link === callLink) { "Call ended during audio setup" }
        val engine = WebRtcEngine(context, voiceProcessing, ignoreMobileData = aroundVpn)
        logInfo("Voice processing: ${engine.voiceProcessingDescription}")
        webRtcEngine = engine
        if (_callState.value?.callId != callIdAtStart || endCallGuard.get()) {
            // endCall() ran concurrently and may have missed this engine.
            if (webRtcEngine === engine) webRtcEngine = null
            engine.dispose()
            throw IllegalStateException("Call ended during setup")
        }

        // WebRTC calls these on its own threads: hop to the main thread, where the call's
        // state lives, and ignore them once this call is over.
        engine.onIceCandidate = { candidate ->
            scope.launch {
                if (link !== callLink) return@launch
                val type = candidateType(candidate.sdp)
                logInfo("Local ICE candidate: ${type ?: "?"}/${candidateFamily(candidate.sdp) ?: "?"} (generation ${callLink.localGen})")
                if (type != null && type != "relay") callLink.directCandidatesSent++
                val dto = IceCandidateDto(candidate.sdpMid, candidate.sdpMLineIndex, candidate.sdp, gen = callLink.localGen)
                sendSignal(peerId, "call_ice_candidate", callIdAtStart, json.encodeToString(dto))
            }
        }
        engine.onConnectionStateChange = { iceState ->
            scope.launch { onIceConnectionState(callLink, iceState) }
        }
        engine.onSelectedPairChanged = { local, remote ->
            scope.launch {
                if (link !== callLink) return@launch
                val path = classifyCallPath(local.sdp, remote.sdp, callLink.turnHosts)
                // Candidate types only: never log addresses.
                logInfo("Call path: ${candidateType(local.sdp) ?: "?"} -> ${candidateType(remote.sdp) ?: "?"} ($path)")
                _callState.update { if (it?.callId == callLink.callId) it.copy(path = path) else it }
                if (path == CallPath.DIRECT) {
                    keepTdlsOff(candidateAddress(remote.sdp))
                    callLink.peerLanAddresses.forEach(::keepTdlsOff)
                }
                if (path == CallPath.RELAYED && callLink.lastPath == CallPath.DIRECT) logDirectLoss(callLink)
                callLink.lastPath = path
                if (path == CallPath.RELAYED && callLink.direct) logPairsLater(callLink)
            }
        }
        engine.onFrameCryptionStateChange = { state ->
            logDebug("Frame cryption state: $state")
        }
        engine.createPeerConnection(iceServers.map { it.toWebRtc() }, relayOnly)

        // Enable frame-level E2E encryption on media tracks
        try {
            val sessionKeys = ensureSessionKeys(peerId)
            check(link === callLink) { "Call ended during setup" }
            val callId = callIdAtStart
            val mediaKey = deriveMediaKey(sessionKeys, callId)
            val callSalt = callId.toByteArray(Charsets.UTF_8)
            try {
                engine.enableFrameEncryption(mediaKey, callSalt)
            } finally {
                mediaKey.fill(0)
            }
            logDebug("Frame encryption enabled for call $callId")
        } catch (e: Exception) {
            logError("Failed to enable frame encryption", e)
            throw e // Fail the call — never allow unencrypted media
        }

        watchNetwork(callLink)
        watchSessions(callLink)
        return engine
    }

    private fun IceServerDto.toWebRtc(): PeerConnection.IceServer {
        val builder = PeerConnection.IceServer.builder(urls)
        username?.let { builder.setUsername(it) }
        credential?.let { builder.setPassword(it) }
        return builder.createIceServer()
    }

    private fun onIceConnectionState(callLink: CallLink, iceState: PeerConnection.IceConnectionState) {
        // Only this engine's call, and never revive one that already ended (the engine is
        // disposed asynchronously after endCall()).
        if (link !== callLink) return
        val state = _callState.value ?: return
        if (state.callId != callLink.callId || state.status in TERMINAL_STATUSES) return
        when (iceState) {
            PeerConnection.IceConnectionState.CONNECTED,
            PeerConnection.IceConnectionState.COMPLETED -> {
                callLink.lossJob?.cancel()
                callLink.lossJob = null
                callLink.showLossJob?.cancel()
                callLink.showLossJob = null
                val suspectedAt = callLink.loss.suspectedAt
                // Only a loss the call said gets the chime: a suspicion that came to nothing
                // (the audio never stopped) ends as quietly as it began.
                val said = callLink.loss.back()
                if (suspectedAt != null) {
                    val after = SystemClock.elapsedRealtime() - suspectedAt
                    logInfo(if (said) "Connection back after $after ms" else "Connection fine after $after ms: the call went on, nothing was said")
                }
                callLink.requestJob?.cancel()
                callLink.requestJob = null
                // While nothing arrives from the other phone, ICE saying "connected" proves
                // nothing (it said so for a moment after every restart while the other phone
                // was gone): the beeping goes on until its audio does (watchPeer).
                if (!state.peerUnreachable) {
                    stopReconnectTone(callLink)
                    // The beeping stops and the call celebrates being back.
                    if (said) callSounds.playReconnected()
                }
                val firstConnect = state.connectedAt == null
                _callState.value = state.copy(
                    status = CallStatus.CONNECTED,
                    connectedAt = state.connectedAt ?: System.currentTimeMillis(),
                    reconnecting = false,
                )
                if (firstConnect) {
                    callSounds.stopLoop()
                    callSounds.play(CallTone.CONNECTED)
                    scheduleCredentialRenewal(callLink)
                    logAudioRateLater(callLink)
                    watchPeer(callLink)
                    // Called from the first-message warning's "Verify by phone": open the check now.
                    if (VerifyOnConnect.take(state.peerId)) startVerification()
                }
            }
            PeerConnection.IceConnectionState.DISCONNECTED,
            PeerConnection.IceConnectionState.FAILED -> {
                if (state.connectedAt == null) {
                    // ICE can fail on just one phone. Tell the peer before teardown
                    // rather than leaving it to wait for its own connect timeout.
                    if (iceState == PeerConnection.IceConnectionState.FAILED) {
                        sendEndSignal(state.peerId, "call_hangup", callLink.callId)
                        endCall(if (state.relayUnavailable) CallStatus.NO_RELAY else CallStatus.FAILED, callLink.callId)
                    }
                    return
                }
                val failed = iceState == PeerConnection.IceConnectionState.FAILED
                // "Disconnected" is three checks unanswered: often a short gap that is already
                // over, a few lost packets, or the other phone hanging up, while the audio plays
                // on or the call is about to end. So it isn't said before it shows ([ConnectionLoss]).
                onConnectionLost(callLink, iceState.name, byIce = true, certain = failed)
                // What phase 1 can't heal (both phones moved, candidates lost to a dead
                // socket, the relay restarted) takes new ICE credentials and candidates.
                if (callLink.isCaller) {
                    scheduleRestart(
                        callLink,
                        if (failed) "connection failed" else "connection lost",
                        delayMs = if (failed) 0 else DISCONNECT_GRACE_MS,
                        onlyIfLost = true,
                    )
                } else {
                    startRestartRequests(callLink, state.peerId, failed)
                }
            }
            else -> {}
        }
    }

    /**
     * A connected call may have lost its connection (ICE says so, or the phone's network
     * changed). Both phones keep gathering candidates on whatever network they have, so the call
     * can come back by itself; give it [CONNECTION_LOSS_TIMEOUT_MS], then end it and tell the peer.
     *
     * The call says "Reconnecting…" and beeps only once the loss shows ([ConnectionLoss]): at
     * once when [certain], else when the other phone's audio has stopped (listenForLoss asks) or
     * ICE has kept reporting the loss ([byIce]) for [LOSS_SHOWN_AFTER_ICE_MS].
     */
    private fun onConnectionLost(callLink: CallLink, reason: String, byIce: Boolean = false, certain: Boolean = false) {
        val networkChangeOnly = callLink.loss.byNetworkChangeOnly
        if (callLink.loss.suspect(SystemClock.elapsedRealtime(), byIce = byIce, certain = certain)) {
            callLink.lossReasons.clear()
            callLink.lossReasons += reason
            logInfo("Connection in doubt ($reason)")
        } else if (callLink.lossReasons.add(reason)) {
            logInfo("Connection in doubt: also $reason")
        }
        callSounds.prepare()
        // Certain, or reported by ICE for long enough already: said without listening first.
        showLossIfDue(callLink, silentMs = null)
        // Else it depends on whether the other phone is still heard.
        listenForLoss(callLink)
        if (byIce && !callLink.loss.shown && callLink.showLossJob?.isActive != true) {
            callLink.showLossJob = scope.launch {
                kotlinx.coroutines.delay(LOSS_SHOWN_AFTER_ICE_MS)
                // The delay's clock and the loss's can be a millisecond apart: look again until
                // it is said, or ICE reports the connection back.
                while (link === callLink && callLink.loss.lostByIce && !callLink.loss.shown) {
                    showLossIfDue(callLink, silentMs = null)
                    kotlinx.coroutines.delay(SHOW_LOSS_RECHECK_MS)
                }
            }
        }
        if (networkChangeOnly && (byIce || certain)) {
            // Until now only our network had changed, which can't end the call (below): the
            // limit counts from this (ICE's report, or the network gone), not from that change.
            callLink.lossJob?.cancel()
            callLink.lossJob = null
        }
        if (callLink.lossJob != null) return
        callLink.lossJob = scope.launch {
            kotlinx.coroutines.delay(CONNECTION_LOSS_TIMEOUT_MS)
            val current = _callState.value
            if (link !== callLink || current == null || current.callId != callLink.callId || !callLink.loss.suspected) {
                return@launch
            }
            // Only our network changed, ICE never reported the path lost and says connected:
            // the connection isn't what is missing. Either the suspicion was never looked into
            // (the network kept changing), or nothing is heard, and that is the other phone's
            // silence, with its own limits (watchPeer: PEER_UNREACHABLE_MS, PEER_GONE_MS).
            if (callLink.loss.byNetworkChangeOnly) {
                // A loss ICE reports later gets its own time.
                callLink.lossJob = null
                if (iceSaysConnected()) {
                    logInfo("Connection not reported lost by ICE in ${CONNECTION_LOSS_TIMEOUT_MS / 1000} s: the call stays")
                } else {
                    // ICE has stopped saying connected this moment, and its report isn't
                    // handled yet: that loss gets its own time too.
                    onConnectionLost(callLink, "ICE no longer connected", byIce = true)
                }
                return@launch
            }
            logWarn("Connection not back after ${CONNECTION_LOSS_TIMEOUT_MS / 1000} s: ending the call")
            // endCall() cancels this job: the hangup goes from its own coroutine.
            sendEndSignal(current.peerId, "call_hangup", callLink.callId)
            endCall(CallStatus.FAILED, callLink.callId)
        }
    }

    /**
     * While a loss is suspected: reads every [LOSS_LISTEN_INTERVAL_MS] whether audio still
     * arrives from the other phone, and says the loss once the silence shows it. Read from the
     * moment of suspicion, and not on a schedule of its own: ICE reports a gap of a second or
     * two only after it is over (its checks stop for most of a second once the path is back,
     * and the two seconds run out meanwhile), and by then audio arrives again. The readings go
     * on after the loss is said, so that "heard again" (watchForRecovery) always compares two
     * readings close together, never one with watchPeer's from before the audio stopped. A
     * call that suspects nothing reads no more than watchPeer does.
     */
    private fun listenForLoss(callLink: CallLink) {
        if (callLink.listenJob?.isActive == true) return
        callLink.listenJob = scope.launch {
            while (link === callLink && callLink.loss.suspected) {
                val silentMs = askPeerSilence(callLink)?.silentMs
                if (link !== callLink) return@launch
                showLossIfDue(callLink, silentMs)
                kotlinx.coroutines.delay(LOSS_LISTEN_INTERVAL_MS)
            }
        }
    }

    /**
     * Says the connection is lost ("Reconnecting…", the beeps) if it is suspected and the loss
     * now shows. [silentMs]: how long nothing has arrived from the other phone, read just now;
     * null when not read.
     */
    private fun showLossIfDue(callLink: CallLink, silentMs: Long?) {
        val state = _callState.value ?: return
        if (link !== callLink || state.callId != callLink.callId || state.status in TERMINAL_STATUSES) return
        val why = when (callLink.loss.showsNow(SystemClock.elapsedRealtime(), silentMs) ?: return) {
            LossShown.CERTAIN -> "for certain"
            LossShown.SILENCE -> "nothing heard for $silentMs ms"
            LossShown.ICE -> "reported by ICE for ${LOSS_SHOWN_AFTER_ICE_MS} ms"
        }
        logInfo("Connection lost (${callLink.lossReasons.joinToString(", ")}; $why): reconnecting")
        _callState.value = state.copy(reconnecting = true)
        startReconnectTone(callLink)
    }

    /** A reading of how long nothing has arrived from the other phone; [silentMs] is null before the call's audio is watched. */
    private class SilenceAnswer(val silentMs: Long?)

    /**
     * Reads now how much audio has arrived from the other phone, into the call's
     * [PeerAudioWatch], and gives the silence its readings have seen: 0 when audio came since
     * the reading before. On the phone's steady clock; WebRTC's own times for the last packet
     * move with the wall clock, which Android may set during a call. Null when the reading
     * doesn't come in time.
     */
    private suspend fun askPeerSilence(callLink: CallLink): SilenceAnswer? {
        val received = audioBytesNow()?.second ?: return null
        if (link !== callLink) return null
        val watch = callLink.audioWatch ?: return SilenceAnswer(null)
        watch.silentFor(received, SystemClock.elapsedRealtime())
        return SilenceAnswer(watch.silentAtLastReading)
    }

    private fun iceSaysConnected(): Boolean {
        val ice = webRtcEngine?.iceConnectionState()
        return ice == PeerConnection.IceConnectionState.CONNECTED || ice == PeerConnection.IceConnectionState.COMPLETED
    }

    /**
     * Follows the default network during the call. After a switch (Wi-Fi <-> mobile) the
     * relay socket is likely dead, and the peer's candidates and hangup arrive over it.
     */
    private fun watchNetwork(callLink: CallLink) {
        if (link !== callLink) return
        callLink.networkJob?.cancel()
        callLink.networkJob = scope.launch {
            val tracker = NetworkChangeTracker()
            networkMonitor.defaultNetwork.takeWhile { link === callLink }.collect { network ->
                val event = tracker.update(network)
                if (event == NetworkEvent.NONE) return@collect
                val before = callLink.network
                if (event != NetworkEvent.LOST) callLink.network = networkNow().first
                val state = _callState.value
                val connected = state != null && state.callId == callLink.callId &&
                    state.status == CallStatus.CONNECTED && state.connectedAt != null
                if (event == NetworkEvent.LOST) {
                    // A check left from an earlier change mustn't call this fine on ICE's word,
                    // which is out of date.
                    logInfo("Network lost during the call")
                    callLink.recoveryJob?.cancel()
                    callLink.carryOnJob?.cancel()
                    // No network at all: say it. But leaving Wi-Fi with
                    // mobile data ready, Android reports the loss a tenth of a second before the
                    // new network, and the call may carry on over that one.
                    if (connected) {
                        callLink.networkGoneJob?.cancel()
                        callLink.networkGoneJob = scope.launch {
                            kotlinx.coroutines.delay(NETWORK_GONE_AFTER_MS)
                            // The call has its own mobile network: it can carry on before Android
                            // names that the default. If it stops later, ICE reports it.
                            if (mobilePathReady() && audioStillArrives(HEARD_AFTER_MOVE_MS) { audioBytesNow()?.second }) return@launch
                            if (link === callLink) onConnectionLost(callLink, "network lost", certain = true)
                        }
                    }
                    return@collect
                }
                callLink.networkGoneJob?.cancel()
                logInfo("Network ${if (event == NetworkEvent.SWITCHED) "changed" else "back"} during the call: reconnecting to the relay")
                webSocketClient.ensureConnected(urgent = true)
                // A loss that was certain while there was no network is a suspicion again.
                callLink.loss.networkBack()
                if (connected) {
                    // The call's path may have gone with the old network, so the work to get
                    // it back starts now. But it may as well carry on (the call was on another
                    // network, or the old one is still there): the call says "Reconnecting…"
                    // only if the other phone's audio stops ([ConnectionLoss]).
                    onConnectionLost(callLink, if (event == NetworkEvent.SWITCHED) "network changed" else "network back")
                    watchForRecovery(callLink)
                    onOwnNetworkChange(callLink, leftWifi = before == PushNetwork.WIFI)
                } else {
                    callLink.setupRestartNeeded = true
                    recoverSetup(callLink)
                }
            }
        }
    }

    private var toneGenerator: ToneGenerator? = null
    private val callSounds = CallSounds(scope)

    /**
     * While the connection is lost, a soft double beep every [RECONNECT_TONE_INTERVAL_MS] in
     * the call's audio, so it's clear the silence is the connection and that it's being fixed.
     */
    private fun startReconnectTone(callLink: CallLink) {
        if (callLink.toneJob?.isActive == true) return
        callLink.toneJob = scope.launch {
            val tone = toneGenerator ?: try {
                ToneGenerator(AudioManager.STREAM_VOICE_CALL, RECONNECT_TONE_VOLUME).also { toneGenerator = it }
            } catch (e: RuntimeException) {
                logWarn("No reconnecting tone: ${e.message}")
                return@launch
            }
            while (link === callLink && _callState.value?.let { it.reconnecting || it.peerUnreachable } == true) {
                tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 300)
                kotlinx.coroutines.delay(RECONNECT_TONE_INTERVAL_MS)
            }
        }
    }

    private fun stopReconnectTone(callLink: CallLink) {
        callLink.toneJob?.cancel()
        callLink.toneJob = null
        toneGenerator?.stopTone()
    }

    private fun releaseTones() {
        toneGenerator?.release()
        toneGenerator = null
    }

    /**
     * Both phones agreed to a direct call, yet it runs over the relay: once ICE has had time to
     * try, log how the direct pairs fared (counts and states only), to tell a network that
     * blocks direct paths from a problem on our side.
     */
    /**
     * Logs the audio bitrate both ways once, a little after the call connects: shows whether HD
     * is in effect. Counts RTP payload, so the frame encryption adds about 12 kbit/s. Then logs
     * how loud the voice arrives and what the leveler adds, every half minute.
     */
    /**
     * Watches that audio keeps arriving from the other phone, and says so when it doesn't.
     *
     * ICE alone can't tell. On 2026-11-20 the other phone disappeared mid-call (an emulator that
     * was shut down). After every ICE restart, the connection reported itself back for a moment,
     * which reset the loss timeout and cleared "Reconnecting…" each time. The call went on for 17
     * minutes with nobody there, and the screen showed nothing wrong.
     *
     * The other phone sends audio as long as it's in the call ([PeerAudioWatch]). After
     * [PEER_UNREACHABLE_MS] without any, the call shows it can't reach the other phone and beeps.
     * After [PEER_GONE_MS], it ends ([CallStatus.PEER_GONE]).
     */
    private fun watchPeer(callLink: CallLink) {
        callLink.peerWatchJob?.cancel()
        callLink.peerWatchJob = scope.launch {
            val watch = PeerAudioWatch(SystemClock.elapsedRealtime())
            callLink.audioWatch = watch
            while (link === callLink) {
                kotlinx.coroutines.delay(PEER_CHECK_INTERVAL_MS)
                // No reading (stats didn't come): neither silence nor audio.
                val received = audioBytesNow()?.second ?: continue
                if (link !== callLink) return@launch
                val state = _callState.value ?: return@launch
                if (state.callId != callLink.callId || state.status != CallStatus.CONNECTED) continue
                val silentFor = watch.silentFor(received, SystemClock.elapsedRealtime())
                when (peerVerdict(silentFor)) {
                    PeerVerdict.PRESENT -> if (state.peerUnreachable) {
                        logInfo("Audio from the other phone again")
                        _callState.value = state.copy(peerUnreachable = false)
                        if (!state.reconnecting) {
                            stopReconnectTone(callLink)
                            callSounds.playReconnected()
                        }
                    }
                    PeerVerdict.UNREACHABLE -> if (!state.peerUnreachable) {
                        logWarn("Nothing from the other phone for ${silentFor / 1000} s")
                        _callState.value = state.copy(peerUnreachable = true)
                        callSounds.prepare()
                        startReconnectTone(callLink)
                    }
                    PeerVerdict.GONE -> {
                        logWarn("Nothing from the other phone for ${silentFor / 1000} s: ending the call")
                        // endCall() cancels this job: the hangup goes from its own coroutine.
                        sendEndSignal(state.peerId, "call_hangup", callLink.callId)
                        endCall(CallStatus.PEER_GONE, callLink.callId)
                        return@launch
                    }
                }
            }
        }
    }

    private fun logAudioRateLater(callLink: CallLink) {
        callLink.audioLogJob?.cancel()
        callLink.audioLogJob = scope.launch {
            kotlinx.coroutines.delay(AUDIO_LOG_DELAY_MS)
            if (link !== callLink) return@launch
            val first = audioBytesNow()
            val from = SystemClock.elapsedRealtime()
            kotlinx.coroutines.delay(AUDIO_LOG_WINDOW_MS)
            if (link !== callLink) return@launch
            val second = audioBytesNow()
            if (first != null && second != null) {
                val seconds = (SystemClock.elapsedRealtime() - from) / 1000.0
                fun kbps(bytes: Long) = (bytes * 8 / seconds / 1000).toInt()
                logInfo(
                    "Audio: sending ${kbps(second.first - first.first)} kbit/s, receiving " +
                        "${kbps(second.second - first.second)} kbit/s " +
                        "(${if (callLink.quality >= CallQuality.HIGH) "HD" else "standard"}, payload with encryption)",
                )
            }
            // DTLS 1.3 (FEFC) is what its post-quantum key exchange needs; which one it took isn't in the stats.
            webRtcEngine?.transportSecurity { version, cipher -> logInfo("WebRTC's own encryption: DTLS $version, $cipher") }
            while (link === callLink) {
                logInfo("Voice: ${voiceLevelText()}")
                kotlinx.coroutines.delay(VOICE_LOG_INTERVAL_MS)
            }
        }
    }

    /** Audio bytes sent and received so far, or null when the stats don't come. */
    private suspend fun audioBytesNow(): Pair<Long, Long>? {
        val engine = webRtcEngine ?: return null
        val result = kotlinx.coroutines.CompletableDeferred<Pair<Long, Long>>()
        engine.audioBytes { sent, received -> result.complete(sent to received) }
        return kotlinx.coroutines.withTimeoutOrNull(STATS_TIMEOUT_MS) { result.await() }
    }

    private fun logPairsLater(callLink: CallLink) {
        callLink.pairLogJob?.cancel()
        callLink.pairLogJob = scope.launch {
            kotlinx.coroutines.delay(PAIR_LOG_DELAY_MS)
            val engine = webRtcEngine
            if (link !== callLink || engine == null || _callState.value?.path != CallPath.RELAYED) return@launch
            engine.candidatePairs { pairs ->
                scope.launch {
                    if (link === callLink) logInfo("Direct call over the relay: ${summarizeCandidatePairs(pairs, callLink.turnHosts)}")
                }
            }
        }
    }

    /**
     * A direct path was lost and the call went over the relay: log what the direct pairs' checks
     * and packets did then and a few seconds later. Whether the other phone's checks still arrive
     * tells a path broken one way from one the other phone gave up on. Counts only.
     */
    private fun logDirectLoss(callLink: CallLink) {
        callLink.directLossLogJob?.cancel()
        callLink.directLossLogJob = scope.launch {
            for ((label, wait) in listOf("now" to 0L, "${DIRECT_LOSS_RECHECK_MS / 1000} s later" to DIRECT_LOSS_RECHECK_MS)) {
                kotlinx.coroutines.delay(wait)
                val engine = webRtcEngine
                if (link !== callLink || engine == null) return@launch
                engine.candidatePairs { pairs ->
                    scope.launch {
                        if (link === callLink) {
                            logInfo("Direct path lost, $label: ${describeDirectPairs(pairs, callLink.turnHosts)}")
                        }
                    }
                }
            }
        }
    }

    // --- ICE restarts. Only between apps that both announced CAPS_ICE_RESTART. ---

    private fun finishInitialExchange(callLink: CallLink) {
        callLink.initialExchangeDone = true
        if (!callLink.hasTurn) callLink.setupRestartNeeded = true
        recoverSetup(callLink)
    }

    /** A restart needs generation zero in place, even if the network changed while ringing. */
    private fun recoverSetup(callLink: CallLink) {
        if (link !== callLink || !callLink.initialExchangeDone || !callLink.setupRestartNeeded) return
        if (!supportsIceRestart(callLink.peerCaps)) return
        callLink.setupRestartNeeded = false
        if (callLink.isCaller) {
            scheduleRestart(callLink, "call setup")
        } else {
            val peerId = _callState.value?.peerId ?: return
            scope.launch { sendRestartRequest(callLink, peerId) }
        }
    }

    /**
     * Established call, and this phone moved to another network: restart ICE, unless it moved from
     * Wi-Fi to mobile data and the call carries on there, over the path kept ready beside Wi-Fi.
     *
     * A restart would silence such a call (2026-12-22, about 3 s in a test call): ICE
     * moves to a new path on the same network, and the other phone sends nothing over it before
     * it has the restart's offer, which waits for the relay to be reachable again. If the call
     * goes quiet after all, the restart comes then, from here or from ICE's report.
     *
     * A move to Wi-Fi always restarts: the mobile path stays up meanwhile, and the call should
     * leave mobile data. So does a call ICE had already reported lost before the move (that
     * report's own restart went over the old network), one with no working mobile path, and one
     * under a VPN, whose old path may be outside it.
     */
    private fun onOwnNetworkChange(callLink: CallLink, leftWifi: Boolean) {
        callLink.carryOnJob?.cancel()
        if (!leftWifi || networkNow() != PushNetwork.MOBILE to false || callLink.loss.lostByIce) {
            restartForNetworkChange(callLink)
            return
        }
        // The caller picks the path (ICE's controlling side). A caller that moved is heard at once
        // on the new one; when the callee moved, the caller first has to miss it on the old one.
        val heardWithinMs = if (callLink.isCaller) HEARD_AFTER_MOVE_MS else HEARD_AFTER_CALLEE_MOVE_MS
        callLink.carryOnJob = scope.launch {
            if (mobilePathReady() && audioStillArrives(heardWithinMs) { audioBytesNow()?.second }) {
                if (link !== callLink) return@launch
                // One already under way is still finished (watchSessions): the phones must agree on it.
                logInfo("The call carries on over mobile data: no new ICE restart")
                kotlinx.coroutines.delay(CARRY_ON_CHECK_MS)
                // Heard since (watchForRecovery), or ICE reported a loss, which restarts by itself.
                if (!callLink.loss.suspected || callLink.loss.lostByIce) return@launch
            }
            if (link === callLink) restartForNetworkChange(callLink)
        }
    }

    /** The network the phone is on (beneath a VPN), and whether a VPN is on. */
    private fun networkNow(): Pair<PushNetwork, Boolean> = runCatching {
        PushConditions.networkNow(context.getSystemService(ConnectivityManager::class.java))
    }.getOrDefault(PushNetwork.UNKNOWN to false)

    /** [networkNow], asked again for up to a second while Android can't tell (a VPN or network just changing). */
    private suspend fun networkOnceKnown(): Pair<PushNetwork, Boolean> {
        repeat(NETWORK_READS) {
            val now = networkNow()
            if (now.first != PushNetwork.UNKNOWN && now.first != PushNetwork.NONE) return now
            kotlinx.coroutines.delay(NETWORK_READ_EVERY_MS)
        }
        return networkNow()
    }

    private suspend fun mobilePathReady(): Boolean {
        val engine = webRtcEngine ?: return false
        val pairs = kotlinx.coroutines.CompletableDeferred<List<CandidatePairState>>()
        engine.candidatePairs { pairs.complete(it) }
        return kotlinx.coroutines.withTimeoutOrNull(MOBILE_PATH_READ_MS) { mobilePathReady(pairs.await()) } ?: false
    }

    /** The caller restarts, the callee asks until the connection returns. */
    private fun restartForNetworkChange(callLink: CallLink) {
        if (callLink.isCaller) {
            scheduleRestart(callLink, "network change")
            return
        }
        val peerId = _callState.value?.peerId ?: return
        startRestartRequests(callLink, peerId, failed = true, fresh = true)
    }

    /**
     * Our network changed, and the call suspects its connection before ICE noticed anything. If
     * the call carried on regardless (its path survived the switch), ICE never reports a drop,
     * and so never a recovery: the suspicion ends here, once ICE says connected and the other
     * phone is heard (audio came within the last [LOSS_HEARD_WITHIN_MS], by readings taken
     * here). When [RECOVERY_ASKS_UNANSWERED] readings in a row don't come, ICE's word is taken,
     * as it was before.
     *
     * ICE saying "connected" isn't enough: it goes on saying so for two to three seconds after a
     * path died (three checks unanswered), which used to end "Reconnecting…" with the chime in
     * the middle of a real switch, a moment before ICE reported the loss. While nothing is heard
     * the suspicion stays; it can't end the call by itself (see the 30 s limit in
     * [onConnectionLost]).
     */
    private fun watchForRecovery(callLink: CallLink) {
        callLink.recoveryJob?.cancel()
        callLink.recoveryJob = scope.launch {
            kotlinx.coroutines.delay(RECOVERY_CHECK_DELAY_MS)
            var unanswered = 0
            while (link === callLink && callLink.loss.suspected) {
                val answer = askPeerSilence(callLink)
                if (link !== callLink || !callLink.loss.suspected) break
                // No reading says nothing about the other phone: read again, a few times.
                if (answer != null) {
                    unanswered = 0
                } else if (++unanswered < RECOVERY_ASKS_UNANSWERED) {
                    kotlinx.coroutines.delay(RECOVERY_POLL_MS)
                    continue
                }
                val silentMs = answer?.silentMs
                val heard = silentMs == null || silentMs < LOSS_HEARD_WITHIN_MS
                val ice = webRtcEngine?.iceConnectionState()
                if (heard && (ice == PeerConnection.IceConnectionState.CONNECTED || ice == PeerConnection.IceConnectionState.COMPLETED)) {
                    onIceConnectionState(callLink, ice)
                    break
                }
                kotlinx.coroutines.delay(RECOVERY_POLL_MS)
            }
        }
    }

    /**
     * A fresh relay socket during a call. Whatever the peer sent us meanwhile may have gone into
     * the dead one (the relay still counted it as connected): the caller sends its unanswered
     * restart offer again, the callee asks again while the connection is lost.
     */
    private fun watchSessions(callLink: CallLink) {
        if (link !== callLink) return
        callLink.sessionJob?.cancel()
        callLink.sessionJob = scope.launch {
            var last = webSocketClient.sessionEpoch.value
            webSocketClient.sessionEpoch.takeWhile { link === callLink }.collect { epoch ->
                if (epoch <= last) return@collect
                last = epoch
                val state = _callState.value ?: return@collect
                if (!supportsIceRestart(callLink.peerCaps)) return@collect
                if (state.connectedAt == null && !callLink.hasTurn && !callLink.restarts.isPending) {
                    callLink.setupRestartNeeded = true
                    recoverSetup(callLink)
                }
                if (callLink.isCaller) {
                    if (callLink.restarts.isPending) {
                        resendRestartOffer(callLink, state.peerId, callLink.restarts.currentGen)
                    }
                } else if (callLink.loss.suspected && (callLink.carryOnJob?.isActive != true || callLink.loss.lostByIce)) {
                    sendRestartRequest(callLink, state.peerId)
                }
            }
        }
    }

    /**
     * Caller: restart ICE after [delayMs]. [onlyIfLost]: not if the connection came back
     * meanwhile. A waiting restart is only replaced by an immediate one.
     */
    private fun scheduleRestart(
        callLink: CallLink,
        reason: String,
        delayMs: Long = 0,
        onlyIfLost: Boolean = false,
    ) {
        if (!callLink.isCaller || !supportsIceRestart(callLink.peerCaps) || link !== callLink) return
        val immediate = delayMs == 0L
        if (callLink.restartTimer?.isActive == true && !immediate) return
        callLink.restartTimer?.cancel()
        callLink.restartTimer = scope.launch {
            if (delayMs > 0) kotlinx.coroutines.delay(delayMs)
            if (link !== callLink) return@launch
            if (onlyIfLost && !callLink.loss.suspected) return@launch
            // Set for a loss that is over, and the phone moved to mobile data since: that check decides.
            if (onlyIfLost && callLink.carryOnJob?.isActive == true && !callLink.loss.lostByIce) return@launch
            // Its own coroutine: replacing the timer must not cancel a restart under way.
            scope.launch { performRestart(callLink, reason) }
        }
    }

    /** Caller: new ICE credentials and candidates, offered to the callee as the next generation. */
    private suspend fun performRestart(callLink: CallLink, reason: String) {
        val peerId = _callState.value?.peerId ?: return
        val offer = callLink.sdpMutex.withLock {
            val engine = webRtcEngine
            val state = _callState.value
            if (link !== callLink || engine == null || state == null || state.status in TERMINAL_STATUSES) return
            val gen = callLink.restarts.beginRestart(SystemClock.elapsedRealtime()) ?: run {
                logInfo("ICE restart ($reason) skipped: one just started")
                return
            }
            renewTurnCredentialsIfDue(callLink, engine)
            if (link !== callLink) return
            // Before the offer is set: candidates of the new generation must carry its number.
            callLink.localGen = gen
            engine.restartIce()
            val sdp = try {
                engine.createOffer()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logWarn("ICE restart $gen ($reason): no offer: ${e.message}")
                return
            }
            logInfo("ICE restart $gen ($reason): sending the offer")
            IceRestartPayload(IceRestartPayload.OFFER, gen, sdp)
        }
        sendRestartSignal(callLink, peerId, offer)
        startRetransmits(callLink, peerId, offer.gen)
    }

    /** Caller: the offer may have gone into the callee's dead socket; send it again until answered. */
    private fun startRetransmits(callLink: CallLink, peerId: String, gen: Int) {
        callLink.retransmitJob?.cancel()
        callLink.retransmitJob = scope.launch {
            while (link === callLink && callLink.restarts.currentGen == gen && callLink.restarts.isRetransmitting) {
                kotlinx.coroutines.delay(RETRANSMIT_TICK_MS)
                if (callLink.restarts.retransmitDue(SystemClock.elapsedRealtime())) resendRestartOffer(callLink, peerId, gen)
            }
        }
    }

    /** Caller: the offer of [gen] again, with the candidates gathered since, unless a newer one replaced it. */
    private suspend fun resendRestartOffer(callLink: CallLink, peerId: String, gen: Int) {
        val sdp = callLink.sdpMutex.withLock {
            if (callLink.restarts.currentGen != gen || !callLink.restarts.isPending) return
            webRtcEngine?.localDescriptionSdp() ?: return
        }
        logInfo("ICE restart $gen: no answer yet, sending the offer again")
        sendRestartSignal(callLink, peerId, IceRestartPayload(IceRestartPayload.OFFER, gen, sdp))
    }

    /** A call_ice_restart from the peer: an offer (to the callee), an answer or a request (to the caller). */
    private suspend fun processRestartSignal(signal: CallSignalDto) {
        val callLink = link?.takeIf { it.callId == signal.callId } ?: return
        val payload = json.decodeFromString<IceRestartPayload>(
            decryptPayload(signal.senderId, signal.callId, signal.encryptedPayload),
        )
        when (payload.kind) {
            IceRestartPayload.OFFER -> if (!callLink.isCaller) answerRestart(callLink, signal.senderId, payload)
            IceRestartPayload.ANSWER -> if (callLink.isCaller) applyRestartAnswer(callLink, payload)
            IceRestartPayload.REQUEST -> if (callLink.isCaller) onRestartRequested(callLink, signal.senderId, payload)
            else -> logDebug("Ignoring call_ice_restart of an unknown kind")
        }
    }

    /** Callee: apply the caller's restart offer and answer it (again, if our answer got lost). */
    private suspend fun answerRestart(callLink: CallLink, peerId: String, offer: IceRestartPayload) {
        val answer = callLink.sdpMutex.withLock {
            val engine = webRtcEngine
            // Not before the call itself was answered (generation 0 applied).
            if (link !== callLink || engine == null || callLink.gate.appliedGen < 0) return
            when (callLink.restarts.onOffer(offer.gen)) {
                RestartNegotiator.OfferAction.IGNORE -> {
                    logDebug("Ignoring an old ICE restart offer")
                    return
                }
                RestartNegotiator.OfferAction.RESEND_ANSWER -> {
                    logInfo("ICE restart ${offer.gen}: offer again, sending the answer again")
                    engine.localDescriptionSdp() ?: return
                }
                RestartNegotiator.OfferAction.APPLY -> {
                    renewTurnCredentialsIfDue(callLink, engine)
                    if (link !== callLink) return
                    val previousGen = callLink.localGen
                    callLink.localGen = offer.gen
                    val sdp = try {
                        engine.handleRemoteOffer(offer.sdp)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        callLink.localGen = previousGen
                        logWarn("ICE restart ${offer.gen}: could not answer: ${e.message}")
                        return
                    }
                    callLink.restarts.offerApplied(offer.gen)
                    applyCandidates(callLink.gate.onRemoteApplied(offer.gen))
                    logInfo("ICE restart ${offer.gen}: answering")
                    sdp
                }
            }
        }
        sendRestartSignal(callLink, peerId, IceRestartPayload(IceRestartPayload.ANSWER, offer.gen, answer))
    }

    /** Caller: the callee answered a restart. */
    private suspend fun applyRestartAnswer(callLink: CallLink, answer: IceRestartPayload) {
        callLink.sdpMutex.withLock {
            val engine = webRtcEngine
            if (link !== callLink || engine == null) return
            if (!callLink.restarts.onAnswer(answer.gen)) {
                logDebug("Ignoring an old ICE restart answer")
                return
            }
            callLink.retransmitJob?.cancel()
            try {
                engine.handleRemoteAnswer(answer.sdp)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logWarn("ICE restart ${answer.gen}: could not apply the answer: ${e.message}")
                return
            }
            applyCandidates(callLink.gate.onRemoteApplied(answer.gen))
            logInfo("ICE restart ${answer.gen}: answered")
        }
    }

    /** Caller: the callee lost the connection and asks for a restart. */
    private suspend fun onRestartRequested(callLink: CallLink, peerId: String, request: IceRestartPayload) {
        if (!callLink.initialExchangeDone) {
            // The request can overtake the answer, particularly on a new socket.
            callLink.setupRestartNeeded = true
            return
        }
        val current = callLink.restarts.currentGen
        when {
            // It has our latest restart and still no connection: another one.
            request.gen >= current -> scheduleRestart(callLink, "the other phone asked")
            // It hasn't got our latest offer: send it again now.
            callLink.restarts.isPending -> resendRestartOffer(callLink, peerId, current)
            else -> logDebug("Ignoring an old ICE restart request")
        }
    }

    /**
     * Callee: while the connection is lost, ask the caller every few seconds to restart.
     * [fresh]: start over now (our network just changed), even if requests are already going.
     */
    private fun startRestartRequests(callLink: CallLink, peerId: String, failed: Boolean, fresh: Boolean = false) {
        if (callLink.isCaller || !supportsIceRestart(callLink.peerCaps)) return
        if (callLink.requestJob?.isActive == true && !fresh) return
        callLink.requestJob?.cancel()
        callLink.requestJob = scope.launch {
            // A very short drop can heal by itself.
            if (!failed) kotlinx.coroutines.delay(DISCONNECT_GRACE_MS)
            var sent = 0
            while (link === callLink && callLink.loss.suspected) {
                // Only our network changed, and ICE says connected: the caller has been asked
                // once, for the new network. More requests wait for ICE to report a loss, which
                // starts them again (onIceConnectionState).
                if (sent > 0 && callLink.loss.byNetworkChangeOnly && iceSaysConnected()) break
                sendRestartRequest(callLink, peerId)
                // Quick at first, then spaced out: the relay takes 100 signals a minute.
                kotlinx.coroutines.delay(RESTART_REQUEST_INTERVALS_MS[sent.coerceAtMost(RESTART_REQUEST_INTERVALS_MS.lastIndex)])
                sent++
            }
        }
    }

    private suspend fun sendRestartRequest(callLink: CallLink, peerId: String) {
        logInfo("Asking the other phone to restart ICE")
        sendRestartSignal(callLink, peerId, IceRestartPayload(IceRestartPayload.REQUEST, callLink.restarts.currentGen))
    }

    private suspend fun sendRestartSignal(callLink: CallLink, peerId: String, payload: IceRestartPayload) {
        // Never to an app that doesn't know the signal type.
        if (link !== callLink || !supportsIceRestart(callLink.peerCaps)) return
        sendSignal(peerId, "call_ice_restart", callLink.callId, json.encodeToString(payload))
    }

    private suspend fun fetchTurnServers(): List<IceServerDto>? = try {
        apiService.getIceServers().iceServers
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logWarn("Could not refresh the ICE servers: ${e.message}")
        null
    }

    /** A failed initial fetch leaves no expiry to check. Try our relay again on restart. */
    private suspend fun renewTurnCredentialsIfDue(callLink: CallLink, engine: WebRtcEngine) {
        val nowSec = System.currentTimeMillis() / 1000
        if (callLink.hasTurn && !turnCredentialExpiresSoon(callLink.iceServers, nowSec, turnRenewMarginSec(callLink.turnLifetimeSec))) return
        val servers = fetchTurnServers() ?: return
        if (link !== callLink || webRtcEngine !== engine) return
        val selected = selectIceServers(servers, relayOnly = !callLink.mayGoDirect)
        if (selected.none { isTurnUrl(it.urls) }) return
        // A cached, already due response must not reset the timer to fire immediately.
        val expiry = turnCredentialExpiry(selected)
        if (expiry != null && expiry <= System.currentTimeMillis() / 1000) return
        if (engine.updateIceServers(selected.map { it.toWebRtc() })) {
            callLink.hasTurn = true
            _callState.update { if (it?.callId == callLink.callId) it.copy(relayUnavailable = false) else it }
            callLink.iceServers = selected
            callLink.turnLifetimeSec = turnLifetime(selected)
            callLink.turnHosts = turnHosts(servers)
            logInfo("TURN credentials renewed")
            scheduleCredentialRenewal(callLink)
        }
    }

    /** How long credentials just fetched last (by this phone's clock); an hour when unknown. */
    private fun turnLifetime(servers: List<IceServerDto>): Long {
        val expiry = turnCredentialExpiry(servers) ?: return DEFAULT_TURN_LIFETIME_S
        return (expiry - System.currentTimeMillis() / 1000).coerceAtLeast(1)
    }

    /** Before the TURN credentials expire, restart ICE to renew them (the callee asks the caller). */
    private fun scheduleCredentialRenewal(callLink: CallLink) {
        if (!supportsIceRestart(callLink.peerCaps) || link !== callLink) return
        callLink.credentialJob?.cancel()
        val expiry = turnCredentialExpiry(callLink.iceServers) ?: return
        val delayMs = ((expiry - turnRenewLeadSec(callLink.turnLifetimeSec)) * 1000 - System.currentTimeMillis()).coerceAtLeast(0)
        callLink.credentialJob = scope.launch {
            // The restart is asynchronous. Only installing new credentials replaces
            // this job; a lost request or failed fetch must leave another attempt.
            awaitTurnRenewal(delayMs) {
                val peerId = _callState.value?.peerId ?: return@awaitTurnRenewal false
                if (link !== callLink) return@awaitTurnRenewal false
                if (!callLink.restarts.isRetransmitting && !callLink.sdpMutex.isLocked) {
                    logInfo("TURN credentials due: renewing them with an ICE restart")
                    if (callLink.isCaller) scheduleRestart(callLink, "TURN credentials") else sendRestartRequest(callLink, peerId)
                }
                true
            }
        }
    }

    /**
     * Sends a signal that ends a call (hangup, reject, busy), kept on disk first: written before
     * this returns, so a caller that takes the call down next can't lose it with the app. Ending
     * a call lets Android freeze or end the app (nothing of it on screen, the call's service
     * stopping); the hangup went out afterwards, and on 2026-12-12 it never did, and the other
     * phone tried to reconnect for a minute. The call's service keeps the app running while one
     * is on its way ([OwedEndSignals.inFlight]); one the app ended before sending goes out at
     * the next start ([sendOwedEndSignals]).
     */
    private fun sendEndSignal(peerId: String, signalType: String, callId: String): kotlinx.coroutines.Job {
        // Without an account nothing can be signed or sent: sendSignal gives up at once as well.
        val me = keyManager.getUserId() ?: return scope.launch { logWarn("No account: $signalType not sent") }
        val owed = OwedEndSignal(callId, peerId, signalType, System.currentTimeMillis(), senderId = me)
        try {
            owedEndSignals.owe(owed)
        } catch (e: Exception) {
            logWarn("Couldn't keep the $signalType on disk: ${e.message}")
        }
        owedEndSignals.started()
        endSignalsSending += callId
        return scope.launch {
            try {
                payOwed(owed)
            } finally {
                endSignalsSending -= callId
                owedEndSignals.finished()
            }
        }
    }

    /** Calls whose ending signal is being sent now: not sent a second time alongside. Main thread only. */
    private val endSignalsSending = mutableSetOf<String>()

    /** One resend of what is owed at a time. */
    private val owedResend = Mutex()

    /** A resend was asked for while one ran: that one makes another pass. Main thread only. */
    private var owedResendAgain = false

    /** Tries what is owed again every [OWED_RETRY_INTERVAL_MS] after a failed send. */
    private var owedRetryJob: kotlinx.coroutines.Job? = null

    /** A retry was asked for while [owedRetryJob] ran: it goes round once more. Main thread only. */
    private var owedRetryAgain = false

    /** The relay's rate limit refused one: the next retry waits [RATE_LIMITED_RETRY_MS]. Main thread only. */
    private var owedRateLimited = false

    /**
     * Sends [owed]; once the relay has it, it's no longer owed. Its tries stop after
     * [END_SIGNAL_DEADLINE_MS] (each can wait out a connection's timeouts), within the call
     * service's wait for it: what didn't go out is tried again later ([sendOwedEndSignals]).
     */
    private suspend fun payOwed(owed: OwedEndSignal): Boolean {
        var refused: Int? = null
        val result = try {
            withTimeoutOrNull(END_SIGNAL_DEADLINE_MS) {
                sendSignal(owed.peerId, owed.type, owed.callId, "", onRefused = { refused = it })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logWarn("Couldn't send ${owed.type}: ${e.message}")
            null
        }
        return when (result) {
            true -> {
                owedEndSignals.paid(owed.callId)
                true
            }
            false -> {
                logWarn("${owed.type} kept by the relay: the other phone gets it once it is connected")
                owedEndSignals.paid(owed.callId)
                true
            }
            null -> {
                val status = refused
                if (status != null && status !in REFUSED_FOR_NOW) {
                    // Refused for good (the other account is gone, say): the same request would be
                    // refused every time.
                    logWarn("${owed.type} refused by the relay ($status): not tried again")
                    owedEndSignals.paid(owed.callId)
                    return true
                }
                logWarn("${owed.type} not sent: tried again shortly, and when the relay or a network is back")
                // A rate limit is given time to pass; more tries would only use it up.
                if (status == 429) owedRateLimited = true
                retryOwedSoon()
                false
            }
        }
    }

    /**
     * After a send that failed: what is owed is tried again every [OWED_RETRY_INTERVAL_MS] until
     * none is left, also while the socket and the network stay as they are (the relay refused it
     * for a moment: a key rotation pending, a rate limit). Each owed signal is dropped two minutes
     * after it was first owed ([OwedEndSignals.due]), so this ends. Asked for again while it runs
     * (another send failed meanwhile), it goes round at least once more. Counted as on its way,
     * so the call's service waits for it, as long as it waits.
     */
    private fun retryOwedSoon() {
        if (owedRetryJob?.isActive == true) {
            owedRetryAgain = true
            return
        }
        owedEndSignals.started()
        owedRetryJob = scope.launch {
            try {
                do {
                    owedRetryAgain = false
                    val wait = if (owedRateLimited) RATE_LIMITED_RETRY_MS else OWED_RETRY_INTERVAL_MS
                    owedRateLimited = false
                    kotlinx.coroutines.delay(wait)
                } while (sendOwedEndSignals() || owedRetryAgain)
            } finally {
                owedEndSignals.finished()
            }
        }
    }

    /**
     * The call endings still owed (the app ended before sending one, or its tries failed) and
     * still worth sending; not one that is on its way now. As the app starts, and whenever the
     * relay socket connects or a network comes back.
     */
    /** Returns whether anything is still owed after it (sent by nobody yet, or failed again). */
    private suspend fun sendOwedEndSignals(): Boolean {
        if (!owedResend.tryLock()) {
            // A resend is under way, and may have read what is owed before this was asked for.
            owedResendAgain = true
            return true
        }
        try {
            var left: Boolean
            do {
                owedResendAgain = false
                val owed = try {
                    withContext(Dispatchers.IO) { owedEndSignals.due(System.currentTimeMillis()) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logWarn("Couldn't read the call endings owed: ${e.message}")
                    return false
                }
                left = false
                val me = keyManager.getUserId()
                for (signal in owed) {
                    if (signal.senderId != me) {
                        // Another account's (this one was deleted and set up again since): not
                        // for this one to send, signed as itself.
                        logInfo("Dropping a ${signal.type} owed by another account")
                        owedEndSignals.paid(signal.callId)
                        continue
                    }
                    if (signal.callId in endSignalsSending) {
                        // On its way now: still owed until it has gone (a retry looks again).
                        left = true
                        continue
                    }
                    logInfo("Sending the ${signal.type} still owed")
                    endSignalsSending += signal.callId
                    owedEndSignals.started()
                    try {
                        if (!payOwed(signal)) left = true
                    } finally {
                        endSignalsSending -= signal.callId
                        owedEndSignals.finished()
                    }
                }
            } while (owedResendAgain)
            return left
        } finally {
            owedResend.unlock()
        }
    }

    /**
     * Send a call signal to the peer. Retries on network errors only — if the
     * server accepted the signal but the recipient's WebSocket is down, the
     * server has already buffered the signal and sent an FCM push, so
     * client-side retries would be redundant.
     *
     * Returns true if the signal was delivered immediately via WebSocket,
     * false if accepted-but-not-delivered, null if all attempts failed.
     */
    private suspend fun sendSignal(
        peerId: String,
        signalType: String,
        callId: String,
        payload: String,
        /** Told the relay's status when it refused the signal (a 4xx: sending it again won't help, mostly). */
        onRefused: ((Int) -> Unit)? = null,
    ): Boolean? {
        val encrypted = if (payload.isNotEmpty()) encryptPayload(peerId, callId, payload) else ""
        val senderId = keyManager.getUserId() ?: return null
        // Attach KEM ciphertext to the call_offer (initiator → responder)
        val kemCt = if (signalType == "call_offer") {
            _pendingOutboundKemCiphertext.also { _pendingOutboundKemCiphertext = null } ?: ""
        } else ""
        val sigPayload = lengthPrefixed(senderId.toByteArray(Charsets.UTF_8)) +
            lengthPrefixed(peerId.toByteArray(Charsets.UTF_8)) +
            lengthPrefixed(signalType.toByteArray(Charsets.UTF_8)) +
            lengthPrefixed(callId.toByteArray(Charsets.UTF_8)) +
            lengthPrefixed(encrypted.toByteArray(Charsets.UTF_8)) +
            lengthPrefixed(kemCt.toByteArray(Charsets.UTF_8))
        val signature = Base64.encodeToString(keyManager.sign(sigPayload), Base64.NO_WRAP)
        // ML-DSA-65 post-quantum signature: required. Without it the other phone drops the
        // signal, so it isn't sent at all (a failed send, which the caller handles).
        val pqcSig = try {
            val mlDsaPrivKey = keyManager.getMlDsaPrivateKey()
                ?: throw IllegalStateException("no ML-DSA key")
            try {
                Base64.encodeToString(pqcProvider.sign(sigPayload, mlDsaPrivKey), Base64.NO_WRAP)
            } finally {
                mlDsaPrivKey.fill(0)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logWarn("ML-DSA signing failed, not sending $signalType: ${e.message}")
            return null
        }
        val request = CallSignalRequest(
            recipientId = peerId,
            signalType = signalType,
            callId = callId,
            encryptedPayload = encrypted,
            signature = signature,
            pqcSignature = pqcSig,
            kemCiphertext = kemCt,
        )
        // Signals that end a call must arrive, also across a relay restart (an update takes
        // ~20 s): they keep trying for about half a minute. Others give up sooner.
        val attempts = if (signalType in MUST_ARRIVE_SIGNALS) MUST_ARRIVE_RETRIES else SIGNAL_SEND_RETRIES
        repeat(attempts) { attempt ->
            try {
                val response = apiService.sendCallSignal(request)
                if (response.delivered) return true
                // Server accepted and buffered the signal + sent FCM push.
                // No need to retry — return false to let the caller decide.
                logWarn("Signal $signalType accepted but not delivered (server buffered)")
                return false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is ApiHttpException && e.isClientError) {
                    // Refused (rate limit, unknown recipient …): the same request would be refused again.
                    logWarn("Signal $signalType refused by the relay (${e.status})")
                    onRefused?.invoke(e.status)
                    return null
                }
                logWarn("Failed to send signal $signalType (attempt ${attempt + 1}/$attempts): ${e.message}")
                if (attempt < attempts - 1) {
                    kotlinx.coroutines.delay(minOf(500L shl attempt, 8_000L))
                }
            }
        }
        return null
    }

    /**
     * Fetch a user's key bundle from the server WITHOUT persisting it.
     * Returns an in-memory ContactEntity for signature verification.
     * Only persist via [contactDao.upsert] after the signature is verified.
     */
    private suspend fun fetchContactBundle(userId: String): com.sotto.app.data.local.entity.ContactEntity? {
        return when (val check = keyVerifier.check(userId)) {
            is com.sotto.app.crypto.KeyCheck.Unknown -> check.keys.toNewContact(verified = false)
            is com.sotto.app.crypto.KeyCheck.Known -> check.contact
            else -> {
                logWarn("Could not obtain trusted keys for ${userId.take(8)}: $check")
                null
            }
        }
    }

    /**
     * Derive call session keys for [peerId] from current identity keys.
     *
     * Call keys are derived independently from the messaging Double Ratchet
     * to avoid corrupting ratchet state. Both sides compute the same keys
     * because:
     * 1. X25519 shared secret is symmetric (A·B == B·A)
     * 2. HKDF is deterministic
     * 3. Role assignment uses lexicographic comparison of public keys
     *
     * Keys are cached per-call to avoid redundant API calls for ICE
     * candidates. The cache is cleared in [endCall].
     */
    private suspend fun ensureSessionKeys(peerId: String): SessionKeys {
        // Fast path: already derived for this peer during this call
        _callSessionKeys[peerId]?.let { return it }

        // Serialize key derivation — concurrent ICE candidate coroutines must not
        // race through the KEM branch logic. Without this lock, a second racer
        // finds _pendingInboundKemCiphertext already consumed (null), enters the
        // encapsulate (initiator) branch, and derives different keys.
        return sessionKeyMutex.withLock {
            // Re-check inside lock — another coroutine may have derived while we waited
            _callSessionKeys[peerId]?.let { return@withLock it }

            // Use keys that passed verification against the stored contact (or
            // first-use keys for a new contact) — never raw server output.
            val verified = when (val check = keyVerifier.check(peerId)) {
                is com.sotto.app.crypto.KeyCheck.Known -> check.keys
                is com.sotto.app.crypto.KeyCheck.Unknown -> check.keys
                else -> throw IllegalStateException("No trusted keys for ${peerId.take(8)}: $check")
            }
            val inboundKem = _pendingInboundKemCiphertext
            _pendingInboundKemCiphertext = null
            val derived = callKeys.derive(
                peerId = peerId,
                verified = verified,
                inboundKem = inboundKem,
                incoming = _callState.value?.direction == com.sotto.app.domain.model.CallDirection.INCOMING,
            )
            derived.outboundKemCiphertext?.let {
                _pendingOutboundKemCiphertext = Base64.encodeToString(it, Base64.NO_WRAP)
            }
            val sessionKeys = derived.keys
            if (sessionKeys.pqcEstablished) {
                logDebug("PQC hybrid key agreement established for call with ${peerId.take(8)}")
            }

            // Guard: if endCall() ran while we were suspended (e.g. during
            // fetchKeyBundle), the call is over and _callSessionKeys was already
            // zeroized+cleared. Re-inserting keys would leak un-zeroized material.
            val currentCall = _callState.value
            if (currentCall == null || currentCall.peerId != peerId ||
                currentCall.status in TERMINAL_STATUSES
            ) {
                sessionKeys.sendKey.fill(0)
                sessionKeys.receiveKey.fill(0)
                throw IllegalStateException("Call ended while deriving session keys for $peerId")
            }

            _callFingerprints[peerId] = derived.myFingerprint to derived.peerFingerprint
            _callSessionKeys[peerId] = sessionKeys
            // Update CallState so the UI can display the actual crypto stack
            if (sessionKeys.pqcEstablished) {
                _callState.update { it?.copy(pqcEstablished = true) }
            }
            logDebug("Derived call session keys for ${peerId.take(8)} (initiator=${derived.initiator})")
            sessionKeys
        }
    }

    /**
     * Derive this call's own key from the session key and callId, so one call's
     * key doesn't open another call's signals. No forward secrecy: the session key
     * comes from long-term keys, and the relay sees the callId (docs/fresh-call-keys.md).
     */
    private fun deriveCallKey(sessionKey: ByteArray, callId: String): ByteArray {
        return callSignalKey(sessionKey, callId, "ChatControll-call-signal")
    }

    /**
     * Derive a symmetric media-encryption key that is identical on both peers.
     * XOR of sendKey and receiveKey is commutative (Alice's sendKey == Bob's
     * receiveKey), so both sides compute the same value.
     */
    private fun deriveMediaKey(sessionKeys: SessionKeys, callId: String): ByteArray {
        return callMediaKey(sessionKeys, callId, "ChatControll-call-media")
    }

    /**
     * Encrypt call signals using AES-256-GCM with the call's own key,
     * derived from the session key and callId. This bypasses the Double Ratchet
     * to avoid advancing the message chain — call signals are ephemeral and
     * may be lost/reordered.
     */
    private suspend fun encryptPayload(peerId: String, callId: String, plaintext: String): String {
        val sessionKeys = ensureSessionKeys(peerId)
        // The call's key is wiped by the sealing (CallSignalCrypto.kt).
        val (nonce, ciphertext) = sealCallSignal(deriveCallKey(sessionKeys.sendKey, callId), plaintext)
        val nonceB64 = Base64.encodeToString(nonce, Base64.NO_WRAP)
        val ctB64 = Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        return "$nonceB64.$ctB64"
    }

    private suspend fun decryptPayload(peerId: String, callId: String, encrypted: String): String {
        if (encrypted.isEmpty()) return ""
        val sessionKeys = ensureSessionKeys(peerId)
        val callKey = deriveCallKey(sessionKeys.receiveKey, callId)
        try {
            require(encrypted.contains('.')) { "Invalid encrypted payload format" }
            val parts = encrypted.split('.', limit = 2)
            val nonce = Base64.decode(parts[0], Base64.NO_WRAP)
            val ciphertext = Base64.decode(parts[1], Base64.NO_WRAP)
            try {
                return openCallSignal(callKey, nonce, ciphertext)
            } finally {
                nonce.fill(0)
                ciphertext.fill(0)
            }
        } finally {
            callKey.fill(0) // also when the payload couldn't be read at all
        }
    }

    private val audioLock = Any()

    /**
     * Request audio focus only if [callId] is still the live call. The callers
     * suspend (network, WebRTC) before getting here; if the call ended meanwhile,
     * endCall() has already released focus and nothing would release it again.
     * The lock orders this against endCall()'s abandonAudioFocus().
     */
    private fun requestAudioFocusIfActive(callId: String) {
        synchronized(audioLock) {
            val st = _callState.value
            if (endCallGuard.get() || st == null || st.callId != callId || st.status in TERMINAL_STATUSES) return
            requestAudioFocus(callId)
        }
    }

    /**
     * Repeat [tone] while [callId] is the live call. Under [audioLock], like endCall()'s stop, so
     * a tone can't start after its call ended.
     */
    private fun loopToneIfActive(callId: String, tone: CallTone) {
        synchronized(audioLock) {
            val st = _callState.value
            if (endCallGuard.get() || st == null || st.callId != callId || st.status in TERMINAL_STATUSES) return
            callSounds.startLoop(tone)
        }
    }

    /**
     * The call whose audio is held: the caller takes it when the call starts and again on the
     * answer (kept as it is), the one called takes it on accepting, and an ended call keeps it
     * while its end tone plays. A new call takes it over from that one, fresh.
     */
    private var focusCallId: String? = null

    private fun requestAudioFocus(callId: String) {
        if (audioFocusRequest != null) {
            if (focusCallId == callId) return
            abandonAudioFocus()
        }
        focusCallId = callId
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        if (audioRouter == null) {
            audioRouter = CallAudioRouter(context) { routes, current ->
                _callState.update { it?.copy(audioRoutes = routes, audioRoute = current) }
                setSpeakerLowPass(current?.kind == com.sotto.app.domain.model.AudioRouteKind.SPEAKER)
            }.also { it.start() }
        }
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .build()
        audioFocusRequest = request
        audioManager.requestAudioFocus(request)
    }

    /**
     * Tells the loudspeaker's filter the route: with "Narrower sound on speaker" on, the incoming
     * voice plays only up to a phone call's 7 kHz there, so its echo leaves no high-pitched hiss
     * for the other person to hear (ADR-37). Logged when it changes, if that's on.
     */
    private fun setSpeakerLowPass(onSpeaker: Boolean) {
        val lowPass = CallAudioProcessing.speakerLowPass
        if (lowPass.onSpeaker == onSpeaker) return
        lowPass.onSpeaker = onSpeaker
        if (!lowPass.enabled) return
        logInfo(
            if (onSpeaker) {
                "Loudspeaker: the voice plays up to ${SpeakerLowPass.CUTOFF_HZ / 1000} kHz"
            } else {
                "Off the loudspeaker: the voice plays in full"
            },
        )
    }

    private fun abandonAudioFocus() {
        audioRouter?.stop()
        audioRouter = null
        setSpeakerLowPass(false)
        audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        audioFocusRequest = null
        focusCallId = null
        audioManager.mode = AudioManager.MODE_NORMAL
    }

    private fun logDebug(msg: String) {
        if (BuildConfig.DEBUG) Log.d(TAG, msg)
    }

    /**
     * Wi-Fi's direct links between devices (TDLS) stay off with the other phone during a direct
     * call on the same Wi-Fi ([TdlsGuard]). One thread, in order, so a call's end can't overtake
     * the next call's request.
     */
    private val tdlsDispatcher = Dispatchers.IO.limitedParallelism(1)
    /** Diagnostics notes of calls that didn't ring, written one at a time in the order they came. */
    private val diagnosticsDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val tdlsGuard by lazy {
        val wifi = context.getSystemService(android.net.wifi.WifiManager::class.java)
        TdlsGuard { address, enabled ->
            // A phone without TDLS has nothing to turn off: counted as not done, so not logged.
            val tdlsWifi = wifi?.takeIf { it.isTdlsSupported } ?: error("no TDLS on this phone")
            tdlsWifi.setTdlsEnabled(address, enabled)
        }
    }

    private fun keepTdlsOff(remoteAddress: String?) {
        remoteAddress ?: return
        scope.launch(tdlsDispatcher) {
            // Never log the address.
            if (tdlsGuard.keepOff(remoteAddress)) logInfo("Wi-Fi direct link (TDLS) to the other phone kept off for this call")
        }
    }

    /** Shown in release builds too, to follow a call's connection: never addresses or keys. */
    private fun logInfo(msg: String) {
        Log.i(TAG, msg)
    }

    private fun logWarn(msg: String, e: Throwable? = null) {
        Log.w(TAG, msg, e)
    }

    private fun logError(msg: String, e: Throwable? = null) {
        Log.e(TAG, msg, e)
    }

    companion object {
        private val _live = MutableStateFlow(false)

        /** Whether this phone is in a call or one is ringing, either way: a video doesn't play over it by itself. */
        val live: StateFlow<Boolean> = _live.asStateFlow()

        private const val TAG = "CallManager"
        private const val MAX_PENDING_ICE_CANDIDATES = 100
        /**
         * Offers whose time ("<uuid>.<millis>") is further than this from this phone's clock are
         * taken for replays and don't ring. The relay lets each phone's clock be 5 minutes off
         * (TOKEN_MAX_AGE_MS, server/app/auth.py), so two phones can be 10 minutes apart, and it
         * keeps an offer for a phone that isn't connected for up to 2 minutes
         * (_PENDING_SIGNAL_TTL, server/app/services/websocket_manager.py); a minute more for the
         * rest of the way (the relay waiting for an answer before it keeps the offer, the push,
         * the sign-in). It was 5 minutes: phones more than that apart never rang each other (#124).
         */
        private const val OFFER_MAX_SKEW_MS = 13 * 60_000L
        /**
         * How long a signal is remembered as seen: for as long as an offer can pass the time
         * check after it came (up to twice the window, for an offer whose time is ahead of
         * this phone's clock), so a repeat of one is caught while the check would let it by.
         */
        private const val SIGNATURE_TTL_MS = 2 * OFFER_MAX_SKEW_MS
        /** How long a hangup that came before its offer is kept for that offer. */
        private const val EARLY_HANGUP_TTL_MS = 5 * 60_000L
        /** A contact stored without its ML-DSA key is looked up again at most this often. */
        private const val ML_DSA_LOOKUP_GAP_MS = 60_000L
        /**
         * Seen signals kept at most: enough for [SIGNATURE_TTL_MS] of them, so an offer isn't
         * pushed out by the signals after it while a repeat of it could still ring (the relay
         * lets a phone send 100 call signals a minute, MAX_CALL_SIGNALS_PER_MINUTE).
         */
        private const val MAX_SEEN_SIGNATURES = 2_600
        /** Calls for which early candidates / early hangups are remembered. */
        private const val MAX_EARLY_CALLS = 8

        /** How long calling someone back waits for the decline of their own call to go out. */
        private const val DECLINE_WAIT_MS = 3_000L

        /** How long the history of a call that has gone out waits for the chat that calling them makes. */
        private const val CHAT_WAIT_MS = 5_000L
        /** Early ICE candidates older than this are useless (offer never came). */
        private const val EARLY_SIGNAL_TTL_MS = 60_000L
        private const val SIGNAL_SEND_RETRIES = 3
        /** 0.5 + 1 + 2 + 4 + 8 + 8 + 8 s of waits: about half a minute. */
        private const val MUST_ARRIVE_RETRIES = 8
        private val MUST_ARRIVE_SIGNALS = setOf("call_hangup", "call_reject", "call_busy")

        /** How long a call's ending signal is tried for at a time; below CallService.END_SIGNAL_WAIT_MS. */
        internal const val END_SIGNAL_DEADLINE_MS = 35_000L

        /** How often a call's ending signal that failed is tried again, within its two minutes. */
        private const val OWED_RETRY_INTERVAL_MS = 5_000L

        /** The retry's wait after the relay's rate limit refused one. */
        private const val RATE_LIMITED_RETRY_MS = 30_000L

        /**
         * Refusals that may pass: not signed in yet (a key rotation pending), a request that took
         * too long, a rate limit. Any other 4xx is for good.
         */
        private val REFUSED_FOR_NOW = setOf(401, 408, 429)
        /**
         * Caller side: how long a call may go unanswered before the caller gives up (ms). A minute:
         * the other phone can only ring once its push wakes it, and that push sometimes arrives 30
         * to 50 s late (seen on 2026-12-07); at 35 s the caller had often given up by then. The relay keeps the call for two minutes (its _PENDING_SIGNAL_TTL), so
         * a phone woken even later still shows it, as a missed call.
         */
        internal const val RINGING_TIMEOUT_MS = 60_000L
        /** Callee ringing timeout — longer than caller's so caller hangup arrives first. */
        internal const val CALLEE_RINGING_TIMEOUT_MS = 65_000L
        /** How long after answering the media path may take to connect. */
        private const val CONNECT_TIMEOUT_MS = 30_000L
        /** A connected call whose connection dropped ends if it isn't back within this. */
        private const val CONNECTION_LOSS_TIMEOUT_MS = 30_000L
        /**
         * A connection ICE reports lost gets this long before the caller restarts ICE (or the
         * callee asks it to). ICE reports it after three checks went unanswered over two seconds
         * (WebRtcEngine), so little more is needed.
         */
        private const val DISCONNECT_GRACE_MS = 300L
        private const val RETRANSMIT_TICK_MS = 250L
        /** Callee: gaps between its restart requests while the connection is lost. */
        private val RESTART_REQUEST_INTERVALS_MS = longArrayOf(1_500, 2_000, 3_000, 5_000, 8_000)
        /** The reconnecting beep: how often, and how loud (of the call volume, 0-100). */
        private const val RECONNECT_TONE_INTERVAL_MS = 2_000L
        private const val RECONNECT_TONE_VOLUME = 70
        /** The end tone's audio is let go this long after the tone, so its tail isn't cut. */
        private const val END_TONE_GRACE_MS = 150L
        /** After our network changed: when to first ask whether the call carried on (ICE connected, audio arriving). */
        private const val RECOVERY_CHECK_DELAY_MS = 1_500L
        private const val RECOVERY_POLL_MS = 500L
        /** With no network for this long, the connection is lost for certain. */
        private const val NETWORK_GONE_AFTER_MS = 500L
        /** At a call's start: how often, and how many times, to ask again which network the phone is on. */
        private const val NETWORK_READ_EVERY_MS = 200L
        private const val NETWORK_READS = 5
        /** How long to wait for the stats that tell whether a mobile path is ready. */
        private const val MOBILE_PATH_READ_MS = 300L
        /** After a move to mobile data: how long to listen for the other phone before restarting ICE. */
        private const val HEARD_AFTER_MOVE_MS = 700L
        /** The same on the callee: longer than the caller takes to miss it (WebRtcEngine's receiving timeout, 1 s). */
        private const val HEARD_AFTER_CALLEE_MOVE_MS = 1_800L
        /** After a call was heard to carry on over mobile data: when to look whether it still does. */
        private const val CARRY_ON_CHECK_MS = 3_000L
        /** After this many asks without an answer, the check after a network change takes ICE's word. */
        private const val RECOVERY_ASKS_UNANSWERED = 3
        /** How often the timer for an ICE loss looks again, should it come a moment early. */
        private const val SHOW_LOSS_RECHECK_MS = 20L
        /** The relay's TURN credentials normally last an hour (turnRenewLeadSec, turnRenewMarginSec). */
        private const val DEFAULT_TURN_LIFETIME_S = 60 * 60L
        /** Caller: after going direct, how long to wait for direct candidates before restarting. */
        private const val DIRECT_CHECK_MS = 3_000L
        /** How long ICE gets to try direct pairs before the log says how they fared. */
        private const val PAIR_LOG_DELAY_MS = 10_000L
        /** When, after connecting, the audio bitrate is measured, and over how long. */
        private const val AUDIO_LOG_DELAY_MS = 5_000L
        private const val AUDIO_LOG_WINDOW_MS = 10_000L
        private const val VOICE_LOG_INTERVAL_MS = 30_000L
        /** After a direct path is lost, when its pairs are looked at again. */
        private const val DIRECT_LOSS_RECHECK_MS = 5_000L
        private const val STATS_TIMEOUT_MS = 2_000L
        /** How often the call checks that audio arrives from the other phone (watchPeer). */
        private const val PEER_CHECK_INTERVAL_MS = 2_000L
        /** While a loss is suspected: how often the call reads whether the other phone is heard. */
        private const val LOSS_LISTEN_INTERVAL_MS = 250L
        /** The other phone counts as heard when the readings saw its audio come less than this ago. */
        private const val LOSS_HEARD_WITHIN_MS = 500L
        private val TERMINAL_STATUSES = CallStatus.values().filter { it.isOver }.toSet()
        /** End states whose reason takes reading: kept on screen for 4 s rather than 2. */
        private val READ_STATUSES = setOf(CallStatus.PEER_GONE, CallStatus.NO_NETWORK, CallStatus.PEER_OUTDATED)
    }
}


/**
 * When a call told of by a missed-call notice (#126) started: the time in its id, the caller's
 * clock when it called. [sentAt] (when the relay took the notice, its clock) when there is none,
 * or it is after [sentAt] or more than [MISSED_CALL_NOTICE_WINDOW_MS] before it: the notice goes
 * out as the call ends, a minute or two after it started.
 */
internal fun missedCallTime(callId: String, sentAt: Long): Long {
    val started = callId.substringAfterLast('.', "").toLongOrNull() ?: return sentAt
    return if (started <= sentAt && sentAt - started <= MISSED_CALL_NOTICE_WINDOW_MS) started else sentAt
}

/** How long before its notice a call may have started: its 60 s of calling, and clocks 5 minutes off with room. */
internal const val MISSED_CALL_NOTICE_WINDOW_MS = 15 * 60_000L

/**
 * How far behind [nowMs] the time in a "<uuid>.<millis>" call id is (negative: ahead of it);
 * null for an id without one (older apps), which is never too old to ring for. A time so far
 * off that the difference doesn't fit in a Long counts as [Long.MAX_VALUE] behind.
 */
internal fun callOfferSkew(callId: String, nowMs: Long): Long? =
    callId.substringAfterLast('.', "").toLongOrNull()?.let {
        try {
            Math.subtractExact(nowMs, it)
        } catch (_: ArithmeticException) {
            Long.MAX_VALUE
        }
    }

/**
 * JSON of the encrypted call payloads. Defaults are left out and unknown keys ignored, so
 * apps of different versions understand each other (see [SdpPayload]).
 */
internal val CallPayloadJson = Json { ignoreUnknownKeys = true }

/**
 * The encrypted body of call_offer and call_answer. Flags are only written when set (the
 * JSON leaves out defaults) and older apps ignore unknown keys, so either side may be older.
 * [direct]: the caller proposes a direct call, or the callee agrees to it.
 * [quality]: the sound level ([CallQuality]) the caller wants, or in the answer the lower of
 * the two; older apps leave it out, which reads as standard.
 * [fresh]: this side's one-time keys for the call's audio ([FreshCallKeys]). Only an app older than
 * 0.9.0 leaves them out, and there's no call with it ([OutdatedCallException]): the relay can't take
 * them away, as it's all encrypted and signed.
 */
@Serializable
internal data class SdpPayload(
    val sdp: String,
    val caps: Int = 0,
    val direct: Int = 0,
    val quality: Int = 0,
    val fresh: FreshKeys? = null,
)

/** An offer or answer without one-time keys: the other phone's Sotto has to be updated first. */
internal class OutdatedCallException : SecurityException("No one-time call keys: the other phone has an older Sotto")

internal fun SdpPayload.requireFresh(): FreshKeys = fresh ?: throw OutdatedCallException()

@Serializable
data class IceCandidateDto(
    val sdpMid: String,
    val sdpMLineIndex: Int,
    val sdp: String,
    /** ICE restart generation: 0 (and left out) for the first exchange, and from older apps. */
    val gen: Int = 0,
)

/** What an incoming call offer gets, given the call we have now ([current]). */
internal enum class OfferVerdict {
    /** No call going on (or only one on its end screen): ring. */
    RING,
    /** In another call: answer busy. */
    BUSY,
    /** We called them as they called us, and theirs wins: drop ours and ring for theirs. */
    TAKE_THEIRS,
    /** We called them as they called us, and ours wins: they ring for ours, so ignore theirs. */
    KEEP_OURS,
}

/**
 * The verdict for an offer [callId] from [senderId]. When two people call each other at
 * the same moment, both phones keep the call with the smaller id, so they agree on one
 * without talking it over (before, each answered the other's offer with busy, and
 * neither call went through).
 *
 * The id starts with a random UUID, so which call wins is random, not "who called first".
 * On purpose: the time in the id comes from each phone's own clock, and two phones' clocks
 * often differ by more than the second or so in which both calls cross. What matters is
 * that both phones pick the same call, and ids are never equal. (Older apps' ids are a
 * bare UUID, without a time.)
 */
internal fun offerVerdict(current: CallState?, senderId: String, callId: String): OfferVerdict {
    if (current == null || current.status.isOver) return OfferVerdict.RING
    val bothCalling = current.direction == CallDirection.OUTGOING &&
        current.peerId == senderId &&
        !current.answered &&
        (current.status == CallStatus.CONNECTING || current.status == CallStatus.RINGING)
    return when {
        !bothCalling -> OfferVerdict.BUSY
        callId < current.callId -> OfferVerdict.TAKE_THEIRS
        else -> OfferVerdict.KEEP_OURS
    }
}

/**
 * The tone an ended call plays: none if this side never had the call's audio (an incoming call
 * that only rang, or was declined here), the busy tone when the other person declined or is
 * in another call, else the end tone.
 */
internal fun endTone(status: CallStatus, hadCallAudio: Boolean): CallTone? = when {
    !hadCallAudio || !status.isOver -> null
    status == CallStatus.BUSY || status == CallStatus.REJECTED -> CallTone.BUSY
    else -> CallTone.ENDED
}
