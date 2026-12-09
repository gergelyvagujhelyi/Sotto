package com.sotto.app.call

import com.sotto.app.domain.model.CallStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

class CallToneTest {
    private val rate = CallToneSynth.SAMPLE_RATE
    private val tones = CallTone.entries.associateWith { CallToneSynth.synthesize(it) }

    private fun ShortArray.rms(fromSec: Double, toSec: Double): Double {
        val slice = slice((fromSec * rate).toInt() until minOf(size, (toSec * rate).toInt()))
        return sqrt(slice.sumOf { it.toDouble() * it } / slice.size)
    }

    @Test
    fun `each tone is as long as it says`() {
        for ((tone, samples) in tones) {
            assertEquals(tone.name, (CallToneSynth.durationSec(tone) * rate).toInt(), samples.size)
        }
    }

    @Test
    fun `none clips, the repeating ones are softer`() {
        for ((tone, samples) in tones) {
            val peak = samples.maxOf { abs(it.toInt()) }
            assertTrue("$tone peak $peak", peak in 12_000..23_500)
            if (tone.repeats) assertTrue("$tone peak $peak", peak < 19_000)
        }
    }

    @Test
    fun `each starts and ends without a click, so the repeating ones loop seamlessly`() {
        for ((tone, samples) in tones) {
            assertTrue(tone.name, samples.take(8).all { abs(it.toInt()) < 300 })
            assertTrue(tone.name, samples.takeLast(8).all { abs(it.toInt()) < 300 })
        }
    }

    @Test
    fun `the ringback rings twice, then pauses`() {
        val ringback = tones.getValue(CallTone.RINGBACK)
        assertTrue(ringback.rms(0.05, 0.35) > 5_000) // first ring
        assertTrue(ringback.rms(0.45, 0.55) < 100) // the gap
        assertTrue(ringback.rms(0.65, 0.95) > 5_000) // second ring
        assertTrue(ringback.rms(1.05, 3.0) < 1) // the pause
    }

    @Test
    fun `the busy tone beeps three times`() {
        val busy = tones.getValue(CallTone.BUSY)
        for (k in 0 until 3) {
            assertTrue("beep $k", busy.rms(k * 0.5 + 0.05, k * 0.5 + 0.2) > 5_000)
        }
        assertTrue(busy.rms(0.3, 0.45) < 1)
        assertTrue(busy.rms(0.8, 0.95) < 1)
    }

    @Test
    fun `connected and ended are short notes that die away`() {
        for (tone in listOf(CallTone.CONNECTED, CallTone.ENDED)) {
            val samples = tones.getValue(tone)
            assertTrue(tone.name, samples.rms(0.1, 0.2) > samples.rms(samples.size.toDouble() / rate - 0.1, samples.size.toDouble() / rate))
        }
    }

    @Test
    fun `the end tone plays softly, about as loud as the reconnecting beeps`() {
        val peak = tones.getValue(CallTone.ENDED).maxOf { abs(it.toInt()) } * CallToneSynth.volume(CallTone.ENDED)
        assertTrue("played peak $peak", peak in 4_500f..5_500f) // about -16 dBFS
        assertEquals(1f, CallToneSynth.volume(CallTone.CONNECTED)) // the connected tone stays as it was
    }

    @Test
    fun `the end tone follows how the call ended`() {
        assertEquals(CallTone.ENDED, endTone(CallStatus.ENDED, hadCallAudio = true))
        assertEquals(CallTone.ENDED, endTone(CallStatus.FAILED, hadCallAudio = true))
        assertEquals(CallTone.ENDED, endTone(CallStatus.UNAVAILABLE, hadCallAudio = true))
        assertEquals(CallTone.ENDED, endTone(CallStatus.PEER_GONE, hadCallAudio = true))
        assertEquals(CallTone.BUSY, endTone(CallStatus.BUSY, hadCallAudio = true))
        assertEquals(CallTone.BUSY, endTone(CallStatus.REJECTED, hadCallAudio = true))
        // An incoming call that only rang, or that this side declined: the ringer just stops.
        assertNull(endTone(CallStatus.ENDED, hadCallAudio = false))
        assertNull(endTone(CallStatus.REJECTED, hadCallAudio = false))
        // Not over: no end tone.
        assertNull(endTone(CallStatus.CONNECTED, hadCallAudio = true))
    }

    /** Also leaves previews to listen to: app/build/call-tone-<name>.wav (a repeating one three times). */
    @Test
    fun `render previews`() {
        File("build").mkdirs()
        for ((tone, once) in tones) {
            val samples = if (tone.repeats) once + once + once else once
            val data = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            samples.forEach { data.putShort(it) }
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()); putInt(36 + samples.size * 2); put("WAVE".toByteArray())
                put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1)
                putInt(rate); putInt(rate * 2); putShort(2); putShort(16)
                put("data".toByteArray()); putInt(samples.size * 2)
            }
            File("build/call-tone-${tone.name.lowercase()}.wav").writeBytes(header.array() + data.array())
        }
    }
}
