package com.sotto.app.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoChoiceTest {
    private val mb = 1024L * 1024
    private val max = 98 * mb

    private fun choose(size: Long, seconds: Long, shortSide: Int = 1080) =
        VideoChoice.of(VideoInfo("v.mp4", size, seconds * 1000, shortSide), max)

    @Test
    fun `a camera video goes at 720p, and may go as it is`() {
        val choice = choose(size = 85 * mb, seconds = 40) as VideoChoice.Compress
        assertEquals(720, choice.plan.shortSide)
        assertEquals(2_000_000, choice.plan.videoBitrate)
        assertTrue(choice.originalFits)
        assertEquals(10_640_000, choice.plan.estimatedBytes)
    }

    @Test
    fun `one over the limit goes only compressed`() {
        assertFalse((choose(size = 400 * mb, seconds = 180) as VideoChoice.Compress).originalFits)
    }

    @Test
    fun `a long one is compressed more, so it fits`() {
        val choice = choose(size = 2000 * mb, seconds = 15 * 60) as VideoChoice.Compress
        assertEquals(480, choice.plan.shortSide)
        assertTrue(choice.plan.estimatedBytes <= max * 9 / 10)
    }

    @Test
    fun `one too long to fit is refused`() {
        assertEquals(VideoChoice.TooLarge, choose(size = 4000 * mb, seconds = 60 * 60))
    }

    @Test
    fun `a small picture isn't made larger`() {
        assertNull((choose(size = 80 * mb, seconds = 60, shortSide = 480) as VideoChoice.Compress).plan.shortSide)
    }

    @Test
    fun `one that is small already goes as it is`() {
        assertEquals(VideoChoice.AsItIs, choose(size = 9 * mb, seconds = 40))
        // Also when it's so long that compressing couldn't make it fit any better.
        assertEquals(VideoChoice.AsItIs, choose(size = 90 * mb, seconds = 60 * 60))
    }

    @Test
    fun `one this phone can't read goes as it is, if it fits`() {
        assertEquals(VideoChoice.AsItIs, choose(size = 9 * mb, seconds = 0, shortSide = 0))
        assertEquals(VideoChoice.TooLarge, choose(size = 99 * mb, seconds = 0, shortSide = 0))
    }

    @Test
    fun `a size nobody tells doesn't stop it`() {
        assertTrue((choose(size = -1, seconds = 40) as VideoChoice.Compress).originalFits)
    }

    @Test
    fun `one that came out too large is planned to fit the next time`() {
        val next = VideoPlan(480, 600_000, 90_000_000).smaller(madeBytes = 120_000_000, maxBytes = 100_000_000)
        assertEquals(VideoPlan(480, 450_000, 90_000_000), next)
    }
}
