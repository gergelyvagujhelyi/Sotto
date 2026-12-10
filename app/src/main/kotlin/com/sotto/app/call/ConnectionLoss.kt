package com.sotto.app.call

/** With nothing from the other phone for this long, a connection that may be lost is said to be. */
internal const val LOSS_SHOWN_AFTER_SILENCE_MS = 1_000L

/** With ICE reporting it lost for this long, a connection is said to be lost even while audio arrives. */
internal const val LOSS_SHOWN_AFTER_ICE_MS = 1_500L

/**
 * When a call says its connection is lost: "Reconnecting…", the beeps, and the chime once it is
 * back.
 *
 * Two things make a call suspect its connection: ICE reports it lost, or the phone's own network
 * changes. Neither means the audio has stopped.
 * - ICE reports a loss when three of its checks in a row went unanswered and two seconds have
 *   passed since the first (WebRtcEngine's settings). A check is sent once, never again, and
 *   arriving audio doesn't count as an answer. So it reports (measured on 2026-12-09 between two
 *   of the app's call engines on one emulator):
 *   - a gap of a second or two only once it is over. While nothing arrives ICE checks 20 times a
 *     second; once audio arrives again it waits 0.9 s for its next check, and the two seconds
 *     run out in that wait. Of 20 gaps of 1.5 s, 11 were reported, 0.6 to 1 s after the audio
 *     was back, 6 of them on one side only; of 20 gaps of 1.2 s, 4; of 20 gaps of 2 s, 19.
 *   - packet loss, now and then, while the audio plays on. With one packet in ten dropped each
 *     way for 20 minutes: 4 and 6 times on the two sides; with one in five, 37 and 45 times;
 *     with one in twenty, once; with none, never. Each lasted under half a second, none came on
 *     both sides at once, and audio arrived all through.
 * - A phone changes its default network while the call carries on over the one it is on: Wi-Fi
 *   that is briefly without internet while mobile data takes over, or coming home into Wi-Fi.
 *
 * Up to 0.7.53 either one said "Reconnecting…" at once. One phone beeped and then chimed in the
 * middle of a conversation (after a hiccup: once the two were talking again), and the other
 * phone knew nothing of it.
 *
 * The work to get the connection back still starts at once (ICE restarts, a fresh relay socket).
 * But the call only says so once the loss shows: nothing has arrived from the other phone for
 * [LOSS_SHOWN_AFTER_SILENCE_MS], or ICE has reported it lost for [LOSS_SHOWN_AFTER_ICE_MS] (the
 * other phone's audio may still arrive while nothing of ours gets through), or it is certain (ICE
 * failed, or the phone has no network at all). A suspicion that ends before that was never said,
 * and gets no chime. A path that stays dead is said as soon as before: ICE reports it two to
 * three seconds in, and by then nothing has arrived for over a second. Times are passed in, so
 * this is testable without a clock.
 */
internal class ConnectionLoss {
    /** When the connection came under suspicion (elapsed realtime); null while there is none. */
    var suspectedAt: Long? = null
        private set
    private var iceLostAt: Long? = null
    private var certain = false

    /** The call says the connection is lost. */
    var shown = false
        private set

    val suspected: Boolean get() = suspectedAt != null

    /** ICE reports the connection lost (and hasn't reported it back since). */
    val lostByIce: Boolean get() = iceLostAt != null

    /**
     * Suspected only because the phone's network changed: ICE hasn't reported the connection
     * lost, and nothing makes it certain. Such a suspicion doesn't end a call: if ICE goes on
     * saying connected, the connection isn't what is missing.
     */
    val byNetworkChangeOnly: Boolean get() = suspectedAt != null && iceLostAt == null && !certain

    /**
     * The connection may be lost, as of [now]. [byIce]: ICE reports it lost. [certain]: it is lost
     * for sure. Returns true when this starts the suspicion (false: it was there already).
     */
    fun suspect(now: Long, byIce: Boolean = false, certain: Boolean = false): Boolean {
        val first = suspectedAt == null
        if (first) suspectedAt = now
        if (byIce && iceLostAt == null) iceLostAt = now
        if (certain) this.certain = true
        return first
    }

    /**
     * Whether the call should say now that the connection is lost: what shows it, once, when the
     * loss first shows; null otherwise. [silentMs]: how long nothing has arrived from the other
     * phone; null when unknown.
     */
    fun showsNow(now: Long, silentMs: Long?): LossShown? {
        if (suspectedAt == null || shown) return null
        val by = when {
            certain -> LossShown.CERTAIN
            silentMs != null && silentMs >= LOSS_SHOWN_AFTER_SILENCE_MS -> LossShown.SILENCE
            iceLostAt?.let { now - it >= LOSS_SHOWN_AFTER_ICE_MS } == true -> LossShown.ICE
            else -> return null
        }
        shown = true
        return by
    }

    /** The connection is back, or was never gone. Returns whether its loss had been said. */
    fun back(): Boolean {
        val wasShown = shown
        suspectedAt = null
        iceLostAt = null
        certain = false
        shown = false
        return wasShown
    }
}

/**
 * How long nothing has arrived, from a WebRTC stats report: the report's time ([reportTimeUs],
 * microseconds) less the time its audio stream gives for the last packet ([lastPacketMs],
 * milliseconds on the same clock). Null when the report gives none; never below zero (the two
 * are read a moment apart).
 */
internal fun silenceMs(reportTimeUs: Double, lastPacketMs: Double?): Long? =
    lastPacketMs?.let { (reportTimeUs / 1000.0 - it).toLong().coerceAtLeast(0) }

/** What made a suspected loss show ([ConnectionLoss.showsNow]). */
internal enum class LossShown {
    /** It is lost for sure. */
    CERTAIN,
    /** Nothing has arrived from the other phone for [LOSS_SHOWN_AFTER_SILENCE_MS]. */
    SILENCE,
    /** ICE has reported it lost for [LOSS_SHOWN_AFTER_ICE_MS]. */
    ICE,
}
