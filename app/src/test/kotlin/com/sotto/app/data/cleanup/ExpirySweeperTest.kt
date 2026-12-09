package com.sotto.app.data.cleanup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import org.junit.Test

class ExpirySweeperTest {
    /** Wall clock and elapsedRealtime at the last sweep. */
    private val wall = 1_800_000_000_000L
    private val mono = 5_000_000L

    @Test
    fun `the first look sweeps`() {
        assertTrue(sweepDue(nowWall = wall, nowMono = mono, nextDue = null, lastSweep = null))
    }

    @Test
    fun `with nothing due it sweeps hourly`() {
        assertFalse(sweepDue(wall + 30_000, mono + 30_000, nextDue = null, lastSweep = mono))
        assertEquals(FULL_SWEEP_MS - 30_000, sweepWaitMs(wall + 30_000, mono + 30_000, nextDue = null, lastSweep = mono))
        assertTrue(sweepDue(wall + FULL_SWEEP_MS, mono + FULL_SWEEP_MS, nextDue = null, lastSweep = mono))
    }

    @Test
    fun `a message about to disappear is swept just after it's due`() {
        val due = wall + 90_000
        assertFalse(sweepDue(wall + 10_000, mono + 10_000, due, lastSweep = mono))
        assertEquals(80_001, sweepWaitMs(wall + 10_000, mono + 10_000, due, lastSweep = mono))
        assertTrue(sweepDue(due + 1, mono + 90_001, due, lastSweep = mono))
    }

    @Test
    fun `one due in a day is looked at every few minutes, as timers stand still while the phone sleeps`() {
        val due = wall + 24 * 60 * 60_000L
        assertEquals(PENDING_MAX_WAIT_MS, sweepWaitMs(wall + 1, mono + 1, due, lastSweep = mono))
        assertFalse(sweepDue(wall + PENDING_MAX_WAIT_MS, mono + PENDING_MAX_WAIT_MS, due, lastSweep = mono))
    }

    @Test
    fun `something overdue a sweep couldn't delete is retried after a pause, not in a tight loop`() {
        val due = wall - 60_000
        assertFalse(sweepDue(wall + 1_000, mono + 1_000, due, lastSweep = mono))
        assertEquals(OVERDUE_RETRY_MS - 1_000, sweepWaitMs(wall + 1_000, mono + 1_000, due, lastSweep = mono))
        assertTrue(sweepDue(wall + OVERDUE_RETRY_MS, mono + OVERDUE_RETRY_MS, due, lastSweep = mono))
    }

    @Test
    fun `something overdue found on waking (the phone slept) is swept at once`() {
        assertTrue(sweepDue(wall + 3 * 60 * 60_000L, mono + 60_000, nextDue = wall + 60_000, lastSweep = mono))
    }

    @Test
    fun `turning the phone's clock back doesn't hold sweeps up`() {
        // The clock went back 2 hours after the last sweep: a message due now is swept, and the
        // hourly sweep still comes an hour after the last one.
        val back = wall - 2 * 60 * 60_000L
        assertTrue(sweepDue(back + 60_000, mono + 60_000, nextDue = back + 30_000, lastSweep = mono))
        assertEquals(FULL_SWEEP_MS - 60_000, sweepWaitMs(back + 60_000, mono + 60_000, nextDue = null, lastSweep = mono))
    }

    @Test
    fun `sweeps that keep failing wait longer each time`() {
        val due = wall - 60_000
        // A retry interval doubled to 40 s: not before, and the wait says so.
        assertFalse(sweepDue(wall + 10_000, mono + 10_000, due, lastSweep = mono, retryMs = 40_000))
        assertEquals(30_000, sweepWaitMs(wall + 10_000, mono + 10_000, due, lastSweep = mono, retryMs = 40_000))
        assertTrue(sweepDue(wall + 40_000, mono + 40_000, due, lastSweep = mono, retryMs = 40_000))
    }

    @Test
    fun `the screen coming on sweeps what fell due while the phone slept`() = kotlinx.coroutines.test.runTest {
        // elapsedRealtime counts the time asleep; the sweeper's timer (delay) doesn't.
        var monoNow = 1_000_000L
        io.mockk.mockkStatic(android.os.SystemClock::class)
        io.mockk.every { android.os.SystemClock.elapsedRealtime() } answers { monoNow }
        try {
            // Wall clock: due 100 ms from now. Should the first look come later than that (a slow
            // machine), it finds it overdue and waits OVERDUE_RETRY_MS (virtual) instead: the same counts.
            val due = System.currentTimeMillis() + 100
            val messageDao = io.mockk.mockk<com.sotto.app.data.local.dao.MessageDao>()
            io.mockk.every { messageDao.observeNextExpiry() } returns kotlinx.coroutines.flow.flowOf(due)
            io.mockk.coEvery { messageDao.nextExpiry() } returns due
            val fileDrop = io.mockk.mockk<com.sotto.app.data.media.FileDrop>()
            io.mockk.every { fileDrop.openedCopies } returns kotlinx.coroutines.flow.MutableStateFlow(0L)
            io.mockk.every { fileDrop.nextOpenedDue(any()) } returns null
            val repo = io.mockk.mockk<com.sotto.app.domain.repository.MessageRepository>(relaxed = true)
            val screenOn = kotlinx.coroutines.flow.MutableStateFlow(0)
            backgroundScope.launch {
                ExpirySweeper(repo, messageDao, fileDrop).run(kotlinx.coroutines.flow.flowOf(false), screenOn)
            }
            runCurrent()
            // The first look sweeps; then it waits for the message (100 ms).
            io.mockk.coVerify(exactly = 1) { repo.deleteExpiredMessages() }

            // The phone sleeps through it: the wall clock and elapsedRealtime go on, the wait doesn't.
            Thread.sleep(150)
            monoNow += 60_000
            runCurrent()
            io.mockk.coVerify(exactly = 1) { repo.deleteExpiredMessages() }

            // The screen comes on: it is swept then.
            screenOn.value++
            runCurrent()
            io.mockk.coVerify(exactly = 2) { repo.deleteExpiredMessages() }

            // Unlocked a moment later: swept a moment ago (within the retry wait), not again.
            monoNow += 1_000
            screenOn.value++
            runCurrent()
            io.mockk.coVerify(exactly = 2) { repo.deleteExpiredMessages() }
        } finally {
            io.mockk.unmockkStatic(android.os.SystemClock::class)
        }
    }
}
