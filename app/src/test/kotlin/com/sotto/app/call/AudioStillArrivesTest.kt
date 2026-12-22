package com.sotto.app.call

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioStillArrivesTest {
    private fun pair(network: String?, state: String) =
        CandidatePairState("srflx", "relay", null, state, localNetwork = network)

    @Test
    fun `only a checked mobile path counts as ready`() {
        assertTrue(mobilePathReady(listOf(pair("wifi", "failed"), pair("cellular", "succeeded"))))
        assertFalse(mobilePathReady(listOf(pair("wifi", "succeeded"), pair("cellular", "in-progress"))))
        assertFalse(mobilePathReady(listOf(pair("vpn", "succeeded"), pair(null, "succeeded"))))
        assertFalse(mobilePathReady(emptyList()))
    }

    private var reads = 0

    private fun arrives(vararg readings: Long?): Boolean = runBlocking {
        audioStillArrives(withinMs = 200, everyMs = 1) { readings[reads++.coerceAtMost(readings.lastIndex)] }
    }

    @Test
    fun `audio that goes on arriving is heard, without waiting for the limit`() {
        assertTrue(arrives(1_000, 1_200, 1_400, 1_600))
        assertEquals(3, reads)
    }

    @Test
    fun `a last packet from the old network doesn't count`() {
        assertFalse(arrives(1_000, 1_200, 1_200))
    }

    @Test
    fun `silence is not heard`() {
        assertFalse(arrives(1_000))
    }

    @Test
    fun `audio that comes back a moment after the move is heard`() {
        assertTrue(arrives(1_000, 1_000, 1_000, 1_200, 1_200, 1_400))
    }

    @Test
    fun `missing readings prove nothing, and don't hide the audio`() {
        assertFalse(arrives(null))
        reads = 0
        assertTrue(arrives(null, 1_000, null, 1_200, 1_400))
    }

    @Test
    fun `a reading that never comes doesn't hold up the answer`() {
        val heard = runBlocking {
            withTimeout(5_000) { audioStillArrives(withinMs = 50, everyMs = 1) { awaitCancellation() } }
        }
        assertFalse(heard)
    }
}
