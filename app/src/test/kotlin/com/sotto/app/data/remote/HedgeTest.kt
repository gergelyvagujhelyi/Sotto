package com.sotto.app.data.remote

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** [hedged], in virtual time: the second try starts only after the wait, and the first answer counts. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class HedgeTest {

    @Test
    fun `an answer within the wait needs no second try`() = runTest {
        var secondRan = false
        val result = hedged({ delay(5_000) }, first = { delay(800); "first" }, second = { secondRan = true; "second" })
        assertEquals("first", result)
        assertFalse(secondRan)
        assertEquals(800, currentTime)
    }

    @Test
    fun `a call swallowed by a dead connection is answered by the second try`() = runTest {
        val firstCancelled = CompletableDeferred<Unit>()
        var wonAt = -1L
        val result = hedged({ delay(5_000) },
            first = {
                try { awaitCancellation() } finally { firstCancelled.complete(Unit) }
            },
            second = { delay(300); "second" },
            onSecondWon = {
                // The first is over before this runs, so its connection is idle and can be dropped.
                assertTrue(firstCancelled.isCompleted)
                wonAt = currentTime
            },
        )
        assertEquals("second", result)
        assertEquals(5_300, wonAt)
        assertEquals(5_300, currentTime)
    }

    @Test
    fun `a failure within the wait is the answer, with no second try`() = runTest {
        var secondRan = false
        try {
            hedged<String>({ delay(5_000) }, first = { delay(100); throw IOException("refused") }, second = { secondRan = true; "second" })
            fail("expected the first failure")
        } catch (e: IOException) {
            assertEquals("refused", e.message)
        }
        assertFalse(secondRan)
    }

    @Test
    fun `a slow first answer still counts when the second try fails`() = runTest {
        val result = hedged({ delay(5_000) },
            first = { delay(7_000); "first" },
            second = { delay(500); throw IOException("no route") },
        )
        assertEquals("first", result)
        assertEquals(7_000, currentTime)
    }

    @Test
    fun `a slow first answer wins over a slower second try, which is cancelled`() = runTest {
        var secondCancelled = false
        var secondWonCalled = false
        val result = hedged({ delay(5_000) },
            first = { delay(6_000); "first" },
            second = { try { delay(10_000); "second" } catch (e: Throwable) { secondCancelled = true; throw e } },
            onSecondWon = { secondWonCalled = true },
        )
        assertEquals("first", result)
        assertEquals(6_000, currentTime)
        assertFalse(secondWonCalled)
        testScheduler.advanceUntilIdle()
        assertTrue(secondCancelled)
    }

    @Test
    fun `when both fail the first try's failure is thrown, as without a hedge`() = runTest {
        try {
            hedged<String>({ delay(5_000) },
                first = { delay(6_000); throw IOException("timed out") },
                second = { delay(500); throw IOException("no route") },
            )
            fail("expected a failure")
        } catch (e: IOException) {
            // The second try failed first (at 5.5 s), but a hedge mustn't change how a call fails.
            assertEquals("timed out", e.message)
        }
        assertEquals(6_000, currentTime)
    }

    @Test
    fun `an inner timeout in a try is a failure, not a hang`() = runTest {
        val result = hedged({ delay(5_000) },
            first = { kotlinx.coroutines.withTimeout(8_000) { awaitCancellation() } },
            second = { delay(1_000); "second" },
        )
        assertEquals("second", result)
        val both = runCatching {
            hedged<String>({ delay(5_000) },
                first = { kotlinx.coroutines.withTimeout(8_000) { awaitCancellation() } },
                second = { kotlinx.coroutines.withTimeout(1_000) { awaitCancellation() } },
            )
        }
        assertTrue(both.exceptionOrNull() is kotlinx.coroutines.TimeoutCancellationException)
    }
}
