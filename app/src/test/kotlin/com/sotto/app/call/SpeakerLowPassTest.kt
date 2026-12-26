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

    /** The filter with the setting on. */
    private fun narrowing() = SpeakerLowPass().apply { enabled = true }

    /** How much quieter the tone plays on the speaker than as it came, in dB, once settled. */
    private fun lossDb(hz: Double, rate: Int): Double {
        val filter = narrowing().apply { onSpeaker = true }
        val input = tone(hz, rate, 50)
        val output = input.map { it.copyOf() }
        for (block in output) filter.process(block, block.size)
        // Leave out the first 200 ms: the fade and the filter settling.
        return 20 * log10(rms(input.drop(20)) / rms(output.drop(20)))
    }

    @Test
    fun `off the speaker the voice plays exactly as it came`() {
        val filter = narrowing()
        for (block in tone(12_000.0, 48_000, 5)) {
            val before = block.copyOf()
            filter.process(block, block.size)
            assertArrayEquals(before, block, 0f)
        }
    }

    @Test
    fun `with the setting off, as it is by default, the speaker plays the voice exactly as it came`() {
        val filter = SpeakerLowPass().apply { onSpeaker = true }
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
        val filter = narrowing().apply { onSpeaker = true }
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
        val filter = narrowing()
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

    /** Speech-like: a 1 kHz tone that passes, and a quieter 12 kHz one that's taken out. */
    private fun voice(rate: Int, blocks: Int): List<FloatArray> {
        val n = rate / 100
        return List(blocks) { b ->
            FloatArray(n) { i ->
                val t = (b * n + i).toDouble() / rate
                (3000 * sin(2 * PI * 1_000 * t) + 1000 * sin(2 * PI * 12_000 * t)).toFloat()
            }
        }
    }

    /**
     * Block [index] of [voice] as it plays on the loudspeaker once the filter has long settled:
     * the 1 kHz part (a few samples late, as the filter delays it), the 12 kHz part gone.
     */
    private fun settled(rate: Int, index: Int): FloatArray {
        val filter = narrowing().apply { onSpeaker = true }
        val blocks = voice(rate, index + 1)
        for ((b, block) in blocks.withIndex()) filter.process(block, block.size, b * 10 * ms)
        return blocks[index]
    }

    /**
     * [played] never goes beyond the voice's own peak (no spike), and from sample [from] on it's
     * what the long-settled filter plays. Before that they differ by the filter's delay of a few
     * samples, which a filter that has only just started can't have yet.
     */
    private fun assertNoJump(what: String, played: FloatArray, settled: FloatArray, from: Int) {
        assertTrue("$what: peak ${played.maxOf { abs(it) }}", played.maxOf { abs(it) } < 4000f)
        val away = played.indices.drop(from).maxOf { abs(played[it] - settled[it]) }
        assertTrue("$what: $away away after sample $from", away < 100f)
    }

    private val ms = 1_000_000L

    @Test
    fun `a new call starts clean, whatever the last one left`() {
        // The last call ended on the loudspeaker, mid-word: no block came after to fade out.
        val filter = narrowing().apply { onSpeaker = true }
        for ((b, block) in voice(48_000, 10).withIndex()) filter.process(block, block.size, b * 10 * ms)
        // The next one starts a second later, on the earpiece: exactly as it came from the first sample.
        filter.onSpeaker = false
        for ((b, block) in tone(1_000.0, 48_000, 3).withIndex()) {
            val before = block.copyOf()
            filter.process(block, block.size, 1_100 * ms + b * 10 * ms)
            assertArrayEquals(before, block, 0f)
        }
        // And one on the loudspeaker is filtered from its first block, without a fade in.
        filter.onSpeaker = true
        val next = voice(48_000, 11)[10]
        filter.process(next, next.size, 3_000 * ms)
        assertNoJump("new call", next, settled(48_000, 10), from = 96)
    }

    @Test
    fun `a new playback rate keeps the filter on, without a jump`() {
        val filter = narrowing().apply { onSpeaker = true }
        var now = 0L
        for (block in voice(48_000, 10)) filter.process(block, block.size, now.also { now += 10 * ms })
        for (rate in listOf(32_000, 48_000)) {
            val block = voice(rate, 11)[10]
            filter.process(block, block.size, now.also { now += 10 * ms })
            // The 12 kHz part stays out at the new rate: the filter settles within 2 ms.
            assertNoJump("at $rate", block, settled(rate, 10), from = rate / 500)
        }
        // Through 16 kHz (nothing to take out there) and back up: on again at once.
        for (block in voice(16_000, 2)) filter.process(block, block.size, now.also { now += 10 * ms })
        val back = voice(48_000, 11)[10]
        filter.process(back, back.size, now)
        assertNoJump("back at 48 kHz", back, settled(48_000, 10), from = 96)
    }

    @Test
    fun `the filter is a Butterworth one`() {
        val q = (0 until SpeakerLowPass.SECTIONS).map { SpeakerLowPass.butterworthQ(it) }
        val expected = listOf(0.5098, 0.6013, 0.9000, 2.5629)
        for ((got, want) in q.zip(expected)) assertEquals(want, got, 1e-4)
    }
}
