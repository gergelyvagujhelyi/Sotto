package com.sotto.app.call

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The chime for a call whose lost connection is back: two soft, warm notes a fifth apart, the
 * second ringing out gently. Pitched low and almost pure (no glassy tick, only a faint
 * overtone), with a rounded touch and a quiet level, so it isn't harsh in the ear. Synthesized,
 * so it's our own and needs no sound file. Pure, for tests.
 */
internal object ReconnectChime {
    const val SAMPLE_RATE = 48_000
    const val DURATION_SEC = 0.95

    private class Note(val startSec: Double, val freq: Double, val gain: Double, val decaySec: Double)

    private val NOTES = listOf(
        Note(0.000, 440.00, 0.85, 0.18), // A4
        Note(0.110, 659.25, 1.00, 0.35), // E5, a fifth up: it resolves
    )

    /** (frequency ratio, amplitude, decay in s): only a faint overtone, gone quickly. */
    private val PARTIALS = listOf(Triple(1.0, 1.0, 9.0), Triple(2.0, 0.03, 0.08))
    private const val ATTACK_SEC = 0.02
    private const val FADE_OUT_SEC = 0.15
    private const val PEAK = 0.5

    /** 16-bit mono PCM at [SAMPLE_RATE], peaking at 50 % of full scale. */
    fun synthesize(sampleRate: Int = SAMPLE_RATE): ShortArray {
        val n = (DURATION_SEC * sampleRate).toInt()
        val mix = DoubleArray(n)
        for (note in NOTES) {
            val start = (note.startSec * sampleRate).toInt()
            for (i in start until n) {
                val t = (i - start).toDouble() / sampleRate
                // A raised-cosine touch: rounded, without a click.
                val attack = if (t < ATTACK_SEC) 0.5 - 0.5 * cos(PI * t / ATTACK_SEC) else 1.0
                val envelope = attack * exp(-t / note.decaySec)
                var sample = 0.0
                for ((ratio, amplitude, decay) in PARTIALS) {
                    sample += amplitude * exp(-t / decay) * sin(2 * PI * note.freq * ratio * t)
                }
                mix[i] += note.gain * envelope * sample
            }
        }
        val fade = (FADE_OUT_SEC * sampleRate).toInt()
        for (k in 0 until fade) mix[n - 1 - k] *= k.toDouble() / fade
        val peak = mix.maxOf { abs(it) }.takeIf { it > 0.0 } ?: 1.0
        val scale = PEAK * Short.MAX_VALUE / peak
        return ShortArray(n) { (mix[it] * scale).roundToInt().toShort() }
    }
}

/** The signalling tones of a call, heard like in a phone call. */
internal enum class CallTone {
    /** Caller: the call is on its way, the other phone hasn't rung yet. Repeats. */
    CALLING,
    /** Caller: the other phone is ringing. Repeats, a double ring like a phone line's. */
    RINGBACK,
    /** Both: the call is through, you can talk. */
    CONNECTED,
    /** Both: the call is over. */
    ENDED,
    /** Caller: the other person declined, or is in another call. */
    BUSY,
    ;

    val repeats: Boolean get() = this == CALLING || this == RINGBACK
}

/**
 * The call tones, synthesized like [ReconnectChime], so they're our own and need no sound
 * files. The repeating ones are one period each, silence at the end, played in a loop. Pure,
 * for tests.
 */
internal object CallToneSynth {
    const val SAMPLE_RATE = 48_000

    /** Length in seconds: for a repeating tone, one period. */
    fun durationSec(tone: CallTone): Double = when (tone) {
        CallTone.CALLING -> 2.0
        CallTone.RINGBACK -> 3.0
        CallTone.CONNECTED -> 0.45
        CallTone.ENDED -> 0.6
        CallTone.BUSY -> 1.25
    }

    fun durationMs(tone: CallTone): Long = (durationSec(tone) * 1000).toLong()

