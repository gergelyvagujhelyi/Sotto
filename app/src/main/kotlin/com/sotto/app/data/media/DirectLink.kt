package com.sotto.app.data.media

import android.content.Context
import com.sotto.app.call.WebRtcEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

/**
 * One file, straight from phone to phone over a WebRTC data channel (ADR-29). It's given
 * STUN servers only, never TURN, so it can't fall back to the relay: either the phones
 * reach each other, or it fails and the file goes through the store. ICE isn't trickled:
 * each side sends its description once, with every candidate in it, so the handshake is
 * two messages. The bytes sent are the file's encrypted form, so the receiver checks them
 * exactly as a download from the store.
 *
 * [onMobileData]: mobile data is the network the phone uses. If not (it's on Wi-Fi), the file
 * never takes mobile data, which Android may keep connected beside the Wi-Fi.
 */
class DirectLink(context: Context, stunUrls: List<String>, onMobileData: Boolean) {
    private val pc: PeerConnection
    private val gathered = CompletableDeferred<Unit>()
    private val opened = CompletableDeferred<Unit>()
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    private val incoming = Channel<ByteArray>(Channel.UNLIMITED)
    @Volatile private var channel: DataChannel? = null
    private val candidates = java.util.concurrent.CopyOnWriteArrayList<String>()

