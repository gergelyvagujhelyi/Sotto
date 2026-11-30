package com.sotto.app.connection

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ActiveTransfersTest {
    @Test
    fun `counts a transfer while it runs, and not after, even one that fails`() = runBlocking {
        val transfers = ActiveTransfers()
        val seen = transfers.during { transfers.during { transfers.count.value } }
        assertEquals(2, seen)
        assertEquals(0, transfers.count.value)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { transfers.during { error("the link broke") } }
        }
        assertEquals(0, transfers.count.value)
    }
}
