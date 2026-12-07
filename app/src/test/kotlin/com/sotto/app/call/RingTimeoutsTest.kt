package com.sotto.app.call

import org.junit.Assert.assertTrue
import org.junit.Test

class RingTimeoutsTest {
    @Test
    fun `the caller keeps calling long enough for a late push to ring the other phone`() {
        // A call's push sometimes arrives 30 to 50 s late (seen on 2026-12-07), and the other phone
        // can only ring once it does. At 35 s the caller had often given up by then.
        assertTrue(CallManager.RINGING_TIMEOUT_MS >= 60_000L)
    }

    @Test
    fun `the called phone rings longer than the caller calls, so the caller's hangup ends it`() {
        assertTrue(CallManager.CALLEE_RINGING_TIMEOUT_MS > CallManager.RINGING_TIMEOUT_MS)
    }
}