    init {
        val factory = sharedFactory(context, ignoredNetworks(onMobileData))
        val config = PeerConnection.RTCConfiguration(stunUrls.map { PeerConnection.IceServer.builder(it).createIceServer() }).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            // Keeps gathering as networks appear: a factory that just started may not have
            // found the phone's interfaces yet when the first round ends.
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        pc = factory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                log("gathering $state")
                if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
            }
            override fun onDataChannel(dc: DataChannel?) {
                dc?.let { attach(it) }
            }
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                log("ice $state")
                if (state == PeerConnection.IceConnectionState.FAILED) {
                    opened.completeExceptionally(IllegalStateException("No direct path"))
                    incoming.close(IllegalStateException("Direct connection lost"))
                }
            }
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceCandidate(candidate: IceCandidate?) {
                candidate?.sdp?.let { candidates.add(it) }
            }
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
        }) ?: error("No peer connection")
    }

    private fun attach(dc: DataChannel) {
        channel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previous: Long) {}
            override fun onStateChange() {
                log("channel ${dc.state()}")
                when (dc.state()) {
                    DataChannel.State.OPEN -> opened.complete(Unit)
                    DataChannel.State.CLOSED -> {
                        opened.completeExceptionally(IllegalStateException("Channel closed"))
                        incoming.close()
                    }
                    else -> Unit
                }
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                incoming.trySend(bytes)
            }
        })
        if (dc.state() == DataChannel.State.OPEN) opened.complete(Unit)
    }

    /** The receiver's side: opens the channel and returns its offer, all candidates included. */
    suspend fun offer(): String {
        attach(pc.createDataChannel("file", DataChannel.Init().apply { ordered = true }))
        val sdp = sdp { pc.createOffer(it, MediaConstraints()) }
        set { pc.setLocalDescription(it, sdp) }
        return localDescription()
    }

    /** The sender's side: takes the receiver's offer and returns the answer. */
    suspend fun answer(offer: String): String {
        set { pc.setRemoteDescription(it, SessionDescription(SessionDescription.Type.OFFER, offer)) }
        val sdp = sdp { pc.createAnswer(it, MediaConstraints()) }
        set { pc.setLocalDescription(it, sdp) }
        return localDescription()
    }

    suspend fun acceptAnswer(answer: String) =
        set { pc.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer)) }

    suspend fun awaitOpen(timeoutMs: Long) = withTimeout(timeoutMs) { opened.await() }

    /**
     * Sends [file] in 64 KiB messages, keeping at most 1 MiB queued. Fails when the queue
     * doesn't move for [STALL_MS] (the other phone stopped taking it), so the file goes
     * through the store instead.
     */
    suspend fun send(file: File, onProgress: (Long) -> Unit) {
        val dc = channel ?: error("No channel")
        val buffer = ByteArray(CHUNK)
        var sent = 0L
        file.inputStream().buffered().use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                awaitQueuedAtMost(dc, MAX_QUEUED)
                if (!dc.send(DataChannel.Buffer(ByteBuffer.wrap(buffer.copyOf(n)), true))) error("Send failed")
                sent += n
                onProgress(sent)
            }
        }
        // Everything handed over before the caller says it's done, within a minute. A channel
        // the other phone closed meanwhile isn't a failure here: its DONE (or not) decides.
        awaitQueuedAtMost(dc, 0, drain = true)
    }

    /**
     * Waits until at most [limit] bytes are queued; fails if the channel closes or the queue
     * stalls. The final [drain] also has a limit in all ([DRAIN_MS]) and ends at a closed channel.
     */
    private suspend fun awaitQueuedAtMost(dc: DataChannel, limit: Long, drain: Boolean = false) {
        var lowest = dc.bufferedAmount()
        val startedAt = System.nanoTime()
        var movedAt = startedAt
        while (true) {
            val queued = dc.bufferedAmount()
            if (queued <= limit) return
            if (dc.state() != DataChannel.State.OPEN) {
                if (drain) return
                error("Channel closed")
            }
            if (drain && System.nanoTime() - startedAt > DRAIN_MS * 1_000_000) error("Not sent within ${DRAIN_MS / 1000} s")
            if (queued < lowest) {
                lowest = queued
                movedAt = System.nanoTime()
            } else if (System.nanoTime() - movedAt > STALL_MS * 1_000_000) {
                error("No progress for ${STALL_MS / 1000} s")
            }
            delay(10)
        }
    }

    /** Writes exactly [total] bytes that arrive into [out]. */
    suspend fun receive(out: OutputStream, total: Long, onProgress: (Long) -> Unit) {
        var got = 0L
        while (got < total) {
            val chunk = withTimeout(CHUNK_TIMEOUT_MS) { incoming.receive() }
            if (got + chunk.size > total) error("More than expected")
            out.write(chunk)
            got += chunk.size
            onProgress(got)
        }
    }

    /** Ends the connection; again does nothing. */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { channel?.close() }
        runCatching { pc.dispose() }
    }

    private suspend fun localDescription(): String {
        // Without trickle: wait for the candidates (a few seconds at most), then a moment
        // for the rest of them.
        runCatching {
            withTimeout(GATHER_TIMEOUT_MS) {
                while (candidates.isEmpty()) delay(100)
                withTimeout(SETTLE_MS) { gathered.await() }
            }
        }
        var sdp = pc.localDescription?.description ?: error("No local description")
        // Sometimes the description comes without the candidates found meanwhile: add them,
        // or the other phone can only find this one by luck.
        if (sdp.lines().none { it.startsWith("a=candidate") } && candidates.isNotEmpty()) {
            sdp = sdp.trimEnd() + "\r\n" + candidates.joinToString("") { "a=${it.removePrefix("a=")}\r\n" } + "a=end-of-candidates\r\n"
        }
        log("description with ${sdp.lines().count { it.startsWith("a=candidate") }} candidates: " +
            sdp.lines().filter { it.startsWith("a=candidate") }.joinToString(" | ") { it.split(" ").let { f -> "${f.getOrNull(7)} ${f.getOrNull(2)}" } })
        return sdp
    }

    private fun log(text: String) {
        if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.d("DirectLink", text)
    }

    private suspend fun sdp(create: (SdpObserver) -> Unit): SessionDescription = suspendCoroutine { cont ->
        create(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) = cont.resume(sdp)
            override fun onCreateFailure(error: String?) = cont.resumeWithException(IllegalStateException(error))
            override fun onSetSuccess() {}
            override fun onSetFailure(error: String?) {}
        })
    }

    private suspend fun set(apply: (SdpObserver) -> Unit): Unit = suspendCoroutine { cont ->
        apply(object : SdpObserver {
            override fun onSetSuccess() = cont.resume(Unit)
            override fun onSetFailure(error: String?) = cont.resumeWithException(IllegalStateException(error))
            override fun onCreateSuccess(sdp: SessionDescription?) {}
            override fun onCreateFailure(error: String?) {}
        })
    }

    internal companion object {
        private const val CHUNK = 64 * 1024
        private const val MAX_QUEUED = 1024L * 1024
        private const val GATHER_TIMEOUT_MS = 8_000L
        private const val SETTLE_MS = 1_500L

        /** WebRTC may name a mobile network by its generation as well. */
        private val MOBILE_ADAPTERS = listOf(
            PeerConnection.AdapterType.CELLULAR,
            PeerConnection.AdapterType.CELLULAR_2G,
            PeerConnection.AdapterType.CELLULAR_3G,
            PeerConnection.AdapterType.CELLULAR_4G,
            PeerConnection.AdapterType.CELLULAR_5G,
        )

        private val factories = mutableMapOf<Int, PeerConnectionFactory>()

        /**
         * The kinds of network a transfer leaves alone. The app may use mobile data beside Wi-Fi
         * since it holds CHANGE_NETWORK_STATE (for calls); a file on Wi-Fi mustn't. Loopback
         * always: WebRTC skips it by default, but giving it a mask replaces that default.
         */
        fun ignoredNetworks(onMobileData: Boolean): Int {
            val loopback: Int = PeerConnection.AdapterType.LOOPBACK.bitMask
            return if (onMobileData) loopback else MOBILE_ADAPTERS.fold(loopback) { mask, type -> mask or type.bitMask }
        }

        /**
         * One factory for the process per set of [ignored] networks: it watches the networks, so
         * it must have had time to find them.
         */
        private fun sharedFactory(context: Context, ignored: Int): PeerConnectionFactory = synchronized(factories) {
            factories.getOrPut(ignored) {
                WebRtcEngine.initOnce(context)
                val options = PeerConnectionFactory.Options().apply { networkIgnoreMask = ignored }
                PeerConnectionFactory.builder().setOptions(options).createPeerConnectionFactory()
            }
        }
        private const val CHUNK_TIMEOUT_MS = 20_000L
        /** How long the send queue may stand still before the direct way counts as failed. */
        private const val STALL_MS = 30_000L
        /** The longest the last queued bytes may take to go out. */
        private const val DRAIN_MS = 60_000L
    }
}
