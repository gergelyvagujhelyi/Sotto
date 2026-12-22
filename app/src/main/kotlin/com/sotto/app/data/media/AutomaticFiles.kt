package com.sotto.app.data.media

import com.sotto.app.connection.PushNetwork

/**
 * Whether files come by themselves, without a tap, on the network the phone is on: only on Wi-Fi
 * (or a cable) that isn't metered. Never on mobile data, also on a plan Android counts as unlimited.
 */
enum class AutomaticFiles {
    COME,
    /** On another network: none starts, and one on its way stops. */
    STOP,
    /** No working network, or Android can't tell: none starts, but one on its way waits, as the same Wi-Fi may be back. */
    WAIT;

    companion object {
        /**
         * Under a VPN Android doesn't say which network beneath it carries the traffic. A Wi-Fi does
         * while it has internet ([wifiWorks]); a connected one without it leaves the VPN on mobile
         * data ([mobileWorks]).
         */
        fun on(network: PushNetwork, metered: Boolean, vpn: Boolean, wifiWorks: Boolean, mobileWorks: Boolean): AutomaticFiles = when {
            network == PushNetwork.NONE || network == PushNetwork.UNKNOWN -> WAIT
            vpn && !wifiWorks -> if (mobileWorks) STOP else WAIT
            metered || network == PushNetwork.MOBILE -> STOP
            else -> COME
        }
    }
}
