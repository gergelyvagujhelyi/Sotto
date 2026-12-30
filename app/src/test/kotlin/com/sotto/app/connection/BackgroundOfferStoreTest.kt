package com.sotto.app.connection

import android.content.Context
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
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
        store().dismissNotifications(NotificationsOff.ALL)
        val restarted = store()
        assertEquals(setOf(NotificationsOff.ALL), restarted.state.value.notificationsDismissed)
        restarted.notificationsSeen(emptySet())
        assertEquals(emptySet<NotificationsOff>(), restarted.state.value.notificationsDismissed)
        assertEquals(emptySet<NotificationsOff>(), store().state.value.notificationsDismissed)
    }

    @Test
    fun `Not now about one kind says nothing about another, and is forgotten once that kind is on`() {
        val store = store()
        store.dismissNotifications(NotificationsOff.CALLS)
        val both = setOf(NotificationsOff.CALLS, NotificationsOff.MESSAGES)
        assertEquals(NotificationsOff.MESSAGES, notificationsCard(both, store.state.value))
        // All of them off: that is said, and nothing is known of the calls' own switch.
        store.notificationsSeen(setOf(NotificationsOff.ALL))
        assertEquals(NotificationsOff.ALL, notificationsCard(setOf(NotificationsOff.ALL), store.state.value))
        assertEquals(null, notificationsCard(setOf(NotificationsOff.CALLS), store().state.value))
        store.notificationsSeen(setOf(NotificationsOff.MESSAGES))
        assertEquals(NotificationsOff.CALLS, notificationsCard(both, store.state.value))
    }

    @Test
    fun `with notifications on and nothing to forget, nothing is written`() {
        store().notificationsSeen(emptySet())
        verify(exactly = 0) { prefs.edit() }
    }
}
