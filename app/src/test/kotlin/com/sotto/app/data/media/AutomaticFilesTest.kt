package com.sotto.app.data.media

import com.sotto.app.connection.PushNetwork
import org.junit.Assert.assertEquals
import org.junit.Test

class AutomaticFilesTest {
    private fun on(network: PushNetwork, metered: Boolean = false) =
        AutomaticFiles.on(network, metered, vpn = false, wifiWorks = false, mobileWorks = false)

    private fun underVpn(network: PushNetwork, wifi: Boolean, mobile: Boolean, metered: Boolean = false) =
        AutomaticFiles.on(network, metered, vpn = true, wifiWorks = wifi, mobileWorks = mobile)

    @Test
    fun `files come by themselves on Wi-Fi, not on a metered one`() {
        assertEquals(AutomaticFiles.COME, on(PushNetwork.WIFI))
        assertEquals(AutomaticFiles.COME, on(PushNetwork.OTHER))
        assertEquals(AutomaticFiles.STOP, on(PushNetwork.WIFI, metered = true))
    }

    @Test
    fun `mobile data stops them, also on an unlimited plan`() {
        assertEquals(AutomaticFiles.STOP, on(PushNetwork.MOBILE, metered = true))
        assertEquals(AutomaticFiles.STOP, on(PushNetwork.MOBILE, metered = false))
    }

    @Test
    fun `without a network one on its way waits for the Wi-Fi`() {
        assertEquals(AutomaticFiles.WAIT, on(PushNetwork.NONE))
        assertEquals(AutomaticFiles.WAIT, on(PushNetwork.UNKNOWN))
        assertEquals(AutomaticFiles.WAIT, underVpn(PushNetwork.OTHER, wifi = false, mobile = false))
    }

    @Test
    fun `under a VPN the network that works beneath it counts`() {
        assertEquals(AutomaticFiles.COME, underVpn(PushNetwork.WIFI, wifi = true, mobile = true))
        // Wi-Fi still connected, but without internet: the VPN goes over mobile data.
        assertEquals(AutomaticFiles.STOP, underVpn(PushNetwork.WIFI, wifi = false, mobile = true))
        assertEquals(AutomaticFiles.STOP, underVpn(PushNetwork.MOBILE, wifi = false, mobile = true))
        assertEquals(AutomaticFiles.STOP, underVpn(PushNetwork.WIFI, wifi = true, mobile = true, metered = true))
    }
}
