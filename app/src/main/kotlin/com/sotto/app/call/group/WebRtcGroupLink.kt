package com.sotto.app.call.group

import android.os.SystemClock
import com.sotto.app.call.CallAudio
import com.sotto.app.call.FreshCallKeys
import com.sotto.app.call.IceCandidateDto
import com.sotto.app.call.IceCandidateGate
import com.sotto.app.call.PEER_UNREACHABLE_MS
import com.sotto.app.call.PeerAudioWatch
import com.sotto.app.call.RestartNegotiator
import com.sotto.app.call.WebRtcEngine
import com.sotto.app.call.isLocalNetworkAddress
import com.sotto.app.call.isTurnUrl
import com.sotto.app.call.selectIceServers
import com.sotto.app.call.turnCredentialExpiresSoon
import com.sotto.app.data.remote.dto.CallSignalRequest
import com.sotto.app.data.remote.dto.IceServerDto
import com.sotto.app.util.Diag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.PeerConnection

/** What a connection needs of the call it belongs to. */
internal interface GroupLinkHost {
    val callId: String
    suspend fun audio(): CallAudio
    /** The relay's servers; [fresh]: ask again, the credentials run out. */
    suspend fun iceServers(fresh: Boolean): List<IceServerDto>
    /** This phone may show [userId] its addresses: Direct calls on, and someone the user added or accepted. */
    suspend fun mayGoDirect(userId: String): Boolean
    /**
     * [sealed]: what the audio's keys start from, made with the offer's encryption. The link wipes it.
     * [sent]: gets the signal as it goes out, for [repeat].
     */
    fun send(
        userId: String,
        payload: GroupCallPayload,
        sent: ((CallSignalRequest) -> Unit)?,
        sealed: (GroupSignalBox.LinkKeys) -> Unit = { it.wipe() },
    )
    /** Sends the very same signals again, while [still]: a phone that has had one ignores it. */
    fun repeat(userId: String, signals: List<CallSignalRequest>, still: () -> Boolean)
    fun payload(kind: String): GroupCallPayload
    fun micOn(): Boolean
    /** The keys that came with [offer]; null when they are gone. */
    fun keysOf(offer: GroupCallPayload): GroupSignalBox.LinkKeys?
    fun onLink(userId: String, up: Boolean)
    /** Closes [engine] away from the main thread, before the call's sound. */
    fun release(engine: WebRtcEngine)
    /** The connection to someone runs straight to [address]. */
    fun wentDirect(address: String?)
}

/**
 * The connection to one other person in a group call: as in a call between two, encrypted frame by
 * frame with keys only the two phones have, and through the relay unless it may go direct.
 * The one who calls also restarts it when it breaks. Used on the main thread.
 */
