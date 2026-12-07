package com.sotto.app.connection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PushConditionsTest {
    @Test
    fun `conditions read back as they were kept, unknown ones as unknown`() {
        val all = PushConditions(
            processStartedAt = 1_700_000_000_123, serviceStartedAt = 1_700_000_001_456, standbyBucket = 40,
            dozing = true, batterySaver = false, batteryOptimized = true, backgroundRestricted = false,
            network = PushNetwork.WIFI, vpn = true,
        )
        assertEquals(all, PushConditions.decode(all.encode()))
        assertEquals(PushConditions(), PushConditions.decode(PushConditions().encode()))
        val some = PushConditions(standbyBucket = 10, batteryOptimized = false, network = PushNetwork.MOBILE)
        val back = PushConditions.decode(some.encode())!!
        assertEquals(some, back)
        assertNull("a reading that failed stays unknown, not off", back.dozing)
    }

    @Test
    fun `a network reading Android refused is unknown, not no network`() {
        val c = PushConditions(network = PushNetwork.WIFI, vpn = true)
        assertEquals(PushConditions(network = PushNetwork.UNKNOWN, vpn = false), c.withNetwork(null))
        assertEquals(PushConditions(network = PushNetwork.NONE), PushConditions().withNetwork(PushNetwork.NONE to false))
        assertEquals(PushConditions(network = PushNetwork.WIFI, vpn = true), PushConditions().withNetwork(PushNetwork.WIFI to true))
    }

    @Test
    fun `anything else reads as nothing`() {
        assertNull(PushConditions.decode(null))
        assertNull(PushConditions.decode(""))
        assertNull(PushConditions.decode("1,2,3"))
        assertNull(PushConditions.decode("1,2,x,4,5,6"))
        // A network this version doesn't know: unknown, the rest still read.
        assertEquals(PushNetwork.UNKNOWN, PushConditions.decode("1,2,30,0,0,99")!!.network)
    }
}
