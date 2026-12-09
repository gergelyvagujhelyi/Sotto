package com.sotto.app.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StaleCallOfferTest {
    private val now = 1_800_000_000_000L

    @Test
    fun `an offer's skew is how far its time is behind this phone's clock`() {
        assertEquals(60_000L, callOfferSkew("3f2b5c1e-1111-4222-8333-944455556666.${now - 60_000}", now))
        assertEquals(-10 * 60_000L, callOfferSkew("3f2b5c1e-1111-4222-8333-944455556666.${now + 10 * 60_000}", now))
    }

    @Test
    fun `a time too far off to subtract counts as far behind`() {
        assertEquals(Long.MAX_VALUE, callOfferSkew("3f2b5c1e-1111-4222-8333-944455556666.${Long.MIN_VALUE}", now))
        assertEquals(Long.MAX_VALUE, callOfferSkew("3f2b5c1e-1111-4222-8333-944455556666.${now - Long.MAX_VALUE - 1}", now))
    }

    @Test
    fun `call ids from older clients (plain uuid) have no time`() {
        assertNull(callOfferSkew("3f2b5c1e-1111-4222-8333-944455556666", now))
        assertNull(callOfferSkew("garbage.not-a-number", now))
    }
}
