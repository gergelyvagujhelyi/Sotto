package com.sotto.app.call

import com.sotto.app.domain.model.AudioRoute
import com.sotto.app.domain.model.AudioRouteKind
import com.sotto.app.domain.model.CallDirection
import com.sotto.app.domain.model.CallState
import com.sotto.app.domain.model.CallStatus
import com.sotto.app.ui.text.UiText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EarScreenLockTest {
    private fun call(
        status: CallStatus,
        route: AudioRouteKind? = AudioRouteKind.EARPIECE,
        direction: CallDirection = CallDirection.OUTGOING,
    ) = CallState(
        callId = "call",
        peerId = "astrid",
        peerDisplayName = "Astrid",
        direction = direction,
        status = status,
        audioRoute = route?.let { AudioRoute(1, it, UiText.Plain("route"), "route") },
    )

    @Test
    fun `only the earpiece turns the screen off`() {
        AudioRouteKind.entries.forEach { kind ->
            assertEquals("$kind", kind == AudioRouteKind.EARPIECE, screenOffAtEar(call(CallStatus.CONNECTED, kind)))
        }
        assertFalse(screenOffAtEar(call(CallStatus.CONNECTED, route = null)))
    }

    @Test
    fun `an outgoing call does so from the start`() {
        assertTrue(screenOffAtEar(call(CallStatus.RINGING)))
        assertTrue(screenOffAtEar(call(CallStatus.CONNECTING)))
    }

    @Test
    fun `an incoming call does so once it is answered`() {
        assertFalse(screenOffAtEar(call(CallStatus.RINGING, direction = CallDirection.INCOMING)))
        assertTrue(screenOffAtEar(call(CallStatus.CONNECTING, direction = CallDirection.INCOMING)))
    }

    @Test
    fun `no call, or one that is over, leaves the screen alone`() {
        assertFalse(screenOffAtEar(null))
        CallStatus.entries.filter { it.isOver }.forEach { assertFalse("$it", screenOffAtEar(call(it))) }
    }
}
