package com.sotto.app.connection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PushConditionsTest {
    @Test
    fun `conditions read back as they were kept`() {
        val all = PushConditions(
            processStartedAt = 1_700_000_000_123, serviceStartedAt = 1_700_000_001_456, standbyBucket = 40,
            dozing = true, batterySaver = true, batteryOptimized = true, backgroundRestricted = true,
            network = PushNetwork.WIFI, vpn = true,
        )
        assertEquals(all, PushConditions.decode(all.encode()))
        assertEquals(PushConditions(), PushConditions.decode(PushConditions().encode()))
        val some = PushConditions(standbyBucket = 10, batteryOptimized = true, network = PushNetwork.MOBILE)
        assertEquals(some, PushConditions.decode(some.encode()))
    }

    @Test
    fun `anything else reads as unknown`() {
        assertNull(PushConditions.decode(null))
        assertNull(PushConditions.decode(""))
        assertNull(PushConditions.decode("1,2,3"))
        assertNull(PushConditions.decode("1,2,x,4,5"))
        // A network this version doesn't know: unknown, the rest still read.
        assertEquals(PushNetwork.UNKNOWN, PushConditions.decode("1,2,30,0,99")!!.network)
    }
}
