package com.sotto.app.call

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * With "Narrower sound on speaker" on in Settings ([enabled]; off by default), and while a call
 * plays on the phone's loudspeaker, keeps the other person's voice to the range of
 * an ordinary phone call (up to [CUTOFF_HZ]), just before it plays (ADR-37).
 *
 * A loudspeaker sends the voice back into the microphone, and the echo canceller must take it
 * out before this phone's sound goes to the other person. It does worst in the top of the range
 * (above about 8 kHz), where a loud speaker also distorts: there the other person heard bits of
 * their own voice come back as a short, high-pitched hiss. Without that range in the speaker's
 * sound, there is none of it in the echo either. On the earpiece or a headset the voice plays
 * exactly as it came.
 *
 * An 8th-order Butterworth low-pass (four biquads) on WebRTC's playback thread, 10 ms at a time,
 * at whatever rate WebRTC processes the playback (told by the block's length): at 16 kHz there
 * is nothing above 8 kHz to take out. Switching fades over [FADE_MS], so the speaker button
 * never clicks, and whenever the filter starts from nothing (a new call, a new rate) it's
 * filled from the first sample, so it doesn't start with a step either. The object lives as
 * long as the app and serves every call: a pause in the playback ([NEW_STREAM_GAP_NS]) tells
 * it a new call began. No allocation and no locks on the playback thread; [enabled]
 * and [onSpeaker] are set from other threads.
 */
internal class SpeakerLowPass {

    /** Settings has it on, read when a call starts; without it the voice plays as it came. */
    @Volatile var enabled: Boolean = false

    /** The call plays on the phone's own loudspeaker. */
    @Volatile var onSpeaker: Boolean = false

    /** The playback's sample rate in Hz, 0 until the first block. For the log. */
    @Volatile var rateHz: Int = 0
        private set

    // The playback thread's state.
    private var coefficientsRate = 0
    private val b0 = DoubleArray(SECTIONS)
    private val b1 = DoubleArray(SECTIONS)
    private val b2 = DoubleArray(SECTIONS)
    private val a1 = DoubleArray(SECTIONS)
    private val a2 = DoubleArray(SECTIONS)
    private val z1 = DoubleArray(SECTIONS)
    private val z2 = DoubleArray(SECTIONS)
    /** The filter holds nothing yet: it starts from the first sample it gets ([prime]). */
    private var unprimed = true
    /** How much of the filtered voice plays: 0 = as it came, 1 = filtered. */
    private var mix = 0f
    /** When the last block came, in ns; [Long.MIN_VALUE] before the first. */
    private var lastBlockNs = Long.MIN_VALUE

    /**
     * Processes one block of [count] samples (10 ms) in place. [nowNs] is the time, for telling
     * a new stream of playback from the one before (a test gives its own).
     */
    fun process(samples: FloatArray, count: Int, nowNs: Long = System.nanoTime()) {
        if (count <= 0 || count > samples.size) return
        val target = if (enabled && onSpeaker) 1f else 0f
        val gap = lastBlockNs == Long.MIN_VALUE || nowNs - lastBlockNs > NEW_STREAM_GAP_NS
        lastBlockNs = nowNs
        if (gap) {
            // Nothing played just now (a new call, or playback that stopped): start as the route
            // is, with nothing left over from the last playback, and no fade (there's nothing
            // to fade from).
            mix = target
            unprimed = true
        }
        val rate = count * BLOCKS_PER_SECOND
        rateHz = rate
        if (rate <= 2 * CUTOFF_HZ + NARROW_MARGIN_HZ) {
            // Nothing above the cutoff to take out (16 kHz playback goes up to 8 kHz only).
            mix = target
            unprimed = true
            return
        }
        if (mix == 0f && target == 0f) {
            // Off: the voice plays exactly as it came.
            unprimed = true
            return
        }
        if (rate != coefficientsRate) {
            // A new rate: new coefficients, primed from the next sample, so the filter carries
            // on at the strength it had without a jump.
            design(rate)
            unprimed = true
        }
        if (unprimed) prime(samples[0].toDouble())

        val fadeStep = 1000f / (FADE_MS * rate)
        var m = mix
        for (i in 0 until count) {
            val dry = samples[i].toDouble()
            var y = dry
            for (s in 0 until SECTIONS) {
                // Transposed direct form II.
                val out = b0[s] * y + z1[s]
                z1[s] = b1[s] * y - a1[s] * out + z2[s]
                z2[s] = b2[s] * y - a2[s] * out
                y = out
            }
            m = when {
                m < target -> minOf(target, m + fadeStep)
                m > target -> maxOf(target, m - fadeStep)
                else -> m
            }
            samples[i] = (dry + (y - dry) * m).toFloat()
        }
        mix = m
        if (mix == 0f) unprimed = true
    }

    /**
     * Fills the filter as if [x] had been playing all along (each section passes a steady
     * level unchanged), so it starts from where the voice is instead of from silence, which
     * would be a step and a click.
     */
    private fun prime(x: Double) {
        for (s in 0 until SECTIONS) {
            z2[s] = (b2[s] - a2[s]) * x
            z1[s] = (b1[s] - a1[s]) * x + z2[s]
        }
        unprimed = false
    }

    /** A Butterworth low-pass at [CUTOFF_HZ] for [rate]: one biquad per pair of poles. */
    private fun design(rate: Int) {
        val w0 = 2 * PI * CUTOFF_HZ / rate
        val cosW = cos(w0)
        val sinW = sin(w0)
        for (s in 0 until SECTIONS) {
            val q = butterworthQ(s)
            val alpha = sinW / (2 * q)
            val a0 = 1 + alpha
            b0[s] = (1 - cosW) / 2 / a0
            b1[s] = (1 - cosW) / a0
            b2[s] = b0[s]
            a1[s] = -2 * cosW / a0
            a2[s] = (1 - alpha) / a0
        }
        coefficientsRate = rate
        unprimed = true
    }

    internal companion object {
        /** The top of a wideband phone call (AMR-WB, 50 Hz to 7 kHz). */
        const val CUTOFF_HZ = 7_000
        /** Fade between the voice as it came and the filtered one. */
        const val FADE_MS = 30
        /**
         * Blocks come every 10 ms while anything plays: a longer pause than this means the
         * playback stopped (a call ended), and the next block starts afresh.
         */
        const val NEW_STREAM_GAP_NS = 200_000_000L
        const val SECTIONS = 4
        private const val BLOCKS_PER_SECOND = 100
        /** A rate this close above twice the cutoff has too little above it to bother with. */
        private const val NARROW_MARGIN_HZ = 2_000

        /** The Q of section [s] of an 8th-order Butterworth filter. */
        fun butterworthQ(s: Int): Double = 1 / (2 * cos((2 * s + 1) * PI / (4 * SECTIONS)))
    }
}
