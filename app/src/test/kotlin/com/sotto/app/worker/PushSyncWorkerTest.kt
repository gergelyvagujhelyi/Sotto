package com.sotto.app.worker

import androidx.work.BackoffPolicy
import androidx.work.NetworkType
import androidx.work.OutOfQuotaPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class PushSyncWorkerTest {

    @Test
    fun `a push's fetch is expedited, needs a network and starts at once`() {
        val spec = PushSyncWorker.request().workSpec

        // Expedited: Android keeps the app running, with network access, until the job ends.
        assertTrue(spec.expedited)
        // Out of expedited quota it still runs, as ordinary work.
        assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, spec.outOfQuotaPolicy)
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
        assertEquals(0L, spec.initialDelay)
        assertFalse(spec.input.getBoolean("retry", false))
    }

    @Test
    fun `the retries start after 10 s and back off from 10 s`() {
        val spec = PushSyncWorker.retryRequest().workSpec

        assertEquals(10_000L, spec.initialDelay)
        assertEquals(BackoffPolicy.EXPONENTIAL, spec.backoffPolicy)
        assertEquals(10_000L, spec.backoffDelayDuration)
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
        assertTrue(spec.input.getBoolean("retry", false))
        // A delayed job can't be expedited.
        assertFalse(spec.expedited)
    }

    @Test
    fun `a fetch that works the first time neither waits nor tries again`() = runTest {
        val slept = mutableListOf<Long>()
        var tries = 0

        val failure = fetchWithQuickRetries(listOf(1_000L, 3_000L), { slept += it }) { tries++ }

        assertNull(failure)
        assertEquals(1, tries)
        assertEquals(emptyList<Long>(), slept)
    }

    @Test
    fun `a fetch on a dead connection is tried again after a second, and works`() = runTest {
        val slept = mutableListOf<Long>()
        var tries = 0

        val failure = fetchWithQuickRetries(listOf(1_000L, 3_000L), { slept += it }) {
            tries++
            if (tries == 1) throw SocketTimeoutException("timeout")
        }

        assertNull(failure)
        assertEquals(2, tries)
        assertEquals(listOf(1_000L), slept)
    }

    @Test
    fun `three failed tries return the last failure`() = runTest {
        val slept = mutableListOf<Long>()
        val last = IOException("third")
        var tries = 0

        val failure = fetchWithQuickRetries(listOf(1_000L, 3_000L), { slept += it }) {
            tries++
            throw if (tries == 3) last else IOException("try $tries")
        }

        assertSame(last, failure)
        assertEquals(3, tries)
        assertEquals(listOf(1_000L, 3_000L), slept)
    }

    @Test
    fun `cancellation ends the tries instead of counting as a failure`() = runTest {
        var tries = 0
        try {
            fetchWithQuickRetries(listOf(1_000L, 3_000L), {}) {
                tries++
                throw CancellationException("job stopped")
            }
            fail("cancellation was swallowed")
        } catch (_: CancellationException) {
        }
        assertEquals(1, tries)
    }

    @Test
    fun `a push's job never waits out a backoff in its own queue`() {
        // Failed: the retries go to their own job, and this one ends.
        assertEquals(AfterFetch.HAND_TO_RETRY, afterFetch(isRetry = false, failed = true, runAttemptCount = 0, maxRetries = 5))
        // Worked: a retry still waiting has nothing left to fetch.
        assertEquals(AfterFetch.DONE_CANCEL_RETRIES, afterFetch(isRetry = false, failed = false, runAttemptCount = 0, maxRetries = 5))
    }

    @Test
    fun `the retry job backs off until its runs are used up`() {
        assertEquals(AfterFetch.DONE, afterFetch(isRetry = true, failed = false, runAttemptCount = 2, maxRetries = 5))
        assertEquals(AfterFetch.RETRY_LATER, afterFetch(isRetry = true, failed = true, runAttemptCount = 0, maxRetries = 5))
        assertEquals(AfterFetch.RETRY_LATER, afterFetch(isRetry = true, failed = true, runAttemptCount = 4, maxRetries = 5))
        assertEquals(AfterFetch.GIVE_UP, afterFetch(isRetry = true, failed = true, runAttemptCount = 5, maxRetries = 5))
    }
}
