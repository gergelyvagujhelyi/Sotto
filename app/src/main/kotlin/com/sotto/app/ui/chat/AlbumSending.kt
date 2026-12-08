package com.sotto.app.ui.chat

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.ceil
import kotlin.math.min

/**
 * The albums whose photos are still being read and handed over, app-wide: the sending outlives
 * the chat screen that started it (the user may leave and come back). An album can't be unsent
 * while it's here: a photo not handed over yet would still go out afterwards.
 */
object AlbumSends {
    private val _inFlight = MutableStateFlow<Set<String>>(emptySet())
    val inFlight: StateFlow<Set<String>> = _inFlight

    fun start(album: String) = _inFlight.update { it + album }
    fun end(album: String) = _inFlight.update { it - album }
}

/**
 * Keeps bursts of group copies under the relay's per-account token bucket (160 at once, then
 * 240 a minute): [take] waits until [copies] more may go. Starts full at [capacity], a margin
 * below the relay's, since text messages and receipts draw on the same bucket uncounted.
 */
class CopyPacer(
    private val capacity: Int = 120,
    perMinute: Int = 240,
    private val now: () -> Long = System::currentTimeMillis,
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
        if (last >= 0) tokens = min(capacity.toDouble(), tokens + (t - last) * perMs)
        last = t
    }

    companion object {
        /** The one for this phone's account: album sends and unsends in every group share it. */
        val relay = CopyPacer()
    }
}
