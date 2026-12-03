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
        // A job Android stopped halfway runs again after 10 s, not WorkManager's default 30 s.
        assertEquals(BackoffPolicy.EXPONENTIAL, spec.backoffPolicy)
        assertEquals(10_000L, spec.backoffDelayDuration)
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

    /** A clock that moves only when the code under test sleeps or a try takes time. */
    private class FakeClock {
        var ms = 0L
        val slept = mutableListOf<Long>()
        suspend fun sleep(wait: Long) { slept += wait; ms += wait }
    }

    private suspend fun quickTries(clock: FakeClock, fetch: suspend () -> Unit) =
        fetchWithQuickRetries(listOf(2_000L, 3_000L), 10_000L, { clock.ms }, clock::sleep, fetch)

    @Test
    fun `a fetch that works the first time neither waits nor tries again`() = runTest {
        val clock = FakeClock()
        var tries = 0

        val failure = quickTries(clock) { tries++ }

        assertNull(failure)
        assertEquals(1, tries)
        assertEquals(emptyList<Long>(), clock.slept)
    }

    @Test
    fun `a fetch that failed at once is tried again after 2 s, and works`() = runTest {
        val clock = FakeClock()
        var tries = 0

        val failure = quickTries(clock) {
            tries++
            if (tries == 1) {
                clock.ms += 500L
                throw IOException("connection refused")
            }
        }

        assertNull(failure)
        assertEquals(2, tries)
        assertEquals(listOf(2_000L), clock.slept)
    }

    @Test
    fun `three quick failures return the last one`() = runTest {
        val clock = FakeClock()
        val last = IOException("third")
        var tries = 0

        val failure = quickTries(clock) {
            tries++
            throw if (tries == 3) last else IOException("try $tries")
        }

        assertSame(last, failure)
        assertEquals(3, tries)
        assertEquals(listOf(2_000L, 3_000L), clock.slept)
    }

    @Test
    fun `a try that timed out isn't followed by another in the same run`() = runTest {
        val clock = FakeClock()
        var tries = 0

        val failure = quickTries(clock) {
            tries++
            clock.ms += 30_000L // a page's read timeout
            throw SocketTimeoutException("timeout $tries")
        }

        // The retry job takes over (on a new connection) instead of a second 30 s here.
        assertEquals("timeout 1", failure?.message)
        assertEquals(1, tries)
        assertEquals(emptyList<Long>(), clock.slept)
    }

    @Test
    fun `slow failures get no third try past the window`() = runTest {
        val clock = FakeClock()
        var tries = 0

        val failure = quickTries(clock) {
            tries++
            clock.ms += 4_000L
            throw IOException("try $tries")
        }

        // Second try at 6 s (inside 10 s); a third would start at 13 s.
        assertEquals("try 2", failure?.message)
        assertEquals(2, tries)
        assertEquals(listOf(2_000L), clock.slept)
    }

    @Test
    fun `cancellation ends the tries instead of counting as a failure`() = runTest {
        val clock = FakeClock()
        var tries = 0
        try {
            quickTries(clock) {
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
        // Worked: done. A retry still waiting isn't cancelled (it may be fetching); it finds nothing.
        assertEquals(AfterFetch.DONE, afterFetch(isRetry = false, failed = false, runAttemptCount = 0, maxRetries = 5))
    }

    @Test
    fun `the retry job backs off until its runs are used up`() {
        assertEquals(AfterFetch.DONE, afterFetch(isRetry = true, failed = false, runAttemptCount = 2, maxRetries = 5))
        assertEquals(AfterFetch.RETRY_LATER, afterFetch(isRetry = true, failed = true, runAttemptCount = 0, maxRetries = 5))
        assertEquals(AfterFetch.RETRY_LATER, afterFetch(isRetry = true, failed = true, runAttemptCount = 4, maxRetries = 5))
        assertEquals(AfterFetch.GIVE_UP, afterFetch(isRetry = true, failed = true, runAttemptCount = 5, maxRetries = 5))
    }
}
