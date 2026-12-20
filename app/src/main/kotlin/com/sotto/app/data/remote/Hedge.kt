package com.sotto.app.data.remote

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select

/**
 * Runs [first]; if it hasn't ended once [waitBeforeSecond] returns, runs [second] beside it, and
 * returns whichever succeeds first, cancelling the other. Only for calls that may happen twice (the
 * relay keeps one copy of a message per client message id; a phone drops a call signal it has had).
 *
 * A connection can die without a word (a NAT or a home router forgetting it, a phone changing
 * networks): what's sent on it goes nowhere, and only the socket timeout ends the call, 30 s
 * later. [second] goes on a fresh connection instead, so it gets through in a second or two.
 *
 * - [first] ending before [waitBeforeSecond] returns, well or not, is the answer, as without a hedge.
 * - Once both run, one failing waits for the other; if both fail, [first]'s failure is thrown, as it
 *   would be without a hedge (the second try mustn't change how a call fails).
 * - [onSecondWon] runs once [first] is cancelled and finished.
 *
 * Each try's outcome is kept in its own Deferred and picked with select, so none can be lost when
 * the wait ends at the moment a try does (a channel receive cancelled by a timeout could drop it,
 * and the race would then wait for good).
 */
internal suspend fun <T> hedged(
    waitBeforeSecond: suspend () -> Unit,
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
    // A wait that fails ends like one that returns: the second try starts.
    val wait = async { runCatching { waitBeforeSecond() } }
    val early = select {
        a.onAwait { it }
        wait.onAwait { null }
    }
    if (early != null) {
        wait.cancel()
        return@coroutineScope early.getOrThrow()
    }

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
    if (laterResult.isSuccess) return@coroutineScope laterResult.getOrThrow()
    throw (if (earlier === a) earlierResult else laterResult).exceptionOrNull()!!
}