internal class WebRtcGroupLink(
    private val userId: String,
    private val host: GroupLinkHost,
    private val freshKeys: FreshCallKeys,
    parent: CoroutineScope,
) : GroupLink {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext.job))
    /** The steps of setting up and restarting suspend, and signals come meanwhile: one at a time. */
    private val turn = Mutex()
    private val gate = IceCandidateGate()
    private var engine: WebRtcEngine? = null
    private var restarts: RestartNegotiator? = null
    private var localGen = 0
    private var servers: List<IceServerDto> = emptyList()
    private var stunToo = false
    private var offered: FreshCallKeys.Pending? = null
    private var offerKeys: GroupSignalBox.LinkKeys? = null
    private var proposedDirect = false
    private var directCandidates = 0
    private var isDirect = false
    /** Their addresses on a local network, from their candidates. */
    private val theirLan = LinkedHashSet<String>()
    private var restartJob: Job? = null
    private var requestJob: Job? = null
    /** The network changed before there was a connection to restart. */
    private var restartOnceSetUp = false
    private var closed = false
    private val isCaller get() = offeredOnce
    private var offeredOnce = false
    /** What set the connection up, until it's there: see [repeatUntilUp]. */
    private val setUp = mutableListOf<CallSignalRequest>()
    private var wasUp = false
    /** What ICE says. */
    private var isUp = false
    /** Their audio arrives: see [watchAudio]. */
    private var isHeard = true
    private var audioWatch: Job? = null

    override fun call() {
        offeredOnce = true
        restarts = RestartNegotiator(isCaller = true)
        step("call") {
            proposedDirect = host.mayGoDirect(userId)
            // Relay only until the other phone agrees to go direct, as in a call between two.
            val engine = open(relayOnly = true, stunToo = proposedDirect)
            val ours = withContext(Dispatchers.Default) { freshKeys.start() }
            offered = ours
            // The microphone sends nothing before the answer brings the audio's key.
            engine.enableFrameEncryption(ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }, salt())
            val sdp = engine.createOffer()
            host.send(userId, host.payload(GroupCallPayload.OFFER).copy(sdp = sdp, fresh = ours.offer, direct = if (proposedDirect) 1 else 0), ::keep) {
                if (closed) it.wipe() else offerKeys = it
            }
            repeatUntilUp()
            renewLater()
        }
    }

    override fun onSignal(payload: GroupCallPayload) {
        when (payload.kind) {
            GroupCallPayload.OFFER -> onOffer(payload)
            GroupCallPayload.ANSWER -> step("answer") { onAnswer(payload) }
            GroupCallPayload.RESTART -> step("restart", fatal = false) { onRestart(payload) }
            GroupCallPayload.REQUEST -> {
                // Not if a newer offer than the one they know is on its way.
                val onItsWay = restarts?.let { it.isRetransmitting && it.currentGen > payload.generation } == true
                if (!onItsWay) restartSoon(0, anew = true)
            }
            GroupCallPayload.CANDIDATE -> payload.candidate?.let {
                // The path in use may not name their address (peer-reflexive): kept for the TDLS guard.
                com.sotto.app.call.candidateAddress(it.sdp)?.takeIf(::isLocalNetworkAddress)?.let { address ->
                    if (theirLan.size < MAX_LAN && theirLan.add(address) && isDirect) host.wentDirect(address)
                }
                val candidate = IceCandidateDto(it.mid, it.line, it.sdp, payload.generation)
                if (gate.offer(candidate)) engine?.addIceCandidate(it.mid, it.line, it.sdp)
            }
        }
    }

    private fun onOffer(p: GroupCallPayload) {
        // One offer for a connection; a new one means a new connection, which the session makes.
        if (restarts != null) return
        restarts = RestartNegotiator(isCaller = false)
        step("offer") {
            val keys = checkNotNull(host.keysOf(p)) { "No keys with the offer" }
            try {
                val direct = p.direct == 1 && host.mayGoDirect(userId)
                val engine = open(relayOnly = !direct, stunToo = direct)
                val call = FreshCallKeys.Call(host.callId, keys.peerFingerprint, keys.myFingerprint, keys.mediaKey)
                val ours = withContext(Dispatchers.Default) { freshKeys.answer(checkNotNull(p.fresh), call) }
                try {
                    engine.enableFrameEncryption(ours.mediaKey, salt())
                } finally {
                    ours.mediaKey.fill(0)
                }
                val sdp = engine.handleRemoteOffer(checkNotNull(p.sdp))
                setUpDone()
                host.send(userId, host.payload(GroupCallPayload.ANSWER).copy(sdp = sdp, fresh = ours.answer, direct = if (direct) 1 else 0), ::keep)
                repeatUntilUp()
            } finally {
                keys.wipe()
            }
        }
    }

    private fun keep(signal: CallSignalRequest) {
        if (!wasUp && !closed) setUp += signal
    }

    /**
     * The other phone's connection to the relay may be dead without the relay knowing: then what it is
     * told goes nowhere, and nothing else would bring it. Later there's a restart, which repeats itself.
     */
    private fun repeatUntilUp() {
        scope.launch {
            for (wait in REPEAT_AFTER_MS) {
                delay(wait)
                if (wasUp) return@launch
                host.repeat(userId, setUp.toList()) { !wasUp && !closed }
            }
        }
    }

    private suspend fun onAnswer(p: GroupCallPayload) {
        val engine = engine ?: return
        val ours = offered ?: return
        offered = null
        val keys = checkNotNull(offerKeys) { "The answer came before the offer was sent" }
        offerKeys = null
        try {
            val call = FreshCallKeys.Call(host.callId, keys.myFingerprint, keys.peerFingerprint, keys.mediaKey)
            // Refused (and the connection closed) when the other side's keys don't fit.
            val key = withContext(Dispatchers.Default) { freshKeys.finish(ours, checkNotNull(p.fresh), call) }
            try {
                engine.replaceFrameKey(key)
            } finally {
                key.fill(0)
            }
        } finally {
            ours.wipe()
            keys.wipe()
        }
        engine.handleRemoteAnswer(checkNotNull(p.sdp))
        setUpDone()
        if (proposedDirect && p.direct == 1) goDirect(engine)
    }

    private fun goDirect(engine: WebRtcEngine) {
        directCandidates = 0
        if (!engine.setIceTransportsType(PeerConnection.IceTransportsType.ALL)) return
        // If WebRTC doesn't hand out the candidates it held back, a restart gathers them anew (as in a call between two).
        scope.launch {
            delay(DIRECT_CHECK_MS)
            if (directCandidates == 0) restartSoon(0, anew = true)
        }
    }

    private suspend fun onRestart(p: GroupCallPayload) {
        val engine = engine ?: return
        val restarts = restarts ?: return
        val sdp = checkNotNull(p.sdp)
        if (isCaller) {
            if (!restarts.onAnswer(p.generation)) return
            engine.handleRemoteAnswer(sdp)
            applied(p.generation)
            return
        }
        when (restarts.onOffer(p.generation)) {
            RestartNegotiator.OfferAction.IGNORE -> return
            RestartNegotiator.OfferAction.RESEND_ANSWER -> engine.localDescriptionSdp()?.let { sendRestart(p.generation, it) }
            RestartNegotiator.OfferAction.APPLY -> {
                // Only the caller restarts to renew: this phone's have to last until it does so again.
                // But no sound comes before the answer: with some time left on them, it doesn't wait long.
                if (expiring()) renewServers(engine) else withTimeoutOrNull(ANSWER_RENEW_WAIT_MS) { renewServers(engine, ANSWER_RENEW_MARGIN_S) }
                localGen = p.generation
                val answer = engine.handleRemoteOffer(sdp)
                restarts.offerApplied(p.generation)
                applied(p.generation)
                sendRestart(p.generation, answer)
            }
        }
    }

    /** The phone's network changed: the one who called looks for a new way at once, the other asks for it. */
    fun onNetworkChanged() {
        restartSoon(NETWORK_GRACE_MS, anew = true)
        askForRestart(NETWORK_GRACE_MS, anew = true)
    }

    /** Only the one who called restarts, so the two never offer at once. Asked again until its offer comes. */
    private fun askForRestart(after: Long, anew: Boolean = false) {
        if (noteIfSettingUp(anew)) return
        if (offeredOnce || closed || (requestJob?.isActive == true && !anew)) return
        requestJob?.cancel()
        requestJob = scope.launch {
            delay(after)
            if (isUp && !anew) return@launch
            val known = localGen
            for (wait in REQUEST_AGAIN_MS) {
                host.send(userId, host.payload(GroupCallPayload.REQUEST).copy(generation = known), sent = null)
                delay(wait)
                if (localGen > known) return@launch
            }
        }
    }

    /** While the connection is set up there's nothing to restart yet: made up for once there is. */
    private fun noteIfSettingUp(anew: Boolean): Boolean {
        if (gate.appliedGen >= 0) return false
        if (anew) restartOnceSetUp = true
        return true
    }

    private fun setUpDone() {
        applied(0)
        if (!restartOnceSetUp) return
        restartOnceSetUp = false
        restartSoon(NETWORK_GRACE_MS, anew = true)
        askForRestart(NETWORK_GRACE_MS, anew = true)
    }

    /** [anew]: also when a restart is under way, which knows only the network that was. */
    private fun restartSoon(after: Long, anew: Boolean = false) {
        if (noteIfSettingUp(anew)) return
        if (!isCaller || closed || (restartJob?.isActive == true && !anew)) return
        restartJob?.cancel()
        restartJob = scope.launch {
            delay(after)
            val restarts = restarts ?: return@launch
            for (attempt in 1..RESTART_TRIES) {
                var done = false
                step("restart", fatal = false) {
                    val engine = engine ?: return@step
                    val gen = restarts.beginRestart(SystemClock.elapsedRealtime())
                    if (gen != null) {
                        renewServers(engine)
                        localGen = gen
                        engine.restartIce()
                        sendRestart(gen, engine.createOffer())
                    }
                    // None: one began less than a second ago.
                    done = gen != null || !anew
                }.join()
                if (done) break
                delay(RESTART_AGAIN_MS)
            }
            // The offer or its answer may have gone into a connection that was already dead.
            while (restarts.isRetransmitting) {
                delay(250)
                if (restarts.retransmitDue(SystemClock.elapsedRealtime())) {
                    engine?.localDescriptionSdp()?.let { sendRestart(restarts.currentGen, it) }
                }
            }
        }
    }

    private fun sendRestart(gen: Int, sdp: String) =
        host.send(userId, host.payload(GroupCallPayload.RESTART).copy(sdp = sdp, generation = gen), sent = null)

    /** The relay's credentials last about an hour: a longer call gets new ones through a restart. */
    private fun renewLater() {
        scope.launch {
            while (true) {
                delay(RENEW_CHECK_MS)
                if (expiring() || servers.isEmpty()) restartSoon(0)
            }
        }
    }

    private fun expiring(margin: Long = RENEW_MARGIN_S) = turnCredentialExpiresSoon(servers, System.currentTimeMillis() / 1000, margin)

    private suspend fun renewServers(engine: WebRtcEngine, margin: Long = RENEW_MARGIN_S) {
        if (!expiring(margin) && servers.isNotEmpty()) return
        val new = selectIceServers(host.iceServers(fresh = true), relayOnly = !stunToo)
        if (new.isEmpty() || !engine.updateIceServers(new.map { it.toWebRtc() })) return
        servers = new
    }

    private suspend fun open(relayOnly: Boolean, stunToo: Boolean): WebRtcEngine {
        this.stunToo = stunToo
        val audio = host.audio()
        var all = host.iceServers(fresh = false)
        // Without the relay's servers there's hardly a way to anyone, also where it may go direct.
        for (wait in SERVERS_RETRY_MS) {
            if (all.any { isTurnUrl(it.urls) } || (stunToo && all.isNotEmpty())) break
            delay(wait)
            all = host.iceServers(fresh = false)
        }
        check(!relayOnly || stunToo || all.any { isTurnUrl(it.urls) }) { "No relay for the audio" }
        servers = selectIceServers(all, relayOnly = !stunToo)
        check(!closed) { "Closed while it was set up" }
        val made = WebRtcEngine(audio, ownsAudio = false)
        engine = made
        made.onIceCandidate = { c ->
            scope.launch {
                if (com.sotto.app.call.candidateType(c.sdp) != "relay") directCandidates++
                val wire = GroupCallPayload.Candidate(c.sdpMid, c.sdpMLineIndex, c.sdp)
                host.send(userId, host.payload(GroupCallPayload.CANDIDATE).copy(candidate = wire, generation = localGen), ::keep)
            }
        }
        made.onSelectedPairChanged = { local, remote ->
            val relayed = com.sotto.app.call.candidateType(local.sdp) == "relay" || com.sotto.app.call.candidateType(remote.sdp) == "relay"
            Diag.i(TAG, "One person's path: ${if (relayed) "relay" else "direct"}")
            scope.launch {
                isDirect = !relayed
                if (!relayed) (theirLan + com.sotto.app.call.candidateAddress(remote.sdp)).forEach(host::wentDirect)
            }
        }
        made.onConnectionStateChange = { state -> scope.launch { onIceState(state) } }
        made.createPeerConnection(servers.map { it.toWebRtc() }, relayOnly)
        made.setMicEnabled(host.micOn())
        return made
    }

    private fun onIceState(state: PeerConnection.IceConnectionState) {
        if (closed) return
        when (state) {
            PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> {
                wasUp = true
                isUp = true
                setUp.clear()
                if (isHeard) host.onLink(userId, up = true)
                watchAudio()
            }
            PeerConnection.IceConnectionState.DISCONNECTED, PeerConnection.IceConnectionState.FAILED -> {
                isUp = false
                host.onLink(userId, up = false)
                restartSoon(LOSS_GRACE_MS)
                // The other phone may not have noticed.
                askForRestart(REQUEST_GRACE_MS)
            }
            else -> Unit
        }
    }

    /**
     * ICE alone can't tell that someone is gone: after every restart it may say "connected" for a moment
     * with nobody there (as in a call between two, CallManager.watchPeer). A phone in the call sends audio
     * all the time, muted too. Without any for [PEER_UNREACHABLE_MS] they count as lost until some comes.
     */
    private fun watchAudio() {
        if (audioWatch != null) return
        audioWatch = scope.launch {
            val watch = PeerAudioWatch(SystemClock.elapsedRealtime())
            while (true) {
                delay(AUDIO_CHECK_MS)
                engine?.audioBytes { _, received ->
                    scope.launch {
                        val heard = watch.silentFor(received, SystemClock.elapsedRealtime()) < PEER_UNREACHABLE_MS
                        if (heard == isHeard || closed) return@launch
                        isHeard = heard
                        Diag.i(TAG, if (heard) "One person's audio again" else "Nothing from one person")
                        // Heard again, but ICE says it's down: ICE will say when it's up.
                        if (!heard || isUp) host.onLink(userId, up = heard)
                    }
                }
            }
        }
    }

    private fun applied(gen: Int) = gate.onRemoteApplied(gen).forEach { engine?.addIceCandidate(it.sdpMid, it.sdpMLineIndex, it.sdp) }

    /** How loud their voice is now, 0 to 1. */
    fun voiceLevel(onResult: (Double) -> Unit) {
        engine?.voiceLevel(onResult)
    }

    fun setMic(on: Boolean) {
        engine?.setMicEnabled(on)
    }

    private fun salt() = host.callId.toByteArray(Charsets.UTF_8)

    /** [fatal]: without it there is no connection. A failed restart leaves the one there is: ICE says if it's lost. */
    private fun step(what: String, fatal: Boolean = true, block: suspend () -> Unit): Job = scope.launch {
        turn.withLock {
            if (closed) return@withLock
            try {
                block()
            } catch (e: Exception) {
                // WebRTC not answering in time is a failure like others, though a timeout counts as a cancellation.
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                // Never goes on without its keys: the person is dropped, the call goes on.
                Diag.i(TAG, "Group call: $what failed for one person: ${e::class.simpleName}: ${e.message}")
                if (fatal) host.onLink(userId, up = false)
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        scope.cancel()
        offered?.wipe()
        offered = null
        offerKeys?.wipe()
        offerKeys = null
        engine?.let(host::release)
        engine = null
    }

    companion object {
        private const val TAG = "GroupCall"
        /** Within the time a connection has to come up (GroupCallSession.CONNECT_MS). */
        private val REPEAT_AFTER_MS = longArrayOf(5_000, 6_000, 8_000)
        private val SERVERS_RETRY_MS = longArrayOf(500, 1_500, 4_000)
        /** The one who called restarts by itself when it notices: most often first. */
        private const val REQUEST_GRACE_MS = 1_500L
        private val REQUEST_AGAIN_MS = longArrayOf(3_000, 6_000, 10_000)
        private const val LOSS_GRACE_MS = 300L
        private const val NETWORK_GRACE_MS = 500L
        private const val MAX_LAN = 8
        private const val DIRECT_CHECK_MS = 3_000L
        private const val AUDIO_CHECK_MS = 1_000L
        private const val RENEW_CHECK_MS = 60_000L
        private const val RENEW_MARGIN_S = 10 * 60L
        /** Of the usual hour: renewed at practically every restart. */
        private const val ANSWER_RENEW_WAIT_MS = 1_000L
        private const val ANSWER_RENEW_MARGIN_S = 55 * 60L
        private const val RESTART_TRIES = 3
        private const val RESTART_AGAIN_MS = 2_000L

        private fun IceServerDto.toWebRtc(): PeerConnection.IceServer {
            val builder = PeerConnection.IceServer.builder(urls)
            username?.let { builder.setUsername(it) }
            credential?.let { builder.setPassword(it) }
            return builder.createIceServer()
        }
    }
}
