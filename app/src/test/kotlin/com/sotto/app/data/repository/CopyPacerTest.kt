package com.sotto.app.data.repository

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CopyPacerTest {
    @Test
    fun `a burst goes at once, then copies go at the relay's rate, across albums`() = runTest {
        val pacer = CopyPacer(capacity = 120, perMinute = 240, now = { currentTime })
        // A 10-photo album to 31 members (30 copies a photo): four photos at once...
        repeat(4) { pacer.take(30) }
        assertEquals(0L, currentTime)
        // ...then one every 7.5 s (30 copies at 4 a second).
        pacer.take(30)
        assertEquals(7_500L, currentTime)
        pacer.take(30)
        assertEquals(15_000L, currentTime)
        // A second album right after doesn't start with a fresh allowance.
        pacer.take(30)
        assertEquals(22_500L, currentTime)
    }

    @Test
    fun `the allowance comes back with time, up to the burst`() = runTest {
        val pacer = CopyPacer(capacity = 120, perMinute = 240, now = { currentTime })
        pacer.take(120)
        kotlinx.coroutines.delay(10 * 60_000L)
        repeat(4) { pacer.take(30) }
        assertEquals(10 * 60_000L, currentTime)
        pacer.take(30)
        assertEquals(10 * 60_000L + 7_500L, currentTime)
        // More than the burst at once waits only for the burst.
        pacer.take(500)
        assertEquals(10 * 60_000L + 7_500L + 30_000L, currentTime)
    }

    @Test
    fun `a clock that goes back takes nothing away`() = runTest {
        var clock = 1_000_000L
        val pacer = CopyPacer(capacity = 120, perMinute = 240, now = { clock })
        pacer.take(60)
        clock -= 3_600_000L
        pacer.take(60)
        assertEquals(0L, currentTime)
    }
}
