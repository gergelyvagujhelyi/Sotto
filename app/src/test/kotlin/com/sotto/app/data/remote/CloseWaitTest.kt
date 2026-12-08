package com.sotto.app.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a socket that nothing keeps may be closed, and which session a push replaces. */
class CloseWaitTest {

    @Test
    fun `a socket that isn't connecting can be closed at once`() {
        assertEquals(0, closeWaitMs(trying = false, signedInForMs = null, tryingForMs = 0))
        assertEquals(0, closeWaitMs(trying = false, signedInForMs = 1_000, tryingForMs = 2_000))
    }

    @Test
    fun `a connection being made gets its time to sign in`() {
        // Two seconds into an app start (the old close time): 28 more seconds to sign in.
        assertEquals(WAKE_SIGN_IN_MS - 2_000, closeWaitMs(trying = true, signedInForMs = null, tryingForMs = 2_000))
        assertEquals(1, closeWaitMs(trying = true, signedInForMs = null, tryingForMs = WAKE_SIGN_IN_MS - 1))
        // Out of time: a relay that can't be reached isn't tried for ever from the background.
        assertEquals(0, closeWaitMs(trying = true, signedInForMs = null, tryingForMs = WAKE_SIGN_IN_MS))
        assertEquals(0, closeWaitMs(trying = true, signedInForMs = null, tryingForMs = 10 * WAKE_SIGN_IN_MS))
    }

    @Test
    fun `a new session stays long enough to take what the relay kept`() {
        assertEquals(WAKE_LINGER_MS, closeWaitMs(trying = true, signedInForMs = 0, tryingForMs = 3_000))
        assertEquals(WAKE_LINGER_MS - 2_500, closeWaitMs(trying = true, signedInForMs = 2_500, tryingForMs = 5_500))
        assertEquals(0, closeWaitMs(trying = true, signedInForMs = WAKE_LINGER_MS, tryingForMs = 9_000))
        // However long connecting took: the session's time counts from its sign-in.
        assertEquals(WAKE_LINGER_MS - 100, closeWaitMs(trying = true, signedInForMs = 100, tryingForMs = 5 * WAKE_SIGN_IN_MS))
    }

    @Test
    fun `an old session closes at once, as when Sotto leaves the screen`() {
        assertEquals(0, closeWaitMs(trying = true, signedInForMs = 20 * 60_000, tryingForMs = 20 * 60_000 + 900))
    }

    @Test
    fun `a session that lost its relay and has been retrying for long closes at once`() {
        // On screen for an hour, the session dropped a moment ago, and Sotto leaves the screen.
        assertEquals(0, closeWaitMs(trying = true, signedInForMs = null, tryingForMs = 60 * 60_000))
    }

    @Test
    fun `one full try fits in the time to sign in`() {
        // 5 s to connect (the client's connect timeout), then the wait for the relay's answer.
        assertTrue(WAKE_SIGN_IN_MS >= 5_000 + SIGN_IN_TIMEOUT_MS)
    }

    @Test
    fun `no push, or no connection, means no push's work to wait for`() {
        assertEquals(0, pushWorkLeft(trying = true, sincePushMs = null, signedInForMs = null, tryingForMs = 1_000))
        assertEquals(0, pushWorkLeft(trying = true, sincePushMs = null, signedInForMs = 1_000, tryingForMs = 2_000))
        // Closed since (its work done, or given up): a change of network opens nothing for it.
        assertEquals(0, pushWorkLeft(trying = false, sincePushMs = 20_000, signedInForMs = null, tryingForMs = 20_000))
    }

    @Test
    fun `a push's connection has its time to sign in from the push`() {
        // The push started it.
        assertEquals(WAKE_SIGN_IN_MS - 3_000, pushWorkLeft(trying = true, sincePushMs = 3_000, signedInForMs = null, tryingForMs = 3_000))
        // The push found it connecting, ten minutes into a loop a transfer had kept.
        assertEquals(WAKE_SIGN_IN_MS - 3_000, pushWorkLeft(trying = true, sincePushMs = 3_000, signedInForMs = null, tryingForMs = 600_000))
        assertEquals(0, pushWorkLeft(trying = true, sincePushMs = WAKE_SIGN_IN_MS, signedInForMs = null, tryingForMs = WAKE_SIGN_IN_MS))
    }

    @Test
    fun `a connection that moved to another network gets its time again, but not for ever`() {
        // Restarted 35 s after the push: 40 s from then...
        assertEquals(WAKE_SIGN_IN_MS - 1_000, pushWorkLeft(trying = true, sincePushMs = 36_000, signedInForMs = null, tryingForMs = 1_000))
        // ...but never more than twice the time from the push, however often it restarts.
        assertEquals(1_000, pushWorkLeft(trying = true, sincePushMs = 2 * WAKE_SIGN_IN_MS - 1_000, signedInForMs = null, tryingForMs = 500))
        assertEquals(0, pushWorkLeft(trying = true, sincePushMs = 2 * WAKE_SIGN_IN_MS, signedInForMs = null, tryingForMs = 500))
    }

    @Test
    fun `a push's work is over once a session has been open long enough after it`() {
        assertEquals(WAKE_LINGER_MS - 1_000, pushWorkLeft(trying = true, sincePushMs = 5_000, signedInForMs = 1_000, tryingForMs = 5_000))
        // A session the push found open: the time counts from the push.
        assertEquals(WAKE_LINGER_MS - 2_000, pushWorkLeft(trying = true, sincePushMs = 2_000, signedInForMs = 60_000, tryingForMs = 61_000))
        assertEquals(0, pushWorkLeft(trying = true, sincePushMs = 30_000, signedInForMs = WAKE_LINGER_MS, tryingForMs = 31_000))
    }

    @Test
    fun `a push from long ago doesn't count for a session made much later`() {
        // It came while the phone had no network; an hour on the network is back, Sotto signs
        // in, and the user leaves the screen 3 s later: that close doesn't wait for the push.
        assertEquals(0, pushWorkLeft(trying = true, sincePushMs = 3_600_000, signedInForMs = 3_000, tryingForMs = 4_000))
        // A session that signed in at the very end of the push's time still gets its 6 s.
        val late = 2 * WAKE_SIGN_IN_MS - 1_000
        assertEquals(WAKE_LINGER_MS - 500, pushWorkLeft(trying = true, sincePushMs = late + 500, signedInForMs = 500, tryingForMs = 2_000))
        assertEquals(0, pushWorkLeft(trying = true, sincePushMs = 2 * WAKE_SIGN_IN_MS + WAKE_LINGER_MS, signedInForMs = 5_000, tryingForMs = 9_000))
    }
}
