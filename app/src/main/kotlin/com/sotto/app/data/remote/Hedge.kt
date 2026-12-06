package com.sotto.app.data.remote

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs [first]; if it hasn't ended after [afterMs], runs [second] beside it, and returns whichever
 * succeeds first, cancelling the other. Only for calls that may happen twice (the relay keeps one
 * copy of a message per client message id).
 *
 * A connection can die without a word (a NAT or a home router forgetting it, a phone changing
 * networks): what's sent on it goes nowhere, and only the socket timeout ends the call, 30 s
 * later. [second] goes on a fresh connection instead, so it gets through in a second or two.
 *
 * - [first] ending before [afterMs], well or not, is the answer, as without a hedge.
 * - Once both run, one failing waits for the other; if both fail, the earlier failure is thrown.
 * - [onSecondWon] runs once [first] is cancelled (and finished), so its connection is idle by then.
 */
internal suspend fun <T> hedged(
    afterMs: Long,
    first: suspend () -> T,
    second: suspend () -> T,
    onSecondWon: () -> Unit = {},
): T = coroutineScope {
    val results = Channel<Pair<Int, Result<T>>>(capacity = 2)
    fun attempt(which: Int, call: suspend () -> T): Job = launch {
        val result = try {
            Result.success(call())
        } catch (e: Throwable) {
            // Cancelled by us (the other one won): nothing to report. Any other end, even an
            // inner timeout's CancellationException, is a failure the race has to hear about.
            if (e is CancellationException && !isActive) throw e
            Result.failure(e)
        }
        results.send(which to result)
    }

    val jobs = arrayOfNulls<Job>(2)
    jobs[0] = attempt(0, first)
    var next: Pair<Int, Result<T>>? = withTimeoutOrNull(afterMs) { results.receive() }
    var running = 1
    if (next == null) {
        jobs[1] = attempt(1, second)
        running = 2
    }
    var failure: Throwable? = null
    while (true) {
        val (which, result) = next ?: results.receive()
        next = null
        running--
        if (result.isSuccess) {
            val loser = jobs[1 - which]
            if (which == 1) {
                loser?.cancelAndJoin()
                onSecondWon()
            } else {
                loser?.cancel()
            }
            return@coroutineScope result.getOrThrow()
        }
        if (failure == null) failure = result.exceptionOrNull()
        if (running == 0) throw failure!!
    }
    @Suppress("UNREACHABLE_CODE")
    throw IllegalStateException()
}
