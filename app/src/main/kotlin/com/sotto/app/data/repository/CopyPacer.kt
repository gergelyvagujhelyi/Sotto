package com.sotto.app.data.repository

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.ceil
import kotlin.math.min

/**
 * Keeps bursts of group copies under the relay's per-account token bucket (160 at once, then
 * 240 a minute): [take] waits until [copies] more may go. Starts full at [capacity], a margin
 * below the relay's, since text messages and receipts draw on the same bucket uncounted.
 */
class CopyPacer(
    private val capacity: Int = 120,
    perMinute: Int = 240,
    /** A clock that never goes back (not the wall clock, which the user or the network may set back). */
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val perMs = perMinute / 60_000.0
    private val mutex = Mutex()
    private var tokens = capacity.toDouble()
    private var last = -1L

    suspend fun take(copies: Int) = mutex.withLock {
        refill()
        val need = copies.coerceIn(0, capacity).toDouble()
        if (tokens < need) {
            delay(ceil((need - tokens) / perMs).toLong())
            refill()
        }
        tokens = (tokens - need).coerceAtLeast(0.0)
    }

    private fun refill() {
        val t = now()
        if (last >= 0 && t > last) tokens = min(capacity.toDouble(), tokens + (t - last) * perMs)
        last = t
    }

    companion object {
        /** The one for this phone's account: album copies and unsends in every group share it. */
        val relay = CopyPacer()
    }
}
