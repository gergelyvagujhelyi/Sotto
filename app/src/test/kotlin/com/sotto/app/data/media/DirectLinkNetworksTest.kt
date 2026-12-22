package com.sotto.app.data.media

import org.junit.Assert.assertEquals
import org.junit.Test
import org.webrtc.PeerConnection

class DirectLinkNetworksTest {
    private fun ignored(onMobileData: Boolean) = PeerConnection.AdapterType.values()
        .filter { DirectLink.ignoredNetworks(onMobileData) and it.bitMask != 0 }
        .map { it.name }
        .toSet()

    @Test
    fun `a transfer on Wi-Fi leaves mobile data alone`() {
        assertEquals(
            setOf("LOOPBACK", "CELLULAR", "CELLULAR_2G", "CELLULAR_3G", "CELLULAR_4G", "CELLULAR_5G"),
            ignored(onMobileData = false),
        )
    }

    @Test
    fun `a transfer on mobile data may use it`() {
        assertEquals(setOf("LOOPBACK"), ignored(onMobileData = true))
    }
}
