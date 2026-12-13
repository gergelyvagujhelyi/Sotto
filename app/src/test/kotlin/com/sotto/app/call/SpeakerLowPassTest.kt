package com.sotto.app.call

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class SpeakerLowPassTest {

    /** [blocks] blocks of 10 ms of a tone at [hz], [rate] samples a second, at about speech level. */
    private fun tone(hz: Double, rate: Int, blocks: Int): List<FloatArray> {
        val n = rate / 100
        return List(blocks) { b ->
            FloatArray(n) { i -> (3000 * sin(2 * PI * hz * (b * n + i) / rate)).toFloat() }
        }
    }

    private fun rms(blocks: List<FloatArray>): Double {
        var sum = 0.0
        var count = 0
        for (block in blocks) for (s in block) {
            sum += s.toDouble() * s
            count++
        }
        return sqrt(sum / count)
    }

    /** How much quieter the tone plays on the speaker than as it came, in dB, once settled. */
    private fun lossDb(hz: Double, rate: Int): Double {
        val filter = SpeakerLowPass().apply { onSpeaker = true }
        val input = tone(hz, rate, 50)
        val output = input.map { it.copyOf() }
        for (block in output) filter.process(block, block.size)
        // Leave out the first 200 ms: the fade and the filter settling.
        return 20 * log10(rms(input.drop(20)) / rms(output.drop(20)))
    }

    @Test
    fun `off the speaker the voice plays exactly as it came`() {
        val filter = SpeakerLowPass()
        for (block in tone(12_000.0, 48_000, 5)) {
            val before = block.copyOf()
            filter.process(block, block.size)
            assertArrayEquals(before, block, 0f)
        }
    }

    @Test
    fun `on the speaker speech passes and the top of the range is taken out`() {
        for (rate in listOf(48_000, 32_000)) {
            assertEquals("1 kHz at $rate", 0.0, lossDb(1_000.0, rate), 0.1)
            assertEquals("3 kHz at $rate", 0.0, lossDb(3_000.0, rate), 0.1)
            assertTrue("5 kHz at $rate", lossDb(5_000.0, rate) < 0.5)
            assertTrue("10 kHz at $rate: ${lossDb(10_000.0, rate)}", lossDb(10_000.0, rate) > 20)
            assertTrue("12 kHz at $rate: ${lossDb(12_000.0, rate)}", lossDb(12_000.0, rate) > 30)
        }
        assertTrue(lossDb(16_000.0, 48_000) > 45)
    }

    @Test
    fun `at 16 kHz there is nothing to take out`() {
        val filter = SpeakerLowPass().apply { onSpeaker = true }
        for (block in tone(7_500.0, 16_000, 5)) {
            val before = block.copyOf()
            filter.process(block, block.size)
            assertArrayEquals(before, block, 0f)
        }
        assertEquals(16_000, filter.rateHz)
    }

    @Test
    fun `switching fades instead of jumping`() {
        // A loud high tone, the part that changes most when the filter comes in or goes out.
        val filter = SpeakerLowPass()
        val input = tone(12_000.0, 48_000, 40)
        val output = input.map { it.copyOf() }
        for ((b, block) in output.withIndex()) {
            filter.onSpeaker = b in 10 until 25
            filter.process(block, block.size)
        }
        // How far each played sample is from the tone as it came, relative to the tone's peak.
        val away = output.zip(input).flatMap { (o, i) -> o.indices.map { abs(o[it] - i[it]) / 3000f } }
        // Turning on: nothing taken out at first, all of it 30 ms (1440 samples) later.
        val on = 10 * 480
        assertTrue(away[on] < 0.01f)
        assertTrue(away.subList(on, on + 240).max() < 0.25f)
        // Turning off: back to exactly as it came after the 30 ms fade, and the filter starts clean.
        val off = 25 * 480
        assertTrue(away.subList(off, off + 240).max() > 0.5f)
        assertEquals(0f, away.subList(off + 1600, away.size).max(), 0f)
    }

    @Test
    fun `a new call starts clean, whatever the last one left`() {
        // The last call ended on the loudspeaker, mid-word: no block came after to fade out.
        val filter = SpeakerLowPass().apply { onSpeaker = true }
        for (block in tone(12_000.0, 48_000, 10)) filter.process(block, block.size)
        filter.onSpeaker = false
        filter.startCall()
        // The next one is on the earpiece: from its very first sample, exactly as it came.
        for (block in tone(1_000.0, 48_000, 3)) {
            val before = block.copyOf()
            filter.process(block, block.size)
            assertArrayEquals(before, block, 0f)
        }
    }

    @Test
    fun `a new playback rate fades the filter in again`() {
        val filter = SpeakerLowPass().apply { onSpeaker = true }
        for (block in tone(12_000.0, 48_000, 10)) filter.process(block, block.size)
        for (rate in listOf(32_000, 16_000, 48_000)) {
            val block = tone(12_000.0.coerceAtMost(rate / 2.0 - 500), rate, 1)[0]
            val before = block.copyOf()
            filter.process(block, block.size)
            // The first sample at the new rate plays (nearly) as it came: no jump to full strength.
            assertEquals("at $rate", before[1].toDouble(), block[1].toDouble(), 3000 * 0.01)
        }
    }

    @Test
    fun `the filter is a Butterworth one`() {
        val q = (0 until SpeakerLowPass.SECTIONS).map { SpeakerLowPass.butterworthQ(it) }
        val expected = listOf(0.5098, 0.6013, 0.9000, 2.5629)
        for ((got, want) in q.zip(expected)) assertEquals(want, got, 1e-4)
    }
}