    /**
     * How loud [tone] plays (0-1, of the call volume). The end tone is as soft as the
     * reconnected chime, about as loud as the reconnecting beeps.
     */
    fun volume(tone: CallTone): Float = if (tone == CallTone.ENDED) 0.3f else 1f

    /** 16-bit mono PCM at [sampleRate]; the louder tones peak at 70 % of full scale. */
    fun synthesize(tone: CallTone, sampleRate: Int = SAMPLE_RATE): ShortArray {
        val mix = DoubleArray((durationSec(tone) * sampleRate).toInt())
        val peak = when (tone) {
            CallTone.CALLING -> {
                // A soft single "tuu" every two seconds.
                burst(mix, sampleRate, 0.0, 0.3, listOf(440.0))
                0.45
            }
            CallTone.RINGBACK -> {
                // Two rings close together, then a pause: two tones a little apart, which
                // beat like a ringing line's.
                burst(mix, sampleRate, 0.0, 0.4, listOf(400.0, 450.0))
                burst(mix, sampleRate, 0.6, 0.4, listOf(400.0, 450.0))
                0.55
            }
            CallTone.CONNECTED -> {
                // Two quick notes going up a fourth.
                pluck(mix, sampleRate, 0.0, 659.25, 0.7, 0.10) // E5
                pluck(mix, sampleRate, 0.09, 880.0, 1.0, 0.16) // A5
                0.7
            }
            CallTone.ENDED -> {
                // Two soft, low notes going down a fifth: it's over. Like the reconnected
                // chime: a rounded touch and only a faint overtone, so it isn't harsh.
                pluck(mix, sampleRate, 0.0, 659.25, 0.85, 0.12, attack = 0.02, overtone = 0.03) // E5
                pluck(mix, sampleRate, 0.12, 440.0, 1.0, 0.22, attack = 0.02, overtone = 0.03) // A4
                0.5
            }
            CallTone.BUSY -> {
                // Three short beeps.
                for (k in 0 until 3) burst(mix, sampleRate, k * 0.5, 0.25, listOf(425.0))
                0.55
            }
        }
        if (!tone.repeats) {
            val fade = minOf((0.08 * sampleRate).toInt(), mix.size)
            for (k in 0 until fade) mix[mix.size - 1 - k] *= k.toDouble() / fade
        }
        val top = mix.maxOf { abs(it) }.takeIf { it > 0.0 } ?: 1.0
        val scale = peak * Short.MAX_VALUE / top
        return ShortArray(mix.size) { (mix[it] * scale).roundToInt().toShort() }
    }

    /** A steady tone of [freqs] together, eased in and out so it doesn't click. */
    private fun burst(mix: DoubleArray, sampleRate: Int, startSec: Double, lengthSec: Double, freqs: List<Double>) {
        val start = (startSec * sampleRate).toInt()
        val n = (lengthSec * sampleRate).toInt()
        val ramp = (0.015 * sampleRate).toInt()
        for (i in 0 until n) {
            if (start + i >= mix.size) break
            val t = i.toDouble() / sampleRate
            val edge = minOf(i, n - 1 - i)
            val envelope = if (edge < ramp) 0.5 - 0.5 * cos(PI * edge / ramp) else 1.0
            var sample = 0.0
            for (f in freqs) sample += sin(2 * PI * f * t)
            mix[start + i] += envelope * sample / freqs.size
        }
    }

    /** A note that starts softly ([attack] s) and dies away, with a touch of overtone. */
    private fun pluck(
        mix: DoubleArray,
        sampleRate: Int,
        startSec: Double,
        freq: Double,
        gain: Double,
        decaySec: Double,
        attack: Double = 0.004,
        overtone: Double = 0.08,
    ) {
        val start = (startSec * sampleRate).toInt()
        for (i in start until mix.size) {
            val t = (i - start).toDouble() / sampleRate
            val rise = if (t < attack) 0.5 - 0.5 * cos(PI * t / attack) else 1.0
            val sample = sin(2 * PI * freq * t) + overtone * exp(-t / 0.05) * sin(2 * PI * 2 * freq * t)
            mix[i] += gain * rise * exp(-t / decaySec) * sample
        }
    }
}

