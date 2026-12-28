package com.sotto.app.connection

import android.content.Context
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundOfferStoreTest {
    private val saved = mutableMapOf<String, Any>()
    private val editor = mockk<SharedPreferences.Editor>(relaxed = true) {
        every { putBoolean(any(), any()) } answers { saved[firstArg()] = secondArg<Boolean>(); this@mockk }
    }
    private val prefs = mockk<SharedPreferences> {
        every { getLong(any(), any()) } answers { secondArg() }
        every { getInt(any(), any()) } answers { secondArg() }
        every { getBoolean(any(), any()) } answers { saved[firstArg()] as Boolean? ?: secondArg() }
        every { edit() } returns editor
    }
    private val context = mockk<Context> { every { getSharedPreferences(any(), any()) } returns prefs }

    private fun store() = BackgroundOfferStore(context).also { store ->
        val end = System.nanoTime() + 5_000_000_000
        while (!store.state.value.known && System.nanoTime() < end) Thread.sleep(5)
        assertTrue(store.state.value.known)
    }

    @Test
    fun `Not now about notifications is kept until they are on again`() {
        store().dismissNotifications()
        val restarted = store()
        assertTrue(restarted.state.value.notificationsDismissed)
        restarted.notificationsAllowed()
        assertFalse(restarted.state.value.notificationsDismissed)
        assertFalse(store().state.value.notificationsDismissed)
    }

    @Test
    fun `with notifications on and nothing to forget, nothing is written`() {
        store().notificationsAllowed()
        verify(exactly = 0) { prefs.edit() }
    }
}
