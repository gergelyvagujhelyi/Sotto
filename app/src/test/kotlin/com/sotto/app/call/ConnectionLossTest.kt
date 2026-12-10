package com.sotto.app.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionLossTest {

    @Test
    fun `a call with no suspicion says nothing`() {
        val loss = ConnectionLoss()
        assertFalse(loss.suspected)
        assertNull(loss.showsNow(now = 5_000, silentMs = 20_000))
        assertFalse(loss.shown)
        assertFalse(loss.back())
    }

    @Test
    fun `the phone's network changes while the audio keeps arriving - nothing is said, and no chime after`() {
        val loss = ConnectionLoss()
        assertTrue(loss.suspect(now = 0))
        // The call asks while it suspects: each time, something had just arrived.
        for (now in 0L..30_000L step 500) assertNull(loss.showsNow(now, silentMs = 0))
        assertTrue(loss.suspected)
        // The check after the change finds the call fine: it was never said, so no chime.
        assertFalse(loss.back())
        assertFalse(loss.suspected)
    }

    @Test
    fun `ICE loses three checks and has them answered again a moment later - nothing is said`() {
        val loss = ConnectionLoss()
        loss.suspect(now = 10_000, byIce = true)
        assertNull(loss.showsNow(now = 10_000, silentMs = 0))
        assertNull(loss.showsNow(now = 10_300, silentMs = 0))
        assertFalse(loss.back()) // connected again after 300 ms
        assertFalse(loss.shown)
    }

    @Test
    fun `the network changes and the audio stops - said after a second of silence`() {
        val loss = ConnectionLoss()
        loss.suspect(now = 0)
        assertNull(loss.showsNow(now = 500, silentMs = 500))
        assertNull(loss.showsNow(now = 900, silentMs = LOSS_SHOWN_AFTER_SILENCE_MS - 1))
        assertEquals(LossShown.SILENCE, loss.showsNow(now = 1_000, silentMs = LOSS_SHOWN_AFTER_SILENCE_MS))
        assertTrue(loss.shown)
        // Back: it was said, so the chime plays.
        assertTrue(loss.back())
    }

    @Test
    fun `ICE reports the loss of a path that already went silent - said at once`() {
        // ICE takes two seconds to report a dead path: by then nothing has arrived for as long.
        val loss = ConnectionLoss()
        loss.suspect(now = 2_000, byIce = true)
        assertEquals(LossShown.SILENCE, loss.showsNow(now = 2_000, silentMs = 1_500))
    }

    @Test
    fun `ICE keeps reporting the loss while audio arrives - said after a second and a half`() {
        // The other phone can be heard, but nothing of ours gets through to it.
        val loss = ConnectionLoss()
        loss.suspect(now = 0, byIce = true)
        assertNull(loss.showsNow(now = LOSS_SHOWN_AFTER_ICE_MS - 1, silentMs = 0))
        assertEquals(LossShown.ICE, loss.showsNow(now = LOSS_SHOWN_AFTER_ICE_MS, silentMs = 0))
    }

    @Test
    fun `ICE's time counts from its own report, not from an earlier network change`() {
        val loss = ConnectionLoss()
        loss.suspect(now = 0) // the network changed
        assertFalse(loss.lostByIce)
        loss.suspect(now = 1_200, byIce = true) // ICE reports it a little later
        assertTrue(loss.lostByIce)
        assertNull(loss.showsNow(now = 1_600, silentMs = 0))
        assertNull(loss.showsNow(now = 1_200 + LOSS_SHOWN_AFTER_ICE_MS - 1, silentMs = 0))
        assertEquals(LossShown.ICE, loss.showsNow(now = 1_200 + LOSS_SHOWN_AFTER_ICE_MS, silentMs = 0))
        assertEquals(0L, loss.suspectedAt)
    }

    @Test
    fun `a suspicion from a network change alone is told apart from one ICE reports or one that is certain`() {
        val loss = ConnectionLoss()
        assertFalse(loss.byNetworkChangeOnly) // nothing suspected
        loss.suspect(now = 0)
        assertTrue(loss.byNetworkChangeOnly)
        // Said or not makes no difference: the other phone may have been silent already.
        assertEquals(LossShown.SILENCE, loss.showsNow(now = 100, silentMs = 5_000))
        assertTrue(loss.byNetworkChangeOnly)
        loss.suspect(now = 2_000, byIce = true)
        assertFalse(loss.byNetworkChangeOnly)
        loss.back()
        loss.suspect(now = 9_000, certain = true) // no network at all
        assertFalse(loss.byNetworkChangeOnly)
    }

    @Test
    fun `once the network is back, a loss that was certain is a suspicion like one from a network change`() {
        val loss = ConnectionLoss()
        loss.suspect(now = 0, certain = true) // no network at all
        assertEquals(LossShown.CERTAIN, loss.showsNow(now = 0, silentMs = null))
        loss.networkBack()
        // Still suspected and still said: only the connection showing itself back ends that.
        assertTrue(loss.suspected)
        assertTrue(loss.shown)
        assertTrue(loss.byNetworkChangeOnly)
        assertTrue(loss.back())
        // And a later suspicion isn't certain because that one was.
        loss.suspect(now = 50_000, certain = true)
        loss.back()
        loss.suspect(now = 60_000)
        assertNull(loss.showsNow(now = 60_100, silentMs = 0))
    }

    @Test
    fun `a certain loss is said at once`() {
        val loss = ConnectionLoss()
        loss.suspect(now = 0, certain = true) // ICE failed, or no network at all
        assertEquals(LossShown.CERTAIN, loss.showsNow(now = 0, silentMs = 0))
        assertTrue(loss.back())
    }

    @Test
    fun `a suspicion that becomes certain is said then`() {
        val loss = ConnectionLoss()
        assertTrue(loss.suspect(now = 0, byIce = true))
        assertNull(loss.showsNow(now = 100, silentMs = 0))
        assertFalse(loss.suspect(now = 200, byIce = true, certain = true)) // already suspected
        assertEquals(LossShown.CERTAIN, loss.showsNow(now = 200, silentMs = 0))
    }

    @Test
    fun `the loss is said once, not at every look`() {
        val loss = ConnectionLoss()
        loss.suspect(now = 0, byIce = true)
        assertEquals(LossShown.SILENCE, loss.showsNow(now = 2_000, silentMs = 2_000))
        assertNull(loss.showsNow(now = 2_500, silentMs = 2_500))
        assertTrue(loss.shown)
    }

    @Test
    fun `unknown silence proves nothing`() {
        val loss = ConnectionLoss()
        loss.suspect(now = 0)
        assertNull(loss.showsNow(now = 10_000, silentMs = null))
    }

    @Test
    fun `after it is back, the next suspicion starts afresh`() {
        val loss = ConnectionLoss()
        loss.suspect(now = 0, byIce = true, certain = true)
        assertEquals(LossShown.CERTAIN, loss.showsNow(now = 0, silentMs = 0))
        assertTrue(loss.back())
        assertNull(loss.suspectedAt)
        assertFalse(loss.lostByIce)
        // A new one: neither certain nor long lost by ICE because the last one was.
        assertTrue(loss.suspect(now = 60_000, byIce = true))
        assertNull(loss.showsNow(now = 60_100, silentMs = 0))
        assertFalse(loss.back())
    }
}
