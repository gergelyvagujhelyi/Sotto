package com.sotto.app.connection

import android.app.ActivityManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock

/**
 * Where a push's time went, and what the phone was like as it came, for Settings > Diagnostics.
 * A push's delay ([DeliveryLogState.pushDelayMs]) runs from Google sending it to Sotto handling
 * it; these times split it: did Google and Android hold it before Sotto ran, or did Sotto take
 * long to start or to handle it? Times are this phone's clock (ms since 1970), 0 when unknown.
 */
data class PushConditions(
    /** When Sotto's process started: after the push was sent, the push started it. */
    val processStartedAt: Long = 0,
    /** When Android created Sotto's push service to pass the push on (after Sotto's own start). */
    val serviceStartedAt: Long = 0,
    /** Android's standby bucket for Sotto (UsageStatsManager.STANDBY_BUCKET_*), 0 unknown. */
    val standbyBucket: Int = 0,
    /** The phone was in Doze (idle, the screen off for a while). */
    val dozing: Boolean = false,
    val batterySaver: Boolean = false,
    /** Android's battery optimisation applies to Sotto (it isn't "Unrestricted"). */
    val batteryOptimized: Boolean = false,
    /** Sotto's background use is restricted (the app's battery setting "Restricted"). */
    val backgroundRestricted: Boolean = false,
    val network: PushNetwork = PushNetwork.UNKNOWN,
    val vpn: Boolean = false,
) {
    /** One line for DeliveryLog's preferences; [decode] reads it back. */
    fun encode(): String {
        val flags = (if (dozing) DOZING else 0) or (if (batterySaver) SAVER else 0) or
            (if (batteryOptimized) OPTIMIZED else 0) or (if (backgroundRestricted) RESTRICTED else 0) or
            (if (vpn) VPN else 0)
        return listOf(processStartedAt, serviceStartedAt, standbyBucket, flags, network.ordinal).joinToString(",")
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
            if (parts.size != 5) return null
            val flags = parts[3].toInt()
            return PushConditions(
                processStartedAt = parts[0],
                serviceStartedAt = parts[1],
                standbyBucket = parts[2].toInt(),
                dozing = flags and DOZING != 0,
                batterySaver = flags and SAVER != 0,
                batteryOptimized = flags and OPTIMIZED != 0,
                backgroundRestricted = flags and RESTRICTED != 0,
                network = PushNetwork.entries.getOrElse(parts[4].toInt()) { PushNetwork.UNKNOWN },
                vpn = flags and VPN != 0,
            )
        }

        /**
         * The conditions now, in Sotto's push service that Android created at [serviceStartedAt].
         * Never throws: a reading Android refuses is left unknown.
         */
        fun capture(context: Context, serviceStartedAt: Long): PushConditions {
            val now = System.currentTimeMillis()
            fun <T> read(default: T, block: () -> T): T = try {
                block()
            } catch (_: Exception) {
                default
            }
            val power = read(null) { context.getSystemService(PowerManager::class.java) }
            val connectivity = read(null) { context.getSystemService(ConnectivityManager::class.java) }
            val capabilities = read(null) { connectivity?.let { it.getNetworkCapabilities(it.activeNetwork) } }
            return PushConditions(
                processStartedAt = read(0L) {
                    now - (SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime())
                },
                serviceStartedAt = serviceStartedAt,
                standbyBucket = read(0) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        context.getSystemService(UsageStatsManager::class.java)?.appStandbyBucket ?: 0
                    } else {
                        0
                    }
                },
                dozing = read(false) { power?.isDeviceIdleMode == true },
                batterySaver = read(false) { power?.isPowerSaveMode == true },
                batteryOptimized = read(false) { power?.isIgnoringBatteryOptimizations(context.packageName) == false },
                backgroundRestricted = read(false) {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                        context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true
                },
                network = when {
                    connectivity == null -> PushNetwork.UNKNOWN
                    capabilities == null -> PushNetwork.NONE
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> PushNetwork.WIFI
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> PushNetwork.MOBILE
                    else -> PushNetwork.OTHER
                },
                vpn = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true,
            )
        }
    }
}

/** The phone's network as a push came; [UNKNOWN] when Android didn't say. */
enum class PushNetwork { UNKNOWN, NONE, WIFI, MOBILE, OTHER }
