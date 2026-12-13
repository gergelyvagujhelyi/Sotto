package com.sotto.app.call

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * While a call plays on the phone's loudspeaker, keeps the other person's voice to the range of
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
 * never clicks. No allocation and no locks on the playback thread; [onSpeaker] is set from
 * other threads.
 */
internal class SpeakerLowPass {

    /** The call plays on the phone's own loudspeaker. */
    @Volatile var onSpeaker: Boolean = false

    /** The playback's sample rate in Hz, 0 until the first block. For the log. */
    @Volatile var rateHz: Int = 0
        private set

    /** Set by [startCall]; the playback thread clears its state before the next block. */
    @Volatile private var restart = false

    // The playback thread's state.
    private var coefficientsRate = 0
    private val b0 = DoubleArray(SECTIONS)
    private val b1 = DoubleArray(SECTIONS)
    private val b2 = DoubleArray(SECTIONS)
    private val a1 = DoubleArray(SECTIONS)
    private val a2 = DoubleArray(SECTIONS)
    private val z1 = DoubleArray(SECTIONS)
    private val z2 = DoubleArray(SECTIONS)
    /** How much of the filtered voice plays: 0 = as it came, 1 = filtered. */
    private var mix = 0f

    /**
     * A new call: forget the last one's filter and fade, so it can't ring on into this one (a
     * call that ends on the loudspeaker stops playing before its fade out). [onSpeaker] stays
     * as the call's audio route sets it.
     */
    fun startCall() {
        restart = true
    }

    /** Processes one block of [count] samples (10 ms) in place. */
    fun process(samples: FloatArray, count: Int) {
        if (count <= 0 || count > samples.size) return
        if (restart) {
            restart = false
            mix = 0f
            coefficientsRate = 0
            clear()
        }
        val rate = count * BLOCKS_PER_SECOND
        rateHz = rate
        val target = if (onSpeaker) 1f else 0f
        if (rate <= 2 * CUTOFF_HZ + NARROW_MARGIN_HZ) {
            // Nothing above the cutoff to take out (16 kHz playback goes up to 8 kHz only).
            // Should the rate rise again, the filter fades in from a clean start.
            mix = 0f
            clear()
            return
        }
        if (mix == 0f && target == 0f) {
            // Off: the voice plays exactly as it came, and the filter starts clean next time.
            clear()
            return
        }
        if (rate != coefficientsRate) {
            // A new rate starts the filter clean, so it fades in again instead of starting
            // at full strength from nothing.
            design(rate)
            mix = 0f
        }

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
        if (mix == 0f) clear()
    }

    private fun clear() {
        z1.fill(0.0)
        z2.fill(0.0)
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
        clear()
    }

    internal companion object {
        /** The top of a wideband phone call (AMR-WB, 50 Hz to 7 kHz). */
        const val CUTOFF_HZ = 7_000
        /** Fade between the voice as it came and the filtered one. */
        const val FADE_MS = 30
        const val SECTIONS = 4
        private const val BLOCKS_PER_SECOND = 100
        /** A rate this close above twice the cutoff has too little above it to bother with. */
        private const val NARROW_MARGIN_HZ = 2_000

        /** The Q of section [s] of an 8th-order Butterworth filter. */
        fun butterworthQ(s: Int): Double = 1 / (2 * cos((2 * s + 1) * PI / (4 * SECTIONS)))
    }
}