/**
 * Sounds of our own during a call: the call tones ([CallTone]) and the chime when a lost
 * connection is back. Played on the call's audio route (earpiece, speaker or headset, at the
 * call volume); the peer doesn't hear them. One repeating tone at a time.
 */
class CallSounds(private val scope: CoroutineScope) {
    @Volatile
    private var chime: ShortArray? = null
    private var preparing: Job? = null
    private val rendered = ConcurrentHashMap<CallTone, ShortArray>()

    private val loopLock = Any()
    /** Counts starts and stops, so a loop that was stopped while it was being set up never plays. */
    private var loopGeneration = 0
    private var loopTone: CallTone? = null
    private var loopTrack: AudioTrack? = null

    /** Render the chime ahead of time (it takes a moment of CPU), off the main thread. */
    fun prepare() {
        if (chime != null || preparing?.isActive == true) return
        preparing = scope.launch(Dispatchers.Default) { chime = ReconnectChime.synthesize() }
    }

    fun playReconnected() {
        scope.launch(Dispatchers.Default) {
            val samples = chime ?: ReconnectChime.synthesize().also { chime = it }
            playOnce(samples, ReconnectChime.SAMPLE_RATE, CHIME_VOLUME)
        }
    }

    /** Play [tone] once; a repeating tone goes through [startLoop]. */
    internal fun play(tone: CallTone) {
        scope.launch(Dispatchers.Default) { playOnce(samplesOf(tone), CallToneSynth.SAMPLE_RATE, CallToneSynth.volume(tone)) }
    }

    /** Repeat [tone] until [stopLoop], in place of the one repeating now (if another). */
    internal fun startLoop(tone: CallTone) {
        val generation = synchronized(loopLock) {
            if (loopTone == tone) return
            stopLoopLocked()
            loopTone = tone
            ++loopGeneration
        }
        scope.launch(Dispatchers.Default) {
            val samples = samplesOf(tone)
            val track = buildTrack(samples.size, CallToneSynth.SAMPLE_RATE) ?: return@launch
            synchronized(loopLock) {
                if (generation != loopGeneration) {
                    track.release()
                    return@launch
                }
                try {
                    track.write(samples, 0, samples.size)
                    track.setLoopPoints(0, samples.size, -1)
                    track.play()
                    loopTrack = track
                } catch (e: Exception) {
                    Log.w(TAG, "No $tone tone: ${e.message}")
                    track.release()
                }
            }
        }
    }

    internal fun stopLoop() {
        synchronized(loopLock) { stopLoopLocked() }
    }

    private fun stopLoopLocked() {
        loopGeneration++
        loopTone = null
        loopTrack?.let { track ->
            runCatching { track.stop() }
            track.release()
        }
        loopTrack = null
    }

    private fun samplesOf(tone: CallTone): ShortArray =
        rendered.getOrPut(tone) { CallToneSynth.synthesize(tone) }

    private suspend fun playOnce(samples: ShortArray, sampleRate: Int, volume: Float) {
        val track = buildTrack(samples.size, sampleRate) ?: return
        try {
            track.write(samples, 0, samples.size)
            track.setVolume(volume)
            track.play()
            delay(samples.size * 1000L / sampleRate + 200)
        } catch (e: Exception) {
            Log.w(TAG, "Call sound failed: ${e.message}")
        } finally {
            track.release()
        }
    }

    private fun buildTrack(frames: Int, sampleRate: Int): AudioTrack? = try {
        AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(frames * 2)
            .build()
    } catch (e: Exception) {
        Log.w(TAG, "No call sound: ${e.message}")
        null
    }

    private companion object {
        const val TAG = "CallSounds"
        /** About as loud as the reconnecting beeps (ToneGenerator at 70, about -16 dBFS). */
        const val CHIME_VOLUME = 0.3f
    }
}
