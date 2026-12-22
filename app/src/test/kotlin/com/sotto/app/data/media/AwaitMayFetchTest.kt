package com.sotto.app.data.media

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A GIF on screen comes by itself on Wi-Fi: at once, or when the phone is back on it. */
class AwaitMayFetchTest {
    private val drop = spyk(FileDrop(mockk<Context>(relaxed = true)))

    @Test
    fun `on Wi-Fi it doesn't wait`() = runTest {
        every { drop.mayFetchByItself() } returns true
        drop.awaitMayFetchByItself()
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun `on mobile data it goes on waiting`() = runTest {
        every { drop.mayFetchByItself() } returns false
        assertNull(withTimeoutOrNull(60_000) { drop.awaitMayFetchByItself() })
    }

    @Test
    fun `it ends once the phone is back on Wi-Fi`() = runTest {
        every { drop.mayFetchByItself() } returnsMany listOf(false, false, true)
        val done = async { withTimeout(60_000) { drop.awaitMayFetchByItself() } }
        done.await()
        assertEquals(10_000L, testScheduler.currentTime)
    }
}
