package com.sotto.app.data.remote

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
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
 * - [onSecondWon] runs once [first] is cancelled and finished.
 *
 * Each try's outcome is kept in its own Deferred, so none is lost when the wait ends at the
 * moment a try does (a channel receive cancelled by the timeout could drop it, and the race
 * would then wait for good).
 */
internal suspend fun <T> hedged(
    afterMs: Long,
    first: suspend () -> T,
    second: suspend () -> T,
    onSecondWon: () -> Unit = {},
): T = coroutineScope {
    fun attempt(call: suspend () -> T): Deferred<Result<T>> = async {
        try {
            Result.success(call())
        } catch (e: Throwable) {
            // Cancelled by us (the other one won): nothing to report. Any other end, even an
            // inner timeout's CancellationException, is a failure the race has to hear about.
            if (e is CancellationException && !isActive) throw e
            Result.failure(e)
        }
    }

    val a = attempt(first)
    withTimeoutOrNull(afterMs) { a.await() }?.let { return@coroutineScope it.getOrThrow() }

    val b = attempt(second)
    val (earlier, later) = select {
        a.onAwait { a to b }
        b.onAwait { b to a }
    }
    val earlierResult = earlier.await()
    if (earlierResult.isSuccess) {
        if (earlier === b) {
            a.cancelAndJoin()
            onSecondWon()
        } else {
            b.cancel()
        }
        return@coroutineScope earlierResult.getOrThrow()
    }
    val laterResult = later.await()
    if (laterResult.isSuccess && later === b) onSecondWon()
    laterResult.getOrElse { throw earlierResult.exceptionOrNull()!! }
}
