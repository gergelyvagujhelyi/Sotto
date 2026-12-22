package com.sotto.app.connection

import android.app.ActivityManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager

/**
 * Where a late push's time went, and what the phone was like as Sotto handled it, for Settings >
 * Diagnostics. A push's delay ([DeliveryLogState.latePushDelayMs]) runs from Google sending it
 * (Google's clock) to Sotto handling it; when Sotto's process and its push service started (this
 * phone's clock, ms since 1970, 0 unknown) tell whether Android started Sotto for the push, and how
 * much of the delay could have been Sotto's. Readings Android refuses stay null (unknown).
 */
data class PushConditions(
    /** When Sotto's process started. */
    val processStartedAt: Long = 0,
    /** When Android created Sotto's push service (before Sotto's own setup of it). */
    val serviceStartedAt: Long = 0,
    /** Android's standby bucket for Sotto (UsageStatsManager.STANDBY_BUCKET_*), 0 unknown. */
    val standbyBucket: Int = 0,
    /** The phone was in Doze as Sotto handled the push. */
    val dozing: Boolean? = null,
    val batterySaver: Boolean? = null,
    /** Android's battery optimisation applies to Sotto (it isn't "Unrestricted"). */
    val batteryOptimized: Boolean? = null,
    /** Sotto's background use is restricted (the app's battery setting "Restricted"). */
    val backgroundRestricted: Boolean? = null,
    val network: PushNetwork = PushNetwork.UNKNOWN,
    val vpn: Boolean = false,
) {
    /** These conditions with [reading] (network, VPN on) when Android gave one, else network unknown. */
    internal fun withNetwork(reading: Pair<PushNetwork, Boolean>?): PushConditions =
        if (reading == null) copy(network = PushNetwork.UNKNOWN, vpn = false) else copy(network = reading.first, vpn = reading.second)

    /** One line for DeliveryLog's preferences; [decode] reads it back. */
    fun encode(): String {
        var values = 0
        var known = 0
        fun put(flag: Int, value: Boolean?) {
            if (value == null) return
            known = known or flag
            if (value) values = values or flag
        }
        put(DOZING, dozing)
        put(SAVER, batterySaver)
        put(OPTIMIZED, batteryOptimized)
        put(RESTRICTED, backgroundRestricted)
        put(VPN, vpn)
        return listOf(processStartedAt, serviceStartedAt, standbyBucket, values, known, network.ordinal).joinToString(",")
    }

    companion object {
        private const val DOZING = 1
        private const val SAVER = 2
        private const val OPTIMIZED = 4
        private const val RESTRICTED = 8
        private const val VPN = 16

        /** What [encode] wrote; null for nothing or anything else. */
        fun decode(text: String?): PushConditions? {
            val parts = text?.split(",")?.map { it.toLongOrNull() ?: return null } ?: return null
            if (parts.size != 6) return null
            val values = parts[3].toInt()
            val known = parts[4].toInt()
            fun get(flag: Int): Boolean? = if (known and flag == 0) null else values and flag != 0
            return PushConditions(
                processStartedAt = parts[0],
                serviceStartedAt = parts[1],
                standbyBucket = parts[2].toInt(),
                dozing = get(DOZING),
                batterySaver = get(SAVER),
                batteryOptimized = get(OPTIMIZED),
                backgroundRestricted = get(RESTRICTED),
                network = PushNetwork.entries.getOrElse(parts[5].toInt()) { PushNetwork.UNKNOWN },
                vpn = get(VPN) == true,
            )
        }

        /**
         * The conditions for a push Android handed to Sotto at [handedAt] (wall clock), when the
         * phone's uptime clock read [handedElapsed]. The starts are worked out on the uptime clock
         * from that one moment, so a wall clock set meanwhile can't skew them. [serviceCreatedElapsed]:
         * when Android created the push service (uptime clock), 0 if it had handled a push before
         * (its start would be that push's). Never throws: a reading Android refuses stays unknown.
         */
        fun capture(context: Context, handedAt: Long, handedElapsed: Long, serviceCreatedElapsed: Long): PushConditions {
            fun <T> read(default: T, block: () -> T): T = try {
                block()
            } catch (_: Exception) {
                default
            }
            val power = read(null) { context.getSystemService(PowerManager::class.java) }
            val connectivity = read(null) { context.getSystemService(ConnectivityManager::class.java) }
            return PushConditions(
                processStartedAt = read(0L) { handedAt - (handedElapsed - android.os.Process.getStartElapsedRealtime()) },
                serviceStartedAt = if (serviceCreatedElapsed > 0) handedAt - (handedElapsed - serviceCreatedElapsed) else 0,
                standbyBucket = read(0) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        context.getSystemService(UsageStatsManager::class.java)?.appStandbyBucket ?: 0
                    } else {
                        0
                    }
                },
                dozing = read(null) { power?.isDeviceIdleMode },
                batterySaver = read(null) { power?.isPowerSaveMode },
                batteryOptimized = read(null) { power?.isIgnoringBatteryOptimizations(context.packageName)?.not() },
                // Android 8 has a "Background activity" switch but no way to read it: unknown.
                backgroundRestricted = read(null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted
                    } else {
                        null
                    }
                },
            ).withNetwork(connectivity?.let { read(null) { networkNow(it) } })
        }

        /**
         * The network Sotto's traffic goes over: the default one, or under a VPN (which often
         * names no transport of its own, like a firewall app's) the Wi-Fi or mobile data beneath.
         * No default network: [PushNetwork.NONE].
         */
        internal fun networkNow(connectivity: ConnectivityManager): Pair<PushNetwork, Boolean> {
            val active = connectivity.activeNetwork ?: return PushNetwork.NONE to false
            val caps = connectivity.getNetworkCapabilities(active) ?: return PushNetwork.UNKNOWN to false
            val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            fun of(c: NetworkCapabilities): PushNetwork? = when {
                c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> PushNetwork.WIFI
                c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> PushNetwork.MOBILE
                else -> null
            }
            val network = of(caps) ?: if (vpn) {
                @Suppress("DEPRECATION") // the only way to see the networks beneath a VPN
                val beneath = connectivity.allNetworks
                    .mapNotNull { connectivity.getNetworkCapabilities(it) }
                    .filter { !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) }
                    .mapNotNull { of(it) }
                // Both up (mobile data kept on beside Wi-Fi): Android sends traffic over the Wi-Fi.
                if (PushNetwork.WIFI in beneath) PushNetwork.WIFI else beneath.firstOrNull()
            } else {
                null
            }
            return (network ?: PushNetwork.OTHER) to vpn
        }
    }
}

/** The network as Sotto handled a push; [UNKNOWN] when Android didn't say. */
enum class PushNetwork { UNKNOWN, NONE, WIFI, MOBILE, OTHER }
