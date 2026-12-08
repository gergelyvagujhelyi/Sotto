package com.sotto.app.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectUnlessWorkingTest {

    @Test
    fun `a connection being made right now is left to finish`() {
        // A push that started the app arrives while the app's own start is connecting.
        assertFalse(shouldReconnect(SocketState.CONNECTING, sinceStateMs = 800, sinceFrameMs = 60_000))
        assertFalse(shouldReconnect(SocketState.CONNECTING, sinceStateMs = CONNECT_GRACE_MS, sinceFrameMs = 60_000))
        // One that has taken too long is presumed stuck.
        assertTrue(shouldReconnect(SocketState.CONNECTING, sinceStateMs = CONNECT_GRACE_MS + 1, sinceFrameMs = 60_000))
    }

    @Test
    fun `a push leaves a sign-in waiting for the relay's answer, for as long as it may take`() {
        // A stalled uplink: the answer may take half a minute, and a push that comes meanwhile
        // (it used to restart the connection after 10 s) must leave it be.
        fun forPush(sinceStateMs: Long) =
            shouldReconnect(SocketState.SIGNING_IN, sinceStateMs, sinceFrameMs = 60_000, signInGraceMs = SIGN_IN_GRACE_MS)
        assertFalse(forPush(12_000))
        assertFalse(forPush(SIGN_IN_TIMEOUT_MS))
        // The wait ends by itself after SIGN_IN_TIMEOUT_MS: one that shows longer was paused.
        assertTrue(forPush(SIGN_IN_GRACE_MS + 1))
        assertTrue(SIGN_IN_GRACE_MS > SIGN_IN_TIMEOUT_MS)
    }

    @Test
    fun `coming on screen tries a sign-in afresh once it has waited ten seconds, as before`() {
        assertFalse(shouldReconnect(SocketState.SIGNING_IN, sinceStateMs = 3_000, sinceFrameMs = 60_000))
        assertTrue(shouldReconnect(SocketState.SIGNING_IN, sinceStateMs = CONNECT_GRACE_MS + 1, sinceFrameMs = 60_000))
        // Not live for the screens: nothing is announced on it yet.
        assertFalse(socketIsLive(SocketState.SIGNING_IN, sinceFrameMs = 0))
    }

    @Test
    fun `an open socket the relay spoke on recently is kept, a quiet one replaced`() {
        assertFalse(shouldReconnect(SocketState.OPEN, sinceStateMs = 120_000, sinceFrameMs = 24_000))
        assertFalse(shouldReconnect(SocketState.OPEN, sinceStateMs = 120_000, sinceFrameMs = QUIET_MS))
        // A frozen app's socket, or one on a route that went away, hears nothing for longer.
        assertTrue(shouldReconnect(SocketState.OPEN, sinceStateMs = 120_000, sinceFrameMs = QUIET_MS + 1))
    }

    @Test
    fun `waiting out a retry delay always connects now`() {
        assertTrue(shouldReconnect(SocketState.IDLE, sinceStateMs = 0, sinceFrameMs = 0))
    }

    @Test
    fun `screens skip their poll only while the socket is open and the relay spoke lately`() {
        assertTrue(socketIsLive(SocketState.OPEN, sinceFrameMs = 20_000))
        assertTrue(socketIsLive(SocketState.OPEN, sinceFrameMs = QUIET_MS))
        // Quiet too long: maybe dead, so poll as before.
        assertFalse(socketIsLive(SocketState.OPEN, sinceFrameMs = QUIET_MS + 1))
        // Not open: the poll is all there is.
        assertFalse(socketIsLive(SocketState.CONNECTING, sinceFrameMs = 0))
        assertFalse(socketIsLive(SocketState.IDLE, sinceFrameMs = 0))
    }

    @Test
    fun `pings often while someone may be waiting on the socket, rarely for the background connection alone`() {
        assertEquals(ACTIVE_PING_MS, pingIntervalMs(onScreen = true, callActive = false, transferActive = false))
        assertEquals(ACTIVE_PING_MS, pingIntervalMs(onScreen = false, callActive = true, transferActive = false))
        assertEquals(ACTIVE_PING_MS, pingIntervalMs(onScreen = false, callActive = false, transferActive = true))
        assertEquals(BACKGROUND_PING_MS, pingIntervalMs(onScreen = false, callActive = false, transferActive = false))
        // The relay closes a socket quiet for 5 minutes (WS_IDLE_TIMEOUT_SECONDS): a ping comes before.
        assertTrue(BACKGROUND_PING_MS + PONG_TIMEOUT_MS < 300_000)
        // A ping is answered (or the socket closed) before the next is due.
        assertTrue(ACTIVE_PING_MS > PONG_TIMEOUT_MS)
    }

    @Test
    fun `on the background interval a socket quiet for minutes is still live, not replaced`() {
        val quiet = quietLimitMs(BACKGROUND_PING_MS)
        assertEquals(QUIET_MS, quietLimitMs(ACTIVE_PING_MS))
        assertTrue(socketIsLive(SocketState.OPEN, sinceFrameMs = 150_000, quietMs = quiet))
        assertFalse(shouldReconnect(SocketState.OPEN, sinceStateMs = 600_000, sinceFrameMs = 150_000, quietMs = quiet))
        // Past the limit (a ping went unanswered, or the phone slept): dead.
        assertFalse(socketIsLive(SocketState.OPEN, sinceFrameMs = quiet + 1, quietMs = quiet))
        assertTrue(shouldReconnect(SocketState.OPEN, sinceStateMs = 600_000, sinceFrameMs = quiet + 1, quietMs = quiet))
    }
}
